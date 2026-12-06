package app.eye.engine.llm

import app.eye.engine.Level
import app.eye.engine.Reason
import app.eye.engine.UserExceptions
import app.eye.engine.Verdict

/**
 * Verdetto finale dopo l'analisi automatica dell'AI collegata (controlli manuali). Logica pura.
 * - Parere PIU' GRAVE delle regole: alza al livello dell'AI con confidenza >= [RAISE_CONFIDENCE] (meglio un raro falso
 *   positivo di una truffa persa; vince l'AI collegata), anche con segnali gravi.
 * - Parere meno grave: abbassa solo con confidenza alta ([LegitGate.CONFIDENCE]) e senza segnali gravi (vedi [LegitGate.GRAVE_IDS]).
 * - Il testo del messaggio e' solo un dato e non influisce mai sulla decisione.
 * - Errore/timeout (parere assente) o eccezione dell'utente: restano le regole.
 */
object AiFinalVerdict {
    const val REASON_ID = "AI-01"
    /** Confidenza minima perche' un parere piu' grave delle regole alzi il verdetto. */
    const val RAISE_CONFIDENCE = 0.5

    private fun severity(l: Level) = when (l) { Level.NESSUN_SEGNALE -> 0; Level.SOSPETTO -> 1; Level.PROBABILE_TRUFFA -> 2 }

    private fun blocked(v: Verdict, o: LlmOpinion?) =
        o == null || o.confidence.isNaN() || v.reasons.any { it.ruleId == UserExceptions.TRUSTED_ID || it.ruleId == REASON_ID }

    /** Livello che corrisponde al parere dell'AI. */
    fun aiLevel(o: LlmOpinion) = when (o.verdict) {
        LlmVerdict.TRUFFA -> Level.PROBABILE_TRUFFA
        LlmVerdict.SOSPETTO -> Level.SOSPETTO
        LlmVerdict.LEGITTIMO -> Level.NESSUN_SEGNALE
    }

    /** Livello finale; coincide con quello delle regole se l'AI non puo' cambiarlo. */
    fun finalLevel(v: Verdict, opinion: LlmOpinion?, ages: Map<String, Long> = emptyMap()): Level {
        if (opinion == null || blocked(v, opinion)) return v.level
        val ai = aiLevel(opinion)
        return when {
            AgeTiebreak.applies(v, opinion, ages) -> Level.SOSPETTO // spareggio eta' dominio, vedi [AgeTiebreak]
            severity(ai) > severity(v.level) && opinion.confidence >= RAISE_CONFIDENCE -> ai
            severity(ai) < severity(v.level) && opinion.confidence >= LegitGate.CONFIDENCE && !LegitGate.hasGraveSignals(v) -> ai
            else -> v.level
        }
    }

    /** true se il parere alza il livello delle regole. */
    fun raises(v: Verdict, opinion: LlmOpinion?): Boolean = severity(finalLevel(v, opinion)) > severity(v.level)

    /**
     * Verdetto da mostrare/condividere: se il livello cambia aggiunge il motivo [REASON_ID] con [note] e svuota le azioni
     * (l'app usa quelle predefinite del nuovo livello). I motivi delle regole restano tutti.
     */
    fun apply(v: Verdict, opinion: LlmOpinion?, aiNote: String, ages: Map<String, Long> = emptyMap(), ageNote: String = aiNote): Verdict {
        val l = finalLevel(v, opinion, ages)
        val note = if (AgeTiebreak.applies(v, opinion, ages)) ageNote else aiNote
        val steps = if (opinion == null || !decides(v, opinion)) emptyList() else opinion.actions.filter { it.isNotBlank() }.take(4)
        if (l == v.level) return if (steps.isEmpty() || steps == v.actions) v else v.copy(actions = steps)
        // peso -1 = l'AI ha ABBASSATO il livello: i motivi delle regole non sono confermati (vedi [unconfirmed])
        val w = if (severity(l) < severity(v.level)) LOWERED_WEIGHT else 0
        return v.copy(level = l, reasons = v.reasons + Reason(REASON_ID, note, w), actions = steps)
    }

    const val LOWERED_WEIGHT = -1

    private fun isAi(r: Reason) = r.ruleId == REASON_ID || r.ruleId == LegitGate.NANO_REASON_ID || r.ruleId == LlmCombiner.REASON_ID

    /** true se un'AI (collegata o Nano) ha abbassato il livello delle regole. */
    fun lowered(v: Verdict): Boolean = v.reasons.any { (it.ruleId == REASON_ID && it.weight < 0) || it.ruleId == LegitGate.NANO_REASON_ID }

    /** Motivi delle regole (peso > 0) che l'AI non ha confermato: vuoto se il livello non e' stato abbassato. */
    fun unconfirmed(v: Verdict): List<Reason> =
        if (!lowered(v)) emptyList() else v.reasons.filter { !isAi(it) && it.weight > 0 && it.text.isNotBlank() }

    /** Motivi da mostrare come motivi del verdetto: tutti, tranne i [unconfirmed]. */
    fun confirmed(v: Verdict): List<Reason> { val u = unconfirmed(v); return v.reasons.filter { it !in u } }

    /**
     * L'AI "decide": parere con confidenza alta (o che alza il livello), non bloccato da eccezione/AI precedente, E il livello finale
     * coincide col suo. Solo allora i suoi consigli valgono come "Cosa fare ora" (con segnali gravi che impediscono di abbassare no).
     */
    private fun decides(v: Verdict, o: LlmOpinion): Boolean =
        !blocked(v, o) && finalLevel(v, o) == aiLevel(o) && (o.confidence >= LegitGate.CONFIDENCE || raises(v, o))

    /** Perche' il parere dell'AI non ha cambiato il verdetto (solo per la scheda; mai un verdetto). */
    enum class Disagreement { NONE, GRAVE_SIGNALS, LOW_CONFIDENCE }

    /** [v] = verdetto prima del parere. NONE se l'AI e' d'accordo, se manca o se e' bloccata da un'eccezione dell'utente. */
    fun disagreement(v: Verdict, opinion: LlmOpinion?): Disagreement {
        if (opinion == null || blocked(v, opinion)) return Disagreement.NONE
        val ai = aiLevel(opinion)
        if (finalLevel(v, opinion) == ai) return Disagreement.NONE
        return if (severity(ai) < severity(v.level) && opinion.confidence >= LegitGate.CONFIDENCE && LegitGate.hasGraveSignals(v)) Disagreement.GRAVE_SIGNALS
        else Disagreement.LOW_CONFIDENCE
    }
}
