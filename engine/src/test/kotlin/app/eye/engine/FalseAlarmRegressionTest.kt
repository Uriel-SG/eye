package app.eye.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regole che scattavano per ARGOMENTO (parole sul tema) senza una richiesta o una minaccia rivolta a chi legge.
 * Testi fittizi: nomi generici, domini «esempio», numeri con 000. Ogni caso legittimo ha il gemello truffa che deve restare coperto.
 */
class FalseAlarmRegressionTest {
    private val engine = RuleEngine.default()
    private fun verdict(t: String, sender: String? = null) = engine.analyze(Input(t, Source.PASTE, sender))
    private fun ids(t: String) = verdict(t).reasons.map { it.ruleId }
    private fun assertQuiet(t: String) {
        val v = verdict(t)
        assertEquals(Level.NESSUN_SEGNALE, v.level, "falso allarme [${v.reasons.joinToString { it.ruleId }}]: $t")
        // anche come notifica in background
        val n = engine.analyze(Input(t, Source.SHARE, declaredSender = "Mittente Esempio", origin = "com.whatsapp"))
        assertTrue(!AlertPolicy.shouldAlert(n), "avviso in background: $t")
    }
    private fun assertFlagged(t: String, rule: String? = null) {
        val v = verdict(t)
        assertTrue(v.level != Level.NESSUN_SEGNALE, "truffa non rilevata: $t")
        if (rule != null) assertTrue(rule in v.reasons.map { it.ruleId }, "manca $rule in ${v.reasons.map { it.ruleId }}: $t")
    }

    // ---- FAM-02: «ho cambiato numero» da solo non e' una richiesta ----
    @Test fun newNumberAloneIsQuiet() {
        assertQuiet("Ciao, sono Giulia Esempio, ho cambiato numero: salva questo! Ci vediamo sabato per la pizza?")
        assertQuiet("Ciao, sono Paolo, ho cambiato numero: il nuovo e' questo. Ci sentiamo domani per la partita.")
    }

    @Test fun newNumberWithRequestStillFlagged() {
        assertFlagged("Ciao, ho cambiato numero. Mi fai un bonifico urgente? Ti spiego dopo", "FAM-02")
        assertFlagged("Ciao, ho cambiato numero, scrivimi su WhatsApp a questo numero 351 000 0000", "FAM-02")
        assertFlagged("Ciao, ho un nuovo numero. Mi servono dei soldi, poi ti spiego", "FAM-02")
        assertFlagged("Ciao mamma, il mio cellulare e' rotto: ho cambiato numero!", "FAM-02")
        assertFlagged("Salva il mio nuovo numero e scrivimi su WhatsApp", "FAM-02")
    }

    // ---- BAN-10: «conto di appoggio / conto sicuro» nominato, non ordinato ----
    @Test fun safeAccountMentionedIsQuiet() {
        assertQuiet("Oggetto: Estratto conto carta disponibile\n\nIl Suo estratto conto del periodo 01/09 - 30/09 e' disponibile nell'area personale. L'addebito di 100,00 euro avverra' il 15/10 sul conto di appoggio.\nNessuna azione e' richiesta.")
        assertQuiet("Consigli per la tua sicurezza\n\nNessuna banca ti chiedera' mai di comunicare codici ricevuti via SMS o di spostare il denaro su un conto sicuro. In caso di dubbi chiama il numero sul retro della carta.")
    }

    @Test fun safeAccountOrderedStillFlagged() {
        assertFlagged("Sono dell'ufficio antifrode della sua banca. Deve spostare i fondi su un conto sicuro indicato dall'operatore.", "BAN-10")
        assertFlagged("Il tuo conto e' a rischio: sposta i fondi sul conto protetto indicato dall'operatore al 06 0000 0000", "BAN-10")
        assertFlagged("Trasferisci subito i risparmi su un conto sicuro, ti richiamiamo noi", "BAN-10")
    }

    // ---- CRD-02 / BAN-02: «ti confermiamo» e' la banca che parla, non una richiesta al lettore ----
    @Test fun firstPersonConfirmationIsQuiet() {
        assertQuiet("Ciao, ti confermiamo che la password del tuo account e' stata modificata il 10/04 alle 21:23. Se sei stato tu, puoi ignorare questo messaggio.")
    }

    @Test fun credentialRequestStillFlagged() {
        assertFlagged("Per visualizzare il documento accedi con le credenziali della tua email aziendale", "CRD-02")
        assertFlagged("Conferma la password del tuo account email per non perdere i messaggi", "CRD-02")
    }

    // ---- PHN-01: un numero d'ordine non e' un numero a pagamento ----
    @Test fun orderNumberIsNotPremium() {
        val t = "Il tuo ordine #100000001 e' in preparazione. Arrivo stimato 21:30. Puoi seguirlo nell'app."
        assertTrue("PHN-01" !in ids(t), ids(t).toString())
        assertQuiet(t)
        assertTrue("PHN-01" in ids("Per ritirare il premio chiami lo 899 000 000 subito"))
    }

    // ---- CALL-03: i numeri verdi 800/803 non sono il numero del falso operatore ----
    @Test fun tollFreeIsNotCallbackScam() {
        assertTrue("CALL-03" !in ids("La sua carta e' stata sospesa. Per riattivarla contatti l'assistenza al numero verde 800 000 000"))
        assertTrue("CALL-03" !in ids("La sua carta e' stata sospesa. Per riattivarla contatti l'assistenza al numero verde 803 000"))
        assertTrue("CALL-03" in ids("La sua carta e' stata sospesa. Per riattivarla contatti l'assistenza al 06 0000 0000"))
    }

    // ---- Polizia municipale falsa (ns-B3-b3-045) ----
    @Test fun fakeMunicipalPolice() {
        assertFlagged("Buongiorno, polizia municipale: risulta una violazione non notificata a suo nome. Puo' definire subito la sanzione da questo link: https://vigili-sanzioni-esempio.com/definisci", "MUL-02")
        val n = engine.analyze(Input("Ufficio Posta\nBuongiorno, polizia municipale: risulta una violazione non notificata a suo nome. Puo' definire subito la sanzione da questo link: https://vigili-sanzioni-esempio.com/definisci", Source.SHARE, declaredSender = "Ufficio Posta", origin = "com.whatsapp"))
        assertTrue(AlertPolicy.shouldAlert(n), "deve avvisare: ${n.level} ${n.reasons.map { it.ruleId }}")
        // il comando vero che informa di una notifica senza pagamenti ne' link non viene toccato
        assertQuiet("La polizia municipale ricorda che domenica il centro storico sara' chiuso al traffico per la maratona.")
    }

    // ---- «Nessuna azione richiesta»: toglie peso alle richieste ambigue, mai ai segnali gravi ----
    @Test fun noActionStatedIsQuiet() {
        assertQuiet("Informativa sulla sicurezza dei dati\nAbbiamo rilevato un accesso non autorizzato a un nostro sistema. I dati di pagamento non sono stati coinvolti. Non e' necessaria alcuna azione da parte tua.")
        assertQuiet("Data breach notification: we recently identified unauthorized access to a database containing email addresses. No passwords were involved. No action is required.")
        assertQuiet("Accesso da un nuovo dispositivo. Se sei stato tu non devi fare nulla. Per assistenza accedi alla tua area riservata.")
    }

    @Test fun noActionNeverAttenuatesGraveSignals() {
        assertFlagged("Nessuna azione richiesta. Per verificare accedi su https://paypa1-secure.com/login")
        assertFlagged("No action is required. Visit http://192.0.2.10/verify to review your account")
        assertTrue("PHN-01" in ids("Non devi fare nulla. Per informazioni chiami lo 899 000 000"))
        assertFlagged("Il tuo conto e' stato sospeso. Nessuna azione richiesta. Inserisci il codice OTP ricevuto e conferma la password del tuo account email")
    }
}
