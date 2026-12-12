package app.eye.android.core.notif

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.eye.android.EyeApp
import app.eye.android.data.AiOpinionJson
import app.eye.android.data.SavedAiOpinion
import app.eye.android.data.VerdictJson
import app.eye.engine.Level
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Cosa fare dopo un tentativo di completamento in background di un avviso partito senza parere AI. */
sealed interface CompletionStep {
    /** Niente da fare (avviso aperto, scartato, gia' con parere, AI non attiva o errore non recuperabile). */
    data object Done : CompletionStep
    /** Riprova piu' tardi (rete, tempo, limite chiamate, errore del servizio). */
    data object Retry : CompletionStep
    /** L'AI conferma o alza: si allega solo il parere. */
    data class Attach(val opinion: SavedAiOpinion, val level: Level?) : CompletionStep
    /** L'AI esclude la truffa e [LegitGate.mayDismiss] lo ha consentito: parere allegato e notifica aggiornata in silenzio. */
    data class SilentLegit(val opinion: SavedAiOpinion, val level: Level?) : CompletionStep
}

/** Logica pura (senza Android) del completamento in background. */
object AlertCompletion {
    const val MAX_ATTEMPTS = 10 // con attesa esponenziale da 1 minuto: circa 17 ore

    /** Motivi per cui l'avviso e' partito senza parere e vale la pena riprovare (GRAVE: l'AI e' interpellata comunque). */
    private val RETRYABLE = setOf(AlertReason.NETWORK, AlertReason.TIMEOUT, AlertReason.AI_LIMIT, AlertReason.AI_ERROR, AlertReason.GRAVE)

    /** Serve accodare il lavoro: avviso senza parere, partito per un motivo recuperabile, con la verifica AI attiva. */
    fun needed(decision: VerifyDecision.Alert, verifyActive: Boolean): Boolean =
        verifyActive && decision.opinion == null && decision.reason in RETRYABLE

    /** Il lavoro agisce solo su un avviso ancora presente e ancora senza parere. */
    fun shouldRun(stored: AlertStore.Stored?): Boolean = stored != null && stored.aiOpinionJson == null && stored.verdictJson != null

    fun decide(ev: AlertVerifier.Evaluated, attempt: Int): CompletionStep {
        val op = ev.opinion
        return when (val d = ev.decision) {
            // Dismiss arriva solo da VerifyPolicy dopo LegitGate.mayDismiss (mai con segnali gravi)
            VerifyDecision.Dismiss -> if (op != null) CompletionStep.SilentLegit(op, ev.level) else CompletionStep.Done
            is VerifyDecision.Alert -> when {
                op != null -> CompletionStep.Attach(op, ev.level)
                d.reason in RETRYABLE && attempt + 1 < MAX_ATTEMPTS -> CompletionStep.Retry
                else -> CompletionStep.Done
            }
        }
    }
}

/**
 * Completa in background un avviso partito senza parere AI: con la rete ottiene il parere (testo oscurato, tetto condiviso
 * [AiCallLimiter]) e lo salva con l'avviso, cosi' all'apertura non serve attendere. Se l'AI esclude la truffa (e lo consente
 * LegitGate) aggiorna in silenzio la notifica. Non ritarda mai l'avviso: lavora solo dopo che e' stato pubblicato.
 */
class AlertCompletionWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? EyeApp ?: return@withContext Result.success()
        val id = inputData.getInt(KEY_ID, Int.MIN_VALUE)
        if (id == Int.MIN_VALUE) return@withContext Result.success()
        val store = app.container.alerts
        val stored = store.peek(id)
        if (!AlertCompletion.shouldRun(stored) || !AlertVerifier.verifyActive(app)) return@withContext Result.success()
        val verdict = stored!!.verdictJson?.let { VerdictJson.decode(it) } ?: return@withContext Result.success()
        val ev = AlertVerifier.evaluate(app, stored.text, verdict, saveDismissed = false)
        when (val step = AlertCompletion.decide(ev, runAttemptCount)) {
            CompletionStep.Done -> Result.success()
            CompletionStep.Retry -> Result.retry()
            is CompletionStep.Attach -> {
                store.attachOpinion(id, AiOpinionJson.encode(step.opinion), level = step.level?.name)
                Result.success()
            }
            is CompletionStep.SilentLegit -> {
                // aggiorna la notifica solo se l'avviso c'e' ancora (non aperto ne' scartato nel frattempo)
                if (store.attachOpinion(id, AiOpinionJson.encode(step.opinion), level = step.level?.name)) AlertVerifier.publishVerifiedLegit(app, id)
                Result.success()
            }
        }
    }

    companion object {
        const val KEY_ID = "id"
        private fun name(id: Int) = "alert-complete-$id"

        /** Un lavoro unico per avviso, con rete disponibile e attesa esponenziale. */
        fun enqueue(ctx: Context, id: Int) {
            val req = OneTimeWorkRequestBuilder<AlertCompletionWorker>()
                .setInputData(workDataOf(KEY_ID to id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            runCatching { WorkManager.getInstance(ctx).enqueueUniqueWork(name(id), ExistingWorkPolicy.REPLACE, req) }
        }
    }
}
