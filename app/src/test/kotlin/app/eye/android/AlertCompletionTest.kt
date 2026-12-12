package app.eye.android

import app.eye.android.core.ai.AiJudgement
import app.eye.android.core.ai.AiOpinion
import app.eye.android.core.ai.AiOutcome
import app.eye.android.core.notif.AlertBackend
import app.eye.android.core.notif.AlertCompletion
import app.eye.android.core.notif.AlertReason
import app.eye.android.core.notif.AlertStore
import app.eye.android.core.notif.AlertVerifier
import app.eye.android.core.notif.CompletionStep
import app.eye.android.core.notif.VerifyDecision
import app.eye.android.core.notif.VerifyPolicy
import app.eye.android.data.SavedAiOpinion
import app.eye.android.data.TextCrypto
import app.eye.engine.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Completamento in background degli avvisi partiti senza parere AI (decisione, aggiornamento silenzioso, avviso gia' aperto). */
class AlertCompletionTest {
    private fun op(j: AiJudgement, c: Double = 0.95) = AiOpinion(j, listOf("r"), "a", c)
    private fun saved(j: AiJudgement) = SavedAiOpinion(op(j), "gemini", "m", 1L, auto = true)
    private fun ev(d: VerifyDecision, o: SavedAiOpinion? = null, l: Level? = null) = AlertVerifier.Evaluated(d, o, l)

    private object Rot : TextCrypto {
        override fun encrypt(plain: String) = "enc:" + plain.reversed()
        override fun decrypt(stored: String) = stored.takeIf { it.startsWith("enc:") }?.removePrefix("enc:")?.reversed()
    }
    private class Mem : AlertBackend {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun keys() = m.keys.toSet()
    }

    @Test fun neededOnlyWithoutOpinionRecoverableReasonAndActiveVerify() {
        assertTrue(AlertCompletion.needed(VerifyDecision.Alert(AlertReason.NETWORK), true))
        assertTrue(AlertCompletion.needed(VerifyDecision.Alert(AlertReason.GRAVE), true))
        assertFalse(AlertCompletion.needed(VerifyDecision.Alert(AlertReason.NETWORK), false))
        assertFalse(AlertCompletion.needed(VerifyDecision.Alert(AlertReason.NOT_VERIFIED), true))
        assertFalse(AlertCompletion.needed(VerifyDecision.Alert(AlertReason.AI_NOT_LEGIT, saved(AiJudgement.TRUFFA)), true))
    }

    @Test fun legitOpinionUpdatesSilentlyOtherOpinionsOnlyAttach() {
        val legit = saved(AiJudgement.NESSUN_SEGNALE)
        assertEquals(CompletionStep.SilentLegit(legit, null), AlertCompletion.decide(ev(VerifyDecision.Dismiss, legit), 0))
        // LegitGate non consente (mayDismiss falso): la politica da' Alert e il parere si allega soltanto
        val low = VerifyPolicy.decide(AiOutcome.Success(op(AiJudgement.NESSUN_SEGNALE, 0.3)), false) { false }
        assertEquals(CompletionStep.Attach(legit, null), AlertCompletion.decide(ev(low, legit), 0))
        val scam = saved(AiJudgement.TRUFFA)
        assertEquals(CompletionStep.Attach(scam, null), AlertCompletion.decide(ev(VerifyDecision.Alert(AlertReason.AI_NOT_LEGIT, scam), scam), 0))
        // segnali gravi: mai Dismiss, quindi mai aggiornamento silenzioso
        val grave = VerifyPolicy.decide(AiOutcome.Success(op(AiJudgement.NESSUN_SEGNALE)), true) { true }
        assertTrue(AlertCompletion.decide(ev(grave, legit), 0) is CompletionStep.Attach)
    }

    @Test fun failuresRetryUntilAttemptCap() {
        val f = ev(VerifyDecision.Alert(AlertReason.NETWORK))
        assertEquals(CompletionStep.Retry, AlertCompletion.decide(f, 0))
        assertEquals(CompletionStep.Done, AlertCompletion.decide(f, AlertCompletion.MAX_ATTEMPTS - 1))
        assertEquals(CompletionStep.Done, AlertCompletion.decide(ev(VerifyDecision.Alert(AlertReason.NOT_VERIFIED)), 0))
    }

    @Test fun nothingToDoOnOpenedDiscardedOrAlreadyAnswered() {
        val s = AlertStore(Mem(), Rot)
        s.put(1, "t", "SOSPETTO", verdictJson = "{}")
        assertTrue(AlertCompletion.shouldRun(s.peek(1)))
        s.takeAlert(1) // aperto dall'utente
        assertFalse(AlertCompletion.shouldRun(s.peek(1)))
        assertFalse(s.attachOpinion(1, "{}")) // l'avviso non rinasce
        assertNull(s.peek(1))
        s.put(2, "t", "SOSPETTO", verdictJson = "{}", aiOpinionJson = "{\"x\":1}")
        assertFalse(AlertCompletion.shouldRun(s.peek(2))) // gia' con parere
        s.put(3, "t", "SOSPETTO") // senza verdetto salvato: nulla da rivalutare
        assertFalse(AlertCompletion.shouldRun(s.peek(3)))
    }

    @Test fun attachKeepsTextAndOpensNormally() {
        val s = AlertStore(Mem(), Rot)
        s.put(4, "testo", "PROBABILE_TRUFFA", "pkg", "mitt", "NETWORK", verdictJson = "{}")
        assertTrue(s.attachOpinion(4, "{\"o\":1}", level = "SOSPETTO"))
        val a = s.takeAlert(4)!!
        assertEquals("testo", a.text); assertEquals("{\"o\":1}", a.aiOpinionJson); assertEquals("SOSPETTO", a.level); assertEquals("NETWORK", a.reason)
    }
}
