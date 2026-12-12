package app.eye.android.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import app.eye.android.R
import app.eye.android.core.ImageProvenanceReader
import app.eye.android.core.OcrException
import app.eye.android.core.OcrReader
import app.eye.android.core.QrContent
import app.eye.android.core.ScanError
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.eye.android.AppContainer
import app.eye.android.core.CheckOutcome
import app.eye.android.core.CheckResult
import app.eye.android.core.CheckUseCase
import app.eye.android.core.Redactor
import app.eye.android.core.reasonTexts
import app.eye.android.core.ai.AiConfig
import app.eye.android.core.ai.AiError
import app.eye.android.core.ai.AiKeys
import app.eye.android.core.ai.AiOutcome
import app.eye.android.core.ai.AiProvider
import app.eye.android.core.ai.AiService
import app.eye.android.core.notif.AiVerifyRetry
import app.eye.android.core.ai.GeminiNanoLlm
import app.eye.engine.llm.LegitGate
import app.eye.engine.llm.AiFinalVerdict
import app.eye.android.core.ai.toLlm
import kotlinx.coroutines.withTimeoutOrNull
import app.eye.engine.llm.LlmOpinion
import app.eye.engine.llm.LlmStatus
import app.eye.engine.llm.OnDeviceLlm
import app.eye.android.data.AiOpinionJson
import app.eye.android.data.ManualAi
import app.eye.android.data.HistoryEntity
import app.eye.android.data.SavedAiOpinion
import app.eye.android.data.KeyVault
import app.eye.android.data.Settings
import app.eye.engine.Source
import app.eye.engine.image.ImageNatureDetector
import app.eye.engine.provenance.ProvenanceReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppViewModel(private val c: AppContainer) : ViewModel() {
    val settings: StateFlow<Settings> = c.settings.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings())
    /** Voce di cronologia singola (verdetto e schede): decifra una sola riga, fuori dal thread principale. */
    fun historyEntry(id: Long?): Flow<HistoryEntity?> = if (id == null) flowOf(null) else c.history.observeEntry(id)
    /** Elenco paginato con filtro e ricerca: nessuna decifratura senza ricerca. */
    fun historyPage(filter: app.eye.android.data.HistoryFilter, query: String, limit: Int): Flow<app.eye.android.data.HistoryListPage> =
        c.history.observePage(filter, query, limit)
    val historyCounts: Flow<app.eye.android.data.HistoryCounts> get() = c.history.observeCounts()

    private val useCase = CheckUseCase(c.checker, c.history, { c.settings.settings.first().saveHistory }, expand = { c.shortLinks.expand(it) })
    private val controller = CheckController(viewModelScope, useCase, Dispatchers.Default, refine = { refineResult(it) })
    val state: StateFlow<CheckState> = controller.state

    fun onShared(text: String?, origin: String? = null, sender: String? = null, alertLevel: app.eye.engine.Level? = null, alertReason: String? = null,
        alertOpinion: SavedAiOpinion? = null) {
        // avviso senza parere: all'apertura l'AI viene richiamata, e il motivo (rete, tempo, limite, errore) resta visibile
        _openAlertReason.value = if (alertLevel != null && alertOpinion == null) alertReason else null
        controller.onShared(text, origin, sender, alertLevel, alertReason, alertOpinion)
    }
    private val _openAlertReason = MutableStateFlow<String?>(null)
    /** Codice [app.eye.android.core.notif.AlertReason] dell'avviso aperto senza parere AI (null = non applicabile). */
    val openAlertReason: StateFlow<String?> = _openAlertReason
    fun reset() = controller.reset()
    fun check(text: String, source: Source = Source.PASTE, alreadyTruncated: Boolean = false, provenance: ProvenanceReport? = null,
        nature: app.eye.engine.image.ImageNature = app.eye.engine.image.ImageNature.OTHER, hasQr: Boolean = false) =
        controller.check(text, source, alreadyTruncated, provenance = provenance, nature = nature, hasQr = hasQr)

    private val _qr = MutableStateFlow<QrContent?>(null)
    val qr: StateFlow<QrContent?> = _qr
    fun onQr(raw: String) { _qr.value = QrContent.parse(raw.take(CheckUseCase.MAX_CHARS + 1)) }
    fun clearQr() { _qr.value = null }

    /** OCR sul telefono; l'immagine non viene salvata e il testo letto passa dall'Analyzer con Source.OCR. */
    fun ocr(context: Context, uri: Uri) {
        controller.set(CheckState.Reading)
        val app = context.applicationContext
        viewModelScope.launch {
            var prov: ProvenanceReport? = null
            val scan = try {
                withContext(Dispatchers.Default) {
                    prov = ImageProvenanceReader.read(app, uri) // solo metadati, sul telefono
                    OcrReader.scanImage(app, uri)
                }
            } catch (e: OcrException) {
                controller.set(if (e.error == ScanError.Unavailable) CheckState.OcrUnavailable else CheckState.Error)
                return@launch
            } catch (e: Exception) {
                controller.set(CheckState.Error)
                return@launch
            }
            val qr = scan.qr
            val nature = ImageNatureDetector.classify(scan.facts)
            when {
                // Solo QR: mostra il contenuto (Source.QR all'analisi), mai aperto.
                qr != null && scan.text.isBlank() -> { controller.reset(); onQr(qr) }
                // Testo e QR: analisi del testo combinato, con la presenza del QR indicata.
                qr != null -> check(scan.text + "\n\n[QR] " + qr, Source.OCR, provenance = prov, nature = nature, hasQr = true)
                // Nessun testo: scheda con la sola provenienza dell'immagine
                scan.text.isBlank() -> controller.noText(prov)
                else -> check(scan.text, Source.OCR, provenance = prov, nature = nature)
            }
        }
    }

    // --- Secondo parere AI (facoltativo, mai automatico). La richiesta vive nello scope dell'app: continua se si cambia schermata. ---
    private val aiService = AiService()
    private val _ai = MutableStateFlow(AiSession(0, AiUiState.Idle))
    val ai: StateFlow<AiSession> = _ai
    private var aiJob: kotlinx.coroutines.Job? = null
    private val _aiTest = MutableStateFlow<AiUiState>(AiUiState.Idle)
    val aiTest: StateFlow<AiUiState> = _aiTest

    /** Annulla l'eventuale richiesta e azzera lo stato. */
    fun clearAi() { aiJob?.cancel(); aiJob = null; _ai.value = AiSession(0, AiUiState.Idle) }
    fun cancelAi() = clearAi()
    /** Si lascia la schermata: l'esito resta (salvato in cronologia se c'è la voce), una richiesta in corso continua. */
    fun leaveAi() { if (_ai.value.state is AiUiState.Done) _ai.value = AiSession(0, AiUiState.Idle) }
    fun clearAiTest() { _aiTest.value = AiUiState.Idle }

    /** Invia [text] al provider scelto con la chiave dell'utente; il risultato non tocca il verdetto delle regole. */
    fun askAi(text: String, historyId: Long? = null, consentNow: Boolean = false, unredactedNow: Boolean? = null) {
        val st = settings.value
        val free = !st.aiConfigured // senza chiave: servizio gratuito senza account (solo se Nano non c'e'), testo oscurato
        if (free) {
            if (!freeFallbackAvailable() || !(st.aiFreeConsent || consentNow)) return
        } else if (!(st.aiConsent || consentNow)) return
        val raw = !free && (unredactedNow ?: st.aiSendUnredacted)
        aiJob?.cancel()
        val sessionKey = aiKey(text)
        _ai.value = AiSession(sessionKey, AiUiState.Loading)
        aiJob = (c.appContext as app.eye.android.EyeApp).appScope.launch {
            if (free) {
                val outcome = withContext(Dispatchers.IO) { aiService.askFree(Redactor.redact(text)) }
                var saved: SavedAiOpinion? = null
                if (outcome is AiOutcome.Success) {
                    saved = SavedAiOpinion(outcome.opinion, FREE_PROVIDER_ID, app.eye.android.core.ai.AiRequests.POLLINATIONS_MODEL, System.currentTimeMillis())
                    if (historyId != null) runCatching { c.history.setAiOpinion(historyId, AiOpinionJson.encode(saved)) }
                }
                _ai.value = AiSession(sessionKey, AiUiState.Done(outcome, saved))
                return@launch
            }
            var model = st.aiModel
            val outcome = withContext(Dispatchers.IO) {
                val key = st.aiKeyCipher?.let { KeyVault.decrypt(it) }
                if (key == null) AiOutcome.Failure(AiError.NOT_CONFIGURED)
                else {
                    val cfg = AiConfig(st.aiProvider, st.aiModel, st.aiBaseUrl, key)
                    model = cfg.model
                    aiService.ask(cfg, if (raw) text else Redactor.redactKeepLinks(text))
                }
            }
            var saved: SavedAiOpinion? = null
            if (outcome is AiOutcome.Success) {
                // un parere richiesto a mano NON e' mai "auto": non cambia il verdetto. Se l'analisi aveva gia' il parere
                // automatico (che decide il verdetto) quello resta salvato e il nuovo si vede solo in questa schermata.
                val prevAuto = historyId?.let { id -> c.history.get(id)?.aiOpinion }?.let(AiOpinionJson::decode)?.auto == true
                saved = ManualAi.opinion(outcome.opinion, st.aiProvider.id, model, System.currentTimeMillis())
                if (historyId != null && ManualAi.persist(prevAuto)) runCatching { c.history.setAiOpinion(historyId, AiOpinionJson.encode(saved)) }
            }
            _ai.value = AiSession(sessionKey, AiUiState.Done(outcome, saved))
        }
    }

    /** Il pulsante «secondo parere» senza chiave esiste solo se Gemini Nano e' noto come NON disponibile (altrimenti basta Nano). */
    fun freeFallbackAvailable(): Boolean = _nanoStatus.value.let { it != null && it != LlmStatus.AVAILABLE }
    /** Solo in memoria: l'utente ha appena aperto la pagina della chiave (abilita UNA lettura degli appunti al ritorno). */
    @Volatile var googleKeyPending = false
    @Volatile var googleKeyLeft = false
    fun setAiFreeConsent(v: Boolean) = viewModelScope.launch { c.settings.setAiFreeConsent(v) }
    fun setAiVerifyBeforeAlert(v: Boolean) = viewModelScope.launch { c.settings.setAiVerifyBeforeAlert(v) }

    /** Chiave Google AI copiata dall'utente (formato AIza... o AQ....): salvata cifrata. false se il testo non e' una chiave. */
    fun saveGoogleKeyFromClipboard(clip: String?, provider: AiProvider, model: String, baseUrl: String): Boolean {
        val k = clip?.let { AiKeys.clean(it) } ?: return false
        if (!GOOGLE_KEY.matches(k)) return false
        saveAi(provider, model, baseUrl, k)
        return true
    }

    // --- Secondo parere sul telefono (Gemini Nano): solo in primo piano, mai dal servizio notifiche ---
    private val nano: OnDeviceLlm = GeminiNanoLlm()
    private val _nanoStatus = MutableStateFlow<LlmStatus?>(null)
    /** null = non ancora controllato. */
    val nanoStatus: StateFlow<LlmStatus?> = _nanoStatus
    private val _nanoSession = MutableStateFlow(NanoSession(0, NanoUiState.Idle))
    val nanoSession: StateFlow<NanoSession> = _nanoSession
    private var nanoJob: kotlinx.coroutines.Job? = null
    private val _nanoDownloading = MutableStateFlow(false)
    val nanoDownloading: StateFlow<Boolean> = _nanoDownloading

    private var nanoDownloadTried = false

    /** Controlla lo stato; se il modello e' scaricabile avvia (una volta per processo) lo scarico in background, senza UI. */
    fun refreshNano() {
        viewModelScope.launch {
            val st = nano.status()
            _nanoStatus.value = st
            if (st == LlmStatus.DOWNLOADABLE && !nanoDownloadTried) { nanoDownloadTried = true; downloadNano() }
        }
    }

    private fun downloadNano() {
        if (_nanoDownloading.value) return
        _nanoDownloading.value = true
        viewModelScope.launch {
            nano.download()
            _nanoStatus.value = nano.status()
            _nanoDownloading.value = false
        }
    }

    /** Avvia il parere sul telefono per [input]; il verdetto delle regole e' gia' mostrato. */
    fun askNano(input: app.eye.engine.Input, verdict: app.eye.engine.Verdict) {
        val key = aiKey(input.text)
        val cur = _nanoSession.value
        if (cur.key == key && cur.state != NanoUiState.Idle) return
        nanoJob?.cancel()
        _nanoSession.value = NanoSession(key, NanoUiState.Loading)
        nanoJob = viewModelScope.launch {
            val op = withContext(Dispatchers.Default) { nano.opinion(input, verdict) }
            _nanoSession.value = NanoSession(key, NanoUiState.Done(op))
        }
    }

    /** Salva (cifrato) il parere Nano con la voce di cronologia; [raisedTo] aggiorna anche il livello mostrato in elenco. */
    fun saveNanoOpinion(historyId: Long, op: LlmOpinion, raisedTo: app.eye.engine.Level?) {
        viewModelScope.launch {
            runCatching {
                c.history.setNanoOpinion(historyId, app.eye.android.data.NanoOpinionJson.encode(op, System.currentTimeMillis()))
                if (raisedTo != null) c.history.setFinalLevel(historyId, raisedTo.name)
            }
        }
    }

    // --- Eta' del dominio (RDAP): solo in primo piano; si invia solo il nome del dominio al registro ---
    private val _ageSession = MutableStateFlow(AgeSession(0, AgeUiState.Idle))
    val ageSession: StateFlow<AgeSession> = _ageSession
    private var ageJob: kotlinx.coroutines.Job? = null

    /** Domini da controllare (max 3, senza popolari/ufficiali/shortener). */
    fun ageCandidates(domains: List<String>): List<String> = app.eye.engine.enrich.DomainAge.candidates(domains, c.lists)

    fun askDomainAge(key: Int, domains: List<String>) {
        val cur = _ageSession.value
        if (cur.key == key && cur.state != AgeUiState.Idle) return
        ageJob?.cancel()
        _ageSession.value = AgeSession(key, AgeUiState.Loading)
        ageJob = viewModelScope.launch {
            val r = c.domainAge.check(domains)
            _ageSession.value = AgeSession(key, AgeUiState.Done(r))
        }
    }

    /** Salva (cifrata) l'eta' con la voce di cronologia; [raisedTo] alza anche il livello mostrato in elenco (mai lo abbassa). */
    fun saveDomainAge(historyId: Long, r: app.eye.android.core.age.DomainAgeResult, raisedTo: app.eye.engine.Level?) {
        viewModelScope.launch {
            runCatching {
                c.history.setDomainAge(historyId, app.eye.android.data.DomainAgeJson.encode(r))
                if (raisedTo != null) c.history.setLevel(historyId, raisedTo.name)
            }
        }
    }

    /** Livello finale in cronologia (spareggio eta' dominio: SOSPETTO). */
    fun saveFinalLevel(historyId: Long, level: app.eye.engine.Level) {
        viewModelScope.launch { runCatching { c.history.setFinalLevel(historyId, level.name) } }
    }

    fun clearDomainAge() { ageJob?.cancel(); ageJob = null; _ageSession.value = AgeSession(0, AgeUiState.Idle) }
    fun setDomainAgeCheck(on: Boolean) = viewModelScope.launch { c.settings.setDomainAgeCheck(on) }
    fun setVtNoticeDismissed() = viewModelScope.launch { c.settings.setVtNoticeDismissed(true) }

    private val _aiAnalyzing = MutableStateFlow(false)
    /** true mentre l'analisi automatica dell'AI collegata e' in corso (indicatore «Analisi AI in corso…»). */
    val aiAnalyzing: StateFlow<Boolean> = _aiAnalyzing
    fun setAiAutoAnalysis(v: Boolean) = viewModelScope.launch { c.settings.setAiAutoAnalysis(v) }

    /** Con una chiave AI e l'analisi automatica attiva decide l'AI collegata (la chiave ha la precedenza); altrimenti Nano come in 1.8.0. */
    private suspend fun refineResult(r: app.eye.android.core.CheckResult): app.eye.android.core.CheckResult {
        val st = settings.value
        // il parere conservato con un avviso vale sempre (anche con l'analisi automatica spenta): l'avviso e la scheda restano coerenti
        return if (r.alertOpinion != null || (st.aiConfigured && st.aiAutoAnalysis)) refineWithAi(r, st) else refineWithNano(r)
    }

    private val _aiAutoFailed = MutableStateFlow(0)
    /** [aiKey] del testo la cui analisi automatica AI non e' riuscita (0 = nessuno): la scheda mostra «Analisi AI non riuscita» e «Riprova». */
    val aiAutoFailed: StateFlow<Int> = _aiAutoFailed

    /**
     * Dopo il verdetto delle regole: una chiamata all'AI collegata (testo oscurato; lettura 20 s, connessione 8 s, un secondo
     * tentativo entro ~30 s, vedi [AiVerifyRetry.forAutoAnalysis]). Esito salvato come parere AI (auto) in cronologia; il verdetto
     * finale lo decide [AiFinalVerdict]. Errore/timeout: restano le regole, ma l'insuccesso e' visibile ([aiAutoFailed]).
     */
    private suspend fun refineWithAi(r: app.eye.android.core.CheckResult, st: app.eye.android.data.Settings): app.eye.android.core.CheckResult {
        val text = r.originalText
        if (text.isBlank()) return r
        // avviso aperto: il parere dell'AI e' gia' stato ottenuto al momento dell'avviso, lo si riusa (stesso esito, nessuna attesa)
        r.alertOpinion?.let { stored ->
            _aiAutoFailed.value = 0
            val nv = applyAutoOpinion(aiKey(text), r.historyId, r.verdict, stored)
            return if (nv === r.verdict) r else r.copy(verdict = nv)
        }
        _aiAnalyzing.value = true
        try {
            val nv = runAutoAi(text, r.historyId, r.verdict, st) ?: return r
            return if (nv === r.verdict) r else r.copy(verdict = nv)
        } finally {
            _aiAnalyzing.value = false
        }
    }

    /** «Riprova» dopo un'analisi automatica non riuscita: stessa analisi, il verdetto si aggiorna dal parere automatico salvato. */
    fun retryAutoAi(text: String, historyId: Long?, verdict: app.eye.engine.Verdict) {
        val st = settings.value
        if (!st.aiConfigured || text.isBlank() || _aiAnalyzing.value) return
        _aiAnalyzing.value = true
        (c.appContext as app.eye.android.EyeApp).appScope.launch {
            try { runAutoAi(text, historyId, verdict, st) } finally { _aiAnalyzing.value = false }
        }
    }

    /** Parere automatico [saved] (appena ottenuto o conservato con l'avviso): in cronologia, nella sessione AI e nel verdetto finale ([AiFinalVerdict]). */
    private suspend fun applyAutoOpinion(key: Int, historyId: Long?, verdict: app.eye.engine.Verdict, saved: SavedAiOpinion): app.eye.engine.Verdict {
        historyId?.let { id -> runCatching { c.history.setAiOpinion(id, AiOpinionJson.encode(saved)) } }
        _ai.value = AiSession(key, AiUiState.Done(AiOutcome.Success(saved.opinion), saved))
        val nv = AiFinalVerdict.apply(verdict, saved.opinion.toLlm(), aiFinalNote(c.appContext, saved))
        if (nv !== verdict) historyId?.let { id -> runCatching { c.history.setFinalLevel(id, nv.level.name) } }
        return nv
    }

    /** Analisi AI automatica; null se non riuscita (e' segnalata in [aiAutoFailed]). Mai propaga eccezioni. */
    private suspend fun runAutoAi(text: String, historyId: Long?, verdict: app.eye.engine.Verdict, st: app.eye.android.data.Settings): app.eye.engine.Verdict? {
        val failKey = aiKey(text)
        try {
            val key = withContext(Dispatchers.IO) { st.aiKeyCipher?.let { KeyVault.decrypt(it) } }
            if (key == null) { _aiAutoFailed.value = failKey; return null }
            val cfg = AiConfig(st.aiProvider, st.aiModel, st.aiBaseUrl, key)
            val safe = if (st.aiSendUnredacted) text else Redactor.redactKeepLinks(text)
            val host = app.eye.android.core.ai.AiRequests.build(cfg, "x")?.url?.let { runCatching { java.net.URI(it).host }.getOrNull() }
            val outcome = withContext(Dispatchers.IO) {
                AiVerifyRetry.forAutoAnalysis { host != null && runCatching { java.net.InetAddress.getByName(host) }.isSuccess }
                    .run { ms -> aiService.ask(cfg, safe, quickMs = ms, connectMs = AiVerifyRetry.AUTO_CONNECT_MS) }
            }
            val op = (outcome as? AiOutcome.Success)?.opinion
            if (op == null) { _aiAutoFailed.value = failKey; return null }
            _aiAutoFailed.value = 0
            return applyAutoOpinion(failKey, historyId, verdict, SavedAiOpinion(op, st.aiProvider.id, cfg.model, System.currentTimeMillis(), auto = true))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            _aiAutoFailed.value = failKey
            return null
        }
    }

    /**
     * Prima di mostrare un SOSPETTO/PROBABILE_TRUFFA attende Nano (max 4 s): con confidenza alta e senza segnali gravi
     * abbassa di un gradino (SOSPETTO -> NESSUN_SEGNALE, PROBABILE_TRUFFA -> SOSPETTO), con motivo e spiegazione.
     */
    private suspend fun refineWithNano(r: app.eye.android.core.CheckResult): app.eye.android.core.CheckResult {
        val v = r.verdict
        if (v.level == app.eye.engine.Level.NESSUN_SEGNALE || LegitGate.hasGraveSignals(v) || r.originalText.isBlank()) return r
        if (runCatching { nano.status() }.getOrNull() != LlmStatus.AVAILABLE) return r
        val op = withTimeoutOrNull(NANO_WAIT_MS) { withContext(Dispatchers.Default) { nano.opinion(app.eye.engine.Input(r.originalText, Source.PASTE), v) } } ?: return r
        _nanoSession.value = NanoSession(aiKey(r.originalText), NanoUiState.Done(op)) // la card mostra la spiegazione senza richiamare Nano
        val nv = LegitGate.applyNano(v, op)
        r.historyId?.let { id ->
            runCatching {
                c.history.setNanoOpinion(id, app.eye.android.data.NanoOpinionJson.encode(op, System.currentTimeMillis()))
                if (nv !== v) c.history.setFinalLevel(id, nv.level.name)
            }
        }
        return if (nv === v) r else r.copy(verdict = nv)
    }

    fun clearNano() { nanoJob?.cancel(); nanoJob = null; _nanoSession.value = NanoSession(0, NanoUiState.Idle) }

    private val _aiKeyError = MutableStateFlow(false)
    /** true se l'ultima chiave inserita non è stata accettata (caratteri non validi o errore di cifratura). */
    val aiKeyError: StateFlow<Boolean> = _aiKeyError
    fun clearAiKeyError() { _aiKeyError.value = false }

    /**
     * Salva provider/modello/URL e, se [newKey] non è vuota, la chiave (validata e cifrata).
     * Cambiare provider, indirizzo o chiave azzera il consenso all'invio (il destinatario è cambiato).
     */
    fun saveAi(provider: AiProvider, model: String, baseUrl: String, newKey: String) = viewModelScope.launch {
        val cur = settings.value
        val key = AiKeys.clean(newKey)
        if (key.isNotEmpty() && !AiKeys.isValid(key)) { _aiKeyError.value = true; return@launch }
        var ct: String? = null
        if (key.isNotEmpty()) {
            ct = withContext(Dispatchers.IO) { runCatching { KeyVault.encrypt(key) }.getOrNull() }
            if (ct == null) { _aiKeyError.value = true; return@launch } // la chiave già salvata non si tocca
        }
        _aiKeyError.value = false
        val destinationChanged = provider != cur.aiProvider || baseUrl.trim() != cur.aiBaseUrl || ct != null
        c.settings.setAiConfig(provider, model, baseUrl)
        if (ct != null) c.settings.setAiKeyCipher(ct)
        if (destinationChanged) { c.settings.setAiConsent(false); c.settings.setAiSendUnredacted(false) }
    }

    fun removeAiKey() = viewModelScope.launch {
        c.settings.setAiKeyCipher(null)
        c.settings.setAiConsent(false)
        c.settings.setAiSendUnredacted(false)
        withContext(Dispatchers.IO) { KeyVault.deleteKey() }
        clearAi()
    }

    fun setThemeMode(m: app.eye.android.data.ThemeMode) = viewModelScope.launch { c.settings.setThemeMode(m) }
    fun setAiConsent(v: Boolean) = viewModelScope.launch { c.settings.setAiConsent(v) }
    fun setAiSendUnredacted(v: Boolean) = viewModelScope.launch { c.settings.setAiSendUnredacted(v) }

    /** «Prova connessione» con i valori del modulo (chiave digitata, altrimenti quella salvata). */
    fun testAi(provider: AiProvider, model: String, baseUrl: String, typedKey: String) {
        _aiTest.value = AiUiState.Loading
        val saved = settings.value.aiKeyCipher
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val typed = AiKeys.clean(typedKey)
                if (typed.isNotEmpty() && !AiKeys.isValid(typed)) return@withContext AiOutcome.Failure(AiError.BAD_KEY)
                val key = typed.ifEmpty { saved?.let { KeyVault.decrypt(it) }.orEmpty() }
                AiService().ask(AiConfig(provider, model, baseUrl, key), AiService.TEST_TEXT)
            }
            _aiTest.value = AiUiState.Done(outcome)
        }
    }


    // --- Avviso di aggiornamento dell'app (Google Play, flusso flexible): scheda in Home, mai un popup ---
    private val update = app.eye.android.core.update.UpdateController(
        app.eye.android.core.update.PlayUpdateClient(c.appContext), c.settings.updateSnooze, viewModelScope,
        notifyStore = c.settings.updateNotify,
    )
    val updateCard: StateFlow<app.eye.android.core.update.UpdateCardState> = update.state
    fun startUpdate(launcher: androidx.activity.result.ActivityResultLauncher<androidx.activity.result.IntentSenderRequest>) = update.start(launcher)
    fun updateLater() { viewModelScope.launch { update.later() } }
    fun restartForUpdate() = update.restart()

    // --- Eccezioni dell'utente ---
    val exceptions: StateFlow<List<app.eye.engine.UserException>> = c.exceptions.items

    /**
     * Salva un'eccezione dal verdetto mostrato e restituisce il verdetto aggiornato (null se non si è potuto cifrare).
     * Un'eccezione di segno opposto per lo stesso messaggio viene tolta, così l'ultima scelta prevale.
     */
    fun saveException(
        kind: app.eye.engine.ExceptionKind, result: CheckResult, current: app.eye.engine.Verdict, historyId: Long?,
        previous: app.eye.engine.Verdict = current, onDone: (ExceptionSaved?) -> Unit,
    ) {
        viewModelScope.launch {
            val saved = withContext(Dispatchers.Default) {
                val input = app.eye.engine.Input(result.originalText.take(CheckUseCase.MAX_CHARS), result.source ?: Source.PASTE, result.sender, result.origin)
                val fp = app.eye.engine.MessageFingerprint.of(input)
                if (fp.shingles.isEmpty()) return@withContext null
                val replaced = c.exceptions.snapshot().filter { it.kind != kind && app.eye.engine.UserExceptions.similar(it, fp) }
                replaced.forEach { c.exceptions.remove(it.id) }
                fun restore() = replaced.forEach { c.exceptions.add(it) }
                val e = app.eye.engine.UserExceptions.create(kind, current, fp, java.util.UUID.randomUUID().toString(), System.currentTimeMillis())
                if (!c.exceptions.add(e)) { restore(); return@withContext null }
                val nv = c.checker.analyze(input.copy(resolvedLinks = c.shortLinks.expandBlocking(input.text)))
                // l'eccezione non cambia nulla (es. link accorciato, numero nuovo): non si tiene, cosi' non finge di valere
                if (!app.eye.engine.UserExceptions.takesEffect(kind, nv)) { c.exceptions.remove(e.id); restore(); return@withContext ExceptionSaved(nv, null, emptyList()) }
                ExceptionSaved(nv, e.id, replaced)
            }
            // cronologia allineata alla scheda: livello, motivi e verdetto della voce (e marcatura per il filtro «Eccezioni»)
            if (saved?.id != null && historyId != null) runCatching {
                c.history.setExceptionSnapshot(historyId, saved.verdict.level.name, saved.verdict.reasonTexts(), app.eye.android.data.VerdictJson.encode(saved.verdict), CheckUseCase.exceptionKindOf(saved.verdict))
            }
            onDone(saved)
        }
    }

    /** Eccezione appena creata + verdetto risultante; [id] null = non applicabile (non salvata). [replaced] = eccezioni opposte tolte. */
    class ExceptionSaved(val verdict: app.eye.engine.Verdict, val id: String?, val replaced: List<app.eye.engine.UserException>)

    /** Annulla l'eccezione appena creata: la toglie, rimette quelle sostituite e riporta la voce di cronologia al verdetto precedente. */
    fun undoException(saved: ExceptionSaved, previous: app.eye.engine.Verdict, historyId: Long?) {
        val id = saved.id ?: return
        viewModelScope.launch {
            withContext(Dispatchers.Default) {
                c.exceptions.remove(id)
                saved.replaced.forEach { c.exceptions.add(it) }
            }
            if (historyId != null) runCatching {
                c.history.setExceptionSnapshot(historyId, previous.level.name, previous.reasonTexts(), app.eye.android.data.VerdictJson.encode(previous), CheckUseCase.exceptionKindOf(previous))
            }
        }
    }
    fun removeException(id: String) = c.exceptions.remove(id)
    fun clearExceptions() = c.exceptions.clear()

    // --- Stato dei feed ---
    val rulesStaleDays: StateFlow<Long?> = c.rulesStaleDays
    val campaignStaleDays: StateFlow<Long?> = c.campaignStaleDays

    /** Impostazioni › Info: versione regole, ultimo aggiornamento e consistenza dell'elenco siti malevoli. */
    class FeedInfo(val rulesVersion: Long, val lastUpdate: Long, val blocklist: app.eye.android.AppContainer.BlocklistSummary?, val numbers: app.eye.android.AppContainer.BlocklistSummary? = null, val modelVersion: Long = 0L, val numbersPublished: Boolean? = null)
    private val _feedInfo = MutableStateFlow(FeedInfo(c.rulesVersion.value, c.feedState.lastFeedUpdate(), null))
    val feedInfo: StateFlow<FeedInfo> = _feedInfo
    /** Rilegge le informazioni (carica l'elenco: fuori dal main thread). */
    fun refreshFeedInfo() {
        viewModelScope.launch {
            val bl = withContext(Dispatchers.IO) { runCatching { c.blocklistSummary() }.getOrNull() }
            val nm = withContext(Dispatchers.IO) { runCatching { c.numberlistSummary() }.getOrNull() }
            val mv = withContext(Dispatchers.IO) { runCatching { c.modelVersion() }.getOrDefault(0L) }
            _feedInfo.value = FeedInfo(c.rulesVersion.value, c.feedState.lastFeedUpdate(), bl, nm, mv, c.feedState.numbersPublished())
        }
    }
    fun setRetention(r: app.eye.android.data.HistoryRetention) = viewModelScope.launch { c.settings.setRetention(r); c.history.purge() }

    // --- Cronologia: salvate ---
    fun setSaved(id: Long, saved: Boolean) = viewModelScope.launch { c.history.setSaved(id, saved) }

    /** Salva (segnalibro) un verdetto che non è in cronologia (es. cronologia disattivata); [onId] riceve l'id creato. */
    fun saveBookmark(result: CheckResult, onId: (Long) -> Unit) = viewModelScope.launch {
        val v = result.verdict
        val id = c.history.save(
            v.level.name, Redactor.preview(result.originalText), v.reasonTexts(), result.originalText,
            app.eye.android.data.VerdictJson.encode(v), saved = true, exceptionKind = CheckUseCase.exceptionKindOf(v),
        )
        onId(id)
    }


    // --- Catalogo: schede statiche + campagne del feed firmato ---
    val catalog: StateFlow<List<app.eye.android.core.ScamCard>> = c.campaigns
        .map { app.eye.android.core.Catalog.merge(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, app.eye.android.core.Catalog.cards)
    private val _catalogUpdate = MutableStateFlow(CatalogUpdate.IDLE)
    val catalogUpdate: StateFlow<CatalogUpdate> = _catalogUpdate
    private val _lastCatalogCheck = MutableStateFlow(c.feedState.lastCampaignCheck())
    /** Ultimo controllo riuscito (ms), 0 = mai. */
    val lastCatalogCheck: StateFlow<Long> = _lastCatalogCheck

    /** «Aggiorna». Non ricontrolla prima di un'ora dall'ultimo controllo riuscito. */
    fun refreshCatalog() {
        if (_catalogUpdate.value == CatalogUpdate.LOADING) return
        _catalogUpdate.value = CatalogUpdate.LOADING
        viewModelScope.launch {
            // regole, campagne e elenco siti malevoli: un solo tasto (le campagne non si ricontrollano prima di un'ora)
            val all = withContext(Dispatchers.IO) { c.feedUpdater.updateAll(app.eye.android.core.feed.FeedUpdater.FREE_MIN_INTERVAL_MS) }
            val r = all.summary
            _lastCatalogCheck.value = c.feedState.lastCampaignCheck()
            if (all.rules is app.eye.android.core.feed.FeedResult.Updated) c.reloadRules()
            if (all.blocklist is app.eye.android.core.feed.FeedResult.Updated) c.reloadBlocklist()
            if (all.numbers is app.eye.android.core.feed.FeedResult.Updated) c.reloadNumberlist()
            refreshFeedInfo()
            _catalogUpdate.value = when (r) {
                is app.eye.android.core.feed.FeedResult.Updated -> { c.reloadCampaigns(); CatalogUpdate.UPDATED }
                app.eye.android.core.feed.FeedResult.UpToDate -> CatalogUpdate.UP_TO_DATE
                is app.eye.android.core.feed.FeedResult.Failed ->
                    if (r.why == app.eye.android.core.feed.FeedFailure.NETWORK) CatalogUpdate.OFFLINE else CatalogUpdate.ERROR
            }
        }
    }

    /** L'utente ha aperto il catalogo: le campagne attuali contano come «già viste» (niente avviso per quelle). */
    fun markCatalogSeen() {
        c.feedState.setSeenCampaignIds(c.campaigns.value.map { it.id }.toSet())
    }

    private val _openCatalog = MutableStateFlow(false)
    val openCatalog: StateFlow<Boolean> = _openCatalog
    fun requestOpenCatalog() { _openCatalog.value = true }
    fun catalogOpened() { _openCatalog.value = false }

    fun setAlertCampaigns(v: Boolean) = viewModelScope.launch { c.settings.setAlertCampaigns(v) }
    // --- Protezione automatica ---
    private val _listenerGranted = MutableStateFlow(false)
    /** Accesso alle notifiche realmente concesso dal sistema (si rilegge a ogni rientro nella schermata). */
    val listenerGranted: StateFlow<Boolean> = _listenerGranted
    private val _alertsAllowed = MutableStateFlow(true)
    val alertsAllowed: StateFlow<Boolean> = _alertsAllowed

    fun refreshAutoAccess(ctx: Context) {
        _listenerGranted.value = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        _alertsAllowed.value = app.eye.android.core.notif.AlertNotifier.canPost(ctx)
    }
    fun setAutoProtect(v: Boolean) {
        // prima abilita/disabilita il servizio (serve già attivo quando si apre la pagina di sistema), poi salva la scelta
        app.eye.android.core.notif.ListenerControl.setEnabled(c.appContext, v)
        viewModelScope.launch { c.settings.setAutoProtect(v) }
    }
    fun setAutoApp(pkg: String, enabled: Boolean) = viewModelScope.launch { c.settings.setAutoAppEnabled(pkg, enabled) }
    fun purgeHistory() = viewModelScope.launch { c.history.purge() }
    fun deleteHistory(id: Long) = viewModelScope.launch { c.history.delete(id) }
    fun deleteAllHistory(includeSaved: Boolean = true) = viewModelScope.launch { c.history.deleteAll(includeSaved) }
    fun setOnboardingSeen() = viewModelScope.launch { c.settings.setOnboardingSeen() }
    fun setFamilyMode(v: Boolean) = viewModelScope.launch { c.settings.setFamilyMode(v) }
    fun setSaveHistory(v: Boolean) = viewModelScope.launch { c.settings.setSaveHistory(v) }
    fun clearAllData() = viewModelScope.launch {
        c.history.deleteAll()
        c.alerts.purge(-1) // tutti gli avvisi in attesa
        c.exceptions.clear()
        c.settings.clearAll()
        app.eye.android.core.notif.ListenerControl.setEnabled(c.appContext, false)
        withContext(Dispatchers.IO) { KeyVault.deleteKey(); app.eye.android.data.HistoryVault.deleteKey(); app.eye.android.data.ExceptionsVault.deleteKey() }
        withContext(Dispatchers.IO) { app.eye.android.core.ShareCard.clearCache(c.appContext) } // F-05
        c.feedState.clear()
        withContext(Dispatchers.IO) { c.domainAge.clear() }
    }

    class Factory(private val c: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(c) as T
    }
}

sealed interface AiUiState {
    data object Idle : AiUiState
    data object Loading : AiUiState
    data class Done(val outcome: AiOutcome, val saved: SavedAiOpinion? = null) : AiUiState
}

/** Stato della richiesta AI per il testo identificato da [key] (vedi [aiKey]). */
data class AiSession(val key: Int, val state: AiUiState)

sealed interface AgeUiState {
    data object Idle : AgeUiState
    data object Loading : AgeUiState
    data class Done(val result: app.eye.android.core.age.DomainAgeResult) : AgeUiState
}

data class AgeSession(val key: Int, val state: AgeUiState)

sealed interface NanoUiState {
    data object Idle : NanoUiState
    data object Loading : NanoUiState
    /** [opinion] null = parere non disponibile (timeout, app in background, errore). */
    data class Done(val opinion: LlmOpinion?) : NanoUiState
}

data class NanoSession(val key: Int, val state: NanoUiState)

fun aiKey(text: String): Int = text.hashCode()

/** Identificativo del servizio gratuito nei pareri salvati (non e' un provider con chiave). */
const val FREE_PROVIDER_ID = "pollinations"

/** Motivo (condivisione, PDF) quando il verdetto dell'AI collegata cambia il livello. */
fun aiFinalNote(ctx: android.content.Context, s: SavedAiOpinion): String =
    ctx.getString(app.eye.android.R.string.ai_final_reason, ctx.getString(AiProvider.fromId(s.providerId).labelRes()), s.opinion.reasons.firstOrNull() ?: s.opinion.advice)
private const val NANO_WAIT_MS = 4_000L
/** Vecchio formato (AIza + 35 caratteri) e nuovo formato («AQ.» + 30-200 caratteri). */
internal val GOOGLE_KEY = Regex("""^(?:AIza[0-9A-Za-z_-]{35}|AQ\.[0-9A-Za-z._-]{28,197})$""")

/** Esito dell'ultimo «Aggiorna» del catalogo. */
enum class CatalogUpdate { IDLE, LOADING, UPDATED, UP_TO_DATE, OFFLINE, ERROR }
