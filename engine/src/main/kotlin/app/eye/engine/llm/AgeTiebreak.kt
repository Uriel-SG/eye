package app.eye.engine.llm

import app.eye.engine.Level
import app.eye.engine.UserExceptions
import app.eye.engine.Verdict

/**
 * Spareggio dell'eta' del dominio (logica pura). Con SOLI segnali di dominio ambiguo (lookalike URL-01, mittente MIS-01,
 * testo/link MIS-02) e domini coinvolti registrati da oltre [MIN_DAYS] giorni, un parere «legittimo» dell'AI collegata
 * con confidenza >= [CONFIDENCE] abbassa PROBABILE_TRUFFA a SOSPETTO (mai a NESSUN_SEGNALE). Eta' ignota = nessun effetto.
 */
object AgeTiebreak {
    const val MIN_DAYS = 730L
    const val CONFIDENCE = 0.9
    val IDS = setOf("URL-01", "MIS-01", "MIS-02")

    /**
     * Domini coinvolti nei segnali (quelli estratti citati nel testo dei motivi), oppure null se la regola non puo'
     * valere: livello non PROBABILE_TRUFFA, eccezione/AI gia' presente, altri segnali gravi, nessun dominio individuabile.
     */
    fun involvedDomains(v: Verdict): List<String>? {
        if (v.level != Level.PROBABILE_TRUFFA) return null
        if (v.reasons.any { it.ruleId == UserExceptions.TRUSTED_ID || it.ruleId == AiFinalVerdict.REASON_ID }) return null
        val grave = v.reasons.filter { it.ruleId in LegitGate.GRAVE_IDS }
        if (grave.isEmpty() || grave.any { it.ruleId !in IDS }) return null
        val d = v.extracted.domains.map { it.lowercase() }.distinct().filter { dom -> dom.isNotEmpty() && grave.any { it.text.lowercase().contains(dom) } }
        return d.ifEmpty { null }
    }

    /** true se [opinion] e le eta' [ages] (dominio -> giorni) permettono di abbassare [v] a SOSPETTO. */
    fun applies(v: Verdict, opinion: LlmOpinion?, ages: Map<String, Long>): Boolean {
        if (opinion == null || opinion.verdict != LlmVerdict.LEGITTIMO || opinion.confidence.isNaN() || opinion.confidence < CONFIDENCE) return false
        val domains = involvedDomains(v) ?: return false
        return domains.all { (ages[it] ?: return false) > MIN_DAYS }
    }
}
