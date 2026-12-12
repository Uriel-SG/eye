package app.eye.android.core.notif

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.eye.android.BuildConfig
import app.eye.android.EyeApp
import app.eye.android.R
import app.eye.android.core.Redactor
import app.eye.android.core.ai.AiConfig
import app.eye.android.core.ai.AiOpinion
import app.eye.android.core.ai.AiOutcome
import app.eye.android.core.ai.AiRequests
import app.eye.android.core.ai.AiService
import app.eye.android.core.ai.toLlm
import app.eye.android.data.KeyVault
import app.eye.android.data.SavedAiOpinion
import app.eye.android.data.VerdictJson
import app.eye.engine.AlertPolicy
import app.eye.engine.AlertTier
import app.eye.engine.Level
import app.eye.engine.Verdict
import app.eye.engine.enrich.DomainAge
import app.eye.engine.llm.AgeTiebreak
import app.eye.engine.llm.AiFinalVerdict
import app.eye.engine.llm.LegitGate
import app.eye.engine.llm.LlmVerdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/**
 * Verifica opt-in con l'AI dell'utente prima di un avviso (testo oscurato, 20 s a tentativo, circa 45 s in tutto, un secondo tentativo se la rete
 * torna, vedi [AiVerifyRetry]). Bloccante: chiamare da un thread di lavoro. Fail-safe: qualsiasi errore = avviso.
 * Se l'AI ritiene il messaggio legittimo l'analisi finisce in cronologia (se attiva) e l'esito e' [VerifyDecision.Dismiss].
 * Con segnali gravi l'AI e' interpellata comunque, ma l'avviso non viene mai scartato: il parere ottenuto resta con l'avviso e si riusa all'apertura.
 */
object AlertVerifier {
    fun verify(app: EyeApp, text: String, verdict: Verdict, limiter: AiCallLimiter? = null): VerifyDecision = evaluate(app, text, verdict, limiter, saveDismissed = true).decision

    /** true se la verifica AI prima dell'avviso e' attiva e l'AI e' collegata (altrimenti niente completamento in background). */
    fun verifyActive(app: EyeApp): Boolean = runCatching {
        val st = runBlocking { app.container.settings.settings.first() }
        st.aiVerifyBeforeAlert && st.aiConfigured && st.aiKeyCipher != null
    }.getOrDefault(false)

    /**
     * Esito completo della verifica: [decision] e, anche per un [VerifyDecision.Dismiss], il parere ottenuto ([opinion]).
     * [saveDismissed] false: un esito legittimo non scrive in cronologia (avviso gia' pubblicato, lo aggiorna il chiamante).
     */
    class Evaluated(val decision: VerifyDecision, val opinion: SavedAiOpinion?, val level: Level?)

    fun evaluate(app: EyeApp, text: String, verdict: Verdict, limiter: AiCallLimiter? = null, saveDismissed: Boolean = true): Evaluated = try {
        if (verdict.level == Level.NESSUN_SEGNALE) Evaluated(VerifyDecision.Alert(AlertReason.GRAVE), null, null)
        else {
            val grave = LegitGate.hasGraveSignals(verdict)
            val ctx = app.applicationContext
            val st = runBlocking { app.container.settings.settings.first() }
            val key = if (st.aiVerifyBeforeAlert && st.aiConfigured) st.aiKeyCipher?.let { KeyVault.decrypt(it) } else null
            var model = st.aiModel
            // stesso tetto del controllo AI in background: raggiunto = nessuna chiamata, avviso come se l'AI non rispondesse
            val limited = key != null && !(limiter ?: AiCallLimiter.shared(app)).tryAcquire()
            val out: AiOutcome? = if (key == null || limited) null else {
                val cfg = AiConfig(st.aiProvider, st.aiModel, st.aiBaseUrl, key)
                model = cfg.model
                val safe = Redactor.redactKeepLinks(text)
                val svc = AiService()
                val host = AiRequests.build(cfg, "x")?.url?.let { runCatching { java.net.URI(it).host }.getOrNull() }
                // senza permesso di stato rete: la rete "c'e'" se il nome del servizio si risolve
                AiVerifyRetry({ host != null && runCatching { java.net.InetAddress.getByName(host) }.isSuccess }).run { ms -> svc.ask(cfg, safe, quickMs = ms) }
            }
            val op = (out as? AiOutcome.Success)?.opinion
            // spareggio eta' dominio (opt-in): con segnali gravi di solo dominio ambiguo l'AI puo' abbassare a SOSPETTO
            val lowered = if (grave && st.domainAgeCheck && op != null) ageLowered(app, verdict, op) else null
            val shown = if (lowered != null) verdict.copy(level = lowered) else verdict
            var d: VerifyDecision = if (limited) VerifyDecision.Alert(AlertReason.AI_LIMIT) else VerifyPolicy.decide(out, grave) { o -> LegitGate.mayDismiss(verdict, true, o.confidence) }
            // SOSPETTO segue la politica normale degli avvisi: se non avviserebbe, niente avviso e analisi in cronologia
            if (lowered != null && AlertPolicy.tierFor(lowered, verdict.reasons.map { it.ruleId }, verdict.vectors) != AlertTier.ALERT) d = VerifyDecision.Dismiss
            if (d is VerifyDecision.Dismiss && saveDismissed && st.saveHistory) runBlocking {
                val note = ctx.getString(R.string.alert_not_sent_note)
                app.container.history.save(
                    shown.level.name, Redactor.preview(text), listOf(note) + verdict.reasons.map { it.text }, text, VerdictJson.encode(shown),
                )
            }
            val saved = op?.let { SavedAiOpinion(it, st.aiProvider.id, model, System.currentTimeMillis(), auto = true) }
            if (d is VerifyDecision.Alert) Evaluated(d.copy(opinion = saved, level = lowered), saved, lowered) else Evaluated(d, saved, lowered)
        }
    } catch (_: Exception) {
        Evaluated(VerifyDecision.Alert(AlertReason.AI_ERROR), null, null)
    }

    /** Spareggio eta' dominio: SOSPETTO se vale [AgeTiebreak] (eta' RDAP con timeout 5 s); null = nessun abbassamento (fail-safe). */
    private fun ageLowered(app: EyeApp, verdict: Verdict, opinion: AiOpinion): Level? = try {
        val llm = opinion.toLlm()
        val involved = if (llm.verdict == LlmVerdict.LEGITTIMO && llm.confidence >= AgeTiebreak.CONFIDENCE) AgeTiebreak.involvedDomains(verdict) else null
        val cands = involved?.let { DomainAge.candidates(it, app.container.lists) }
        if (involved == null || cands == null || cands.size < involved.size) null
        else {
            val r = runBlocking { withTimeoutOrNull(AGE_TIMEOUT_MS) { app.container.domainAge.check(cands) } }
            if (r == null || r.incomplete) null
            else AiFinalVerdict.finalLevel(verdict, llm, DomainAge.ageMap(r.entries, r.checkedAt)).takeIf { it == Level.SOSPETTO }
        }
    } catch (_: Exception) {
        null
    }

    private const val AGE_TIMEOUT_MS = 5_000L

    /** Pubblica l'avviso gia' salvato in [AlertStore] (stessa notifica di EyeNotificationListener). false se non pubblicato. */
    fun publish(app: EyeApp, id: Int, level: Level, pkg: String, loud: Boolean): Boolean {
        val label = MonitoredApps.presets(BuildConfig.DEBUG).firstOrNull { it.pkg == pkg }?.label ?: pkg
        return AlertNotifier.post(app.applicationContext, label, level, id, loud)
    }

    /** Aggiorna in silenzio la notifica dell'avviso: «verificato, sembra legittimo» (stesso id, nessun suono). */
    fun publishVerifiedLegit(app: EyeApp, id: Int): Boolean = AlertNotifier.postVerifiedLegit(app.applicationContext, id)

    private const val TAG_VERIFY = "alert-verify-"
    private const val TAG_DEADLINE = "alert-deadline-"

    fun cancelDeadline(ctx: Context, id: Int) { runCatching { WorkManager.getInstance(ctx).cancelUniqueWork(TAG_DEADLINE + id) } }
    fun cancelVerify(ctx: Context, id: Int) { runCatching { WorkManager.getInstance(ctx).cancelUniqueWork(TAG_VERIFY + id) } }
}

/**
 * Esegue un avviso rimandato da una versione 1.9.1 (dalla 1.9.2 nulla lo mette piu' in coda: resta per non perdere gli avvisi
 * ancora in attesa dopo l'aggiornamento). Prende l'avviso in modo atomico ([AlertStore.claimPending]); se e' gia' stato preso da altri
 * non fa nulla. Modo verifica: ripete la verifica AI e poi pubblica o scarta; modo scadenza: pubblica. Qualsiasi errore: avviso.
 */
class DeferredAlertWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? EyeApp ?: return@withContext Result.success()
        val id = inputData.getInt(KEY_ID, Int.MIN_VALUE)
        if (id == Int.MIN_VALUE) return@withContext Result.success()
        val deadline = inputData.getBoolean(KEY_DEADLINE, false)
        val store = app.container.alerts
        val pending = store.claimPending(id) ?: return@withContext Result.success()
        val level = runCatching { Level.valueOf(pending.level) }.getOrDefault(Level.SOSPETTO)
        var post = true
        try {
            if (!deadline) {
                AlertVerifier.cancelDeadline(applicationContext, id)
                val verdict = pending.verdictJson?.let { VerdictJson.decode(it) }
                if (verdict != null) when (val d = AlertVerifier.verify(app, pending.text, verdict)) {
                    VerifyDecision.Dismiss -> { store.discard(id); post = false }
                    is VerifyDecision.Alert -> store.setReason(id, d.reason.name)
                }
            } else AlertVerifier.cancelVerify(applicationContext, id)
        } catch (_: Exception) {
            post = true
        }
        if (post) {
            val loud = EyeNotificationListener.allowLoud(applicationContext.packageName)
            if (!AlertVerifier.publish(app, id, level, pending.origin ?: "", loud)) store.discard(id)
        }
        Result.success()
    }

    companion object {
        const val KEY_ID = "id"
        const val KEY_DEADLINE = "deadline"
    }
}
