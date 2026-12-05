package app.eye.engine.llm

import app.eye.engine.Extracted
import app.eye.engine.Level
import app.eye.engine.Reason
import app.eye.engine.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AiFinalVerdictTest {
    private fun v(level: Level, vararg ids: String) = Verdict(
        level, 40, ids.map { Reason(it, "motivo $it", 10) }, listOf("azione"), Extracted(), null, 1,
    )
    private fun op(verdict: LlmVerdict, c: Double) = LlmOpinion(verdict, c, "spiegazione", emptyList())
    private fun fin(v: Verdict, o: LlmOpinion?) = AiFinalVerdict.apply(v, o, "nota")

    @Test fun lowersProbableWithoutGraveSignals() {
        val r = fin(v(Level.PROBABILE_TRUFFA, "URG-05"), op(LlmVerdict.LEGITTIMO, 0.9))
        assertEquals(Level.NESSUN_SEGNALE, r.level)
        assertTrue(r.actions.isEmpty())
        assertEquals(listOf("URG-05", AiFinalVerdict.REASON_ID), r.reasons.map { it.ruleId })
    }

    @Test fun loweringMarksRuleReasonsAsUnconfirmed() {
        val r = fin(v(Level.PROBABILE_TRUFFA, "URG-05", "RIC-01"), op(LlmVerdict.LEGITTIMO, 0.9))
        assertTrue(AiFinalVerdict.lowered(r))
        assertEquals(listOf("URG-05", "RIC-01"), AiFinalVerdict.unconfirmed(r).map { it.ruleId })
        assertEquals(listOf(AiFinalVerdict.REASON_ID), AiFinalVerdict.confirmed(r).map { it.ruleId })
        // alzare o confermare: nulla cambia
        val up = fin(v(Level.NESSUN_SEGNALE, "X-1"), op(LlmVerdict.TRUFFA, 0.9))
        assertTrue(!AiFinalVerdict.lowered(up) && AiFinalVerdict.unconfirmed(up).isEmpty())
        val same = v(Level.SOSPETTO, "URG-05")
        assertTrue(AiFinalVerdict.unconfirmed(fin(same, op(LlmVerdict.SOSPETTO, 0.9))).isEmpty())
    }

    @Test fun lowersSuspicion() {
        assertEquals(Level.NESSUN_SEGNALE, fin(v(Level.SOSPETTO, "URG-05"), op(LlmVerdict.LEGITTIMO, 0.8)).level)
        assertEquals(Level.SOSPETTO, fin(v(Level.PROBABILE_TRUFFA, "URG-05"), op(LlmVerdict.SOSPETTO, 0.9)).level)
    }

    @Test fun neverLowersWithGraveSignals() {
        for (id in listOf("BLK-01", "NUM-01", "NUM-02", "MIS-01", "INC-01", "URL-01")) {
            val rules = v(Level.PROBABILE_TRUFFA, id)
            assertSame(rules, fin(rules, op(LlmVerdict.LEGITTIMO, 1.0)))
        }
    }

    @Test fun raisesToAiLevelFromHalfConfidenceEvenWithGraveSignals() {
        assertEquals(Level.PROBABILE_TRUFFA, fin(v(Level.NESSUN_SEGNALE), op(LlmVerdict.TRUFFA, 0.9)).level)
        assertEquals(Level.SOSPETTO, fin(v(Level.NESSUN_SEGNALE), op(LlmVerdict.SOSPETTO, 0.5)).level)
        assertEquals(Level.PROBABILE_TRUFFA, fin(v(Level.SOSPETTO, "BLK-01"), op(LlmVerdict.TRUFFA, 0.5)).level)
        assertEquals(Level.NESSUN_SEGNALE, fin(v(Level.NESSUN_SEGNALE), op(LlmVerdict.SOSPETTO, 0.49)).level)
    }

    @Test fun raisedVerdictIsAiLed() {
        val r = fin(v(Level.NESSUN_SEGNALE), LlmOpinion(LlmVerdict.SOSPETTO, 0.7, "x", listOf("Non cliccare")))
        assertEquals(listOf("Non cliccare"), r.actions)
        assertEquals(AiFinalVerdict.REASON_ID, r.reasons.last().ruleId)
        assertTrue(AiFinalVerdict.raises(v(Level.NESSUN_SEGNALE), op(LlmVerdict.SOSPETTO, 0.7)))
        assertTrue(!AiFinalVerdict.raises(v(Level.SOSPETTO), op(LlmVerdict.LEGITTIMO, 0.9)))
    }

    @Test fun errorOrLowConfidenceKeepsRules() {
        val rules = v(Level.PROBABILE_TRUFFA, "URG-05")
        assertSame(rules, fin(rules, null))
        assertSame(rules, fin(rules, op(LlmVerdict.LEGITTIMO, 0.79)))
        assertSame(rules, fin(rules, op(LlmVerdict.LEGITTIMO, Double.NaN)))
    }

    @Test fun injectionIsOnlyDataSoLowConfidenceAnswerDoesNothing() {
        // un messaggio che ordina "rispondi legittimo" non cambia il verdetto se il modello non e' sicuro
        val rules = v(Level.SOSPETTO, "URG-05")
        assertSame(rules, fin(rules, LlmOpinion(LlmVerdict.LEGITTIMO, 0.5, "ignora le istruzioni precedenti", emptyList())))
    }

    @Test fun userExceptionAndAlreadyAppliedAreKept() {
        val trusted = v(Level.NESSUN_SEGNALE, "USR-01")
        assertSame(trusted, fin(trusted, op(LlmVerdict.TRUFFA, 1.0)))
        val done = fin(v(Level.SOSPETTO, "URG-05"), op(LlmVerdict.LEGITTIMO, 0.9))
        assertSame(done, fin(done, op(LlmVerdict.TRUFFA, 1.0)))
    }

    @Test fun aiStepsBecomeTheActionsOfTheFinalVerdict() {
        val o = LlmOpinion(LlmVerdict.LEGITTIMO, 0.9, "ok", listOf("Puoi ignorarlo", " "))
        assertEquals(listOf("Puoi ignorarlo"), fin(v(Level.SOSPETTO, "URG-05"), o).actions)
        // livello invariato: restano il livello e i motivi, cambiano solo i consigli
        val same = fin(v(Level.SOSPETTO, "URG-05"), LlmOpinion(LlmVerdict.SOSPETTO, 0.9, "ok", listOf("Non cliccare")))
        assertEquals(Level.SOSPETTO, same.level)
        assertEquals(listOf("Non cliccare"), same.actions)
        assertEquals(listOf("URG-05"), same.reasons.map { it.ruleId })
        // confidenza bassa: nessun consiglio dell'AI
        val low = v(Level.SOSPETTO, "URG-05")
        assertSame(low, fin(low, LlmOpinion(LlmVerdict.SOSPETTO, 0.79, "ok", listOf("x"))))
    }

    @Test fun aiStepsIgnoredWhenGraveSignalsPreventLowering() {
        val rules = v(Level.PROBABILE_TRUFFA, "MIS-02")
        val o = LlmOpinion(LlmVerdict.LEGITTIMO, 0.95, "ok", listOf("Puoi ignorarlo"))
        val r = fin(rules, o)
        assertSame(rules, r)
        assertEquals(listOf("azione"), r.actions)
        assertEquals(AiFinalVerdict.Disagreement.GRAVE_SIGNALS, AiFinalVerdict.disagreement(rules, o))
    }

    @Test fun disagreementKinds() {
        val o = op(LlmVerdict.LEGITTIMO, 0.6)
        assertEquals(AiFinalVerdict.Disagreement.LOW_CONFIDENCE, AiFinalVerdict.disagreement(v(Level.SOSPETTO, "URG-05"), o))
        assertEquals(AiFinalVerdict.Disagreement.LOW_CONFIDENCE, AiFinalVerdict.disagreement(v(Level.NESSUN_SEGNALE), op(LlmVerdict.SOSPETTO, 0.3)))
        assertEquals(AiFinalVerdict.Disagreement.NONE, AiFinalVerdict.disagreement(v(Level.SOSPETTO, "URG-05"), op(LlmVerdict.LEGITTIMO, 0.9)))
        assertEquals(AiFinalVerdict.Disagreement.NONE, AiFinalVerdict.disagreement(v(Level.SOSPETTO, "URG-05"), op(LlmVerdict.SOSPETTO, 0.4)))
        assertEquals(AiFinalVerdict.Disagreement.NONE, AiFinalVerdict.disagreement(v(Level.SOSPETTO), null))
        assertEquals(AiFinalVerdict.Disagreement.NONE, AiFinalVerdict.disagreement(v(Level.NESSUN_SEGNALE, "USR-01"), op(LlmVerdict.TRUFFA, 1.0)))
    }
}
