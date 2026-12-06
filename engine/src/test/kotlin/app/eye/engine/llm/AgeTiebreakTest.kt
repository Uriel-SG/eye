package app.eye.engine.llm

import app.eye.engine.Extracted
import app.eye.engine.Level
import app.eye.engine.Reason
import app.eye.engine.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AgeTiebreakTest {
    private fun v(vararg ids: String, level: Level = Level.PROBABILE_TRUFFA) = Verdict(
        level, 60, ids.map { Reason(it, "Il dominio google.dev ($it)", 30) }, listOf("azione"),
        Extracted(domains = listOf("google.dev")), null, 1,
    )
    private fun op(c: Double, verdict: LlmVerdict = LlmVerdict.LEGITTIMO) = LlmOpinion(verdict, c, "spiegazione", emptyList())
    private val old = mapOf("google.dev" to 3000L)

    @Test fun oldDomainAndConfidentLegitLowersToSuspect() {
        for (ids in listOf(arrayOf("URL-01"), arrayOf("MIS-01", "MIS-02"), arrayOf("URL-01", "MIS-01", "MIS-02"))) {
            val r = AiFinalVerdict.apply(v(*ids), op(0.9), "nota AI", old, "nota eta'")
            assertEquals(Level.SOSPETTO, r.level)
            assertEquals("nota eta'", r.reasons.last().text)
            assertTrue(AiFinalVerdict.lowered(r))
        }
    }

    @Test fun neverGoesToNoSignal() {
        assertEquals(Level.SOSPETTO, AiFinalVerdict.finalLevel(v("URL-01"), op(1.0), old))
    }

    @Test fun youngUnknownOrMissingAgeChangesNothing() {
        val rules = v("URL-01")
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.95), "n", mapOf("google.dev" to 100L)))
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.95), "n", mapOf("google.dev" to 730L)))
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.95), "n", emptyMap()))
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.95), "n", mapOf("altro.com" to 3000L)))
    }

    @Test fun otherGraveSignalOrLowConfidenceChangesNothing() {
        for (id in listOf("URL-05", "BLK-01", "NUM-01")) {
            val rules = v("URL-01", id)
            assertSame(rules, AiFinalVerdict.apply(rules, op(0.95), "n", old))
        }
        val rules = v("URL-01")
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.85), "n", old))
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.95, LlmVerdict.SOSPETTO), "n", old))
    }

    @Test fun allInvolvedDomainsMustBeOld() {
        val rules = v("URL-01").let { it.copy(reasons = it.reasons + Reason("MIS-02", "Il link va su nuovo.xyz", 20), extracted = Extracted(domains = listOf("google.dev", "nuovo.xyz"))) }
        assertSame(rules, AiFinalVerdict.apply(rules, op(0.95), "n", old))
        assertEquals(Level.SOSPETTO, AiFinalVerdict.finalLevel(rules, op(0.95), old + ("nuovo.xyz" to 900L)))
    }
}
