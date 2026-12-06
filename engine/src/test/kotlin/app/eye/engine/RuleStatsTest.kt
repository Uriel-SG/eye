package app.eye.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test

/**
 * Strumento di misura (solo report): per ogni riga di ogni corpus scrive «dataset, id, label, livello, avviso, regole scattate».
 * EYE_RULESTATS_OUT = percorso del tsv. Righe con origin (corpus notifiche) passano da AlertPolicy come in produzione.
 */
class RuleStatsTest {
    @Test fun dump() {
        val out = System.getenv("EYE_RULESTATS_OUT")
        assumeTrue(out != null, "EYE_RULESTATS_OUT non impostato")
        val engine = RuleEngine.default()
        val files = listOf("corpus/scam", "corpus/legit", "corpus/blind", "corpus/blind2", "corpus/blind3", "corpus/regression", "corpus/meta",
            "corpus/notif_legit", "corpus/notif_legit_holdout", "corpus/notif_scam",
            "ml/data/curated", "ml/data/hard_all", "ml/data/v4_train", "ml/data/v4_val", "ml/data/v4_test", "ml/data/real_scams", "ml/data/real_holdout", "ml/data/synth")
        val seen = HashSet<String>()
        val sb = StringBuilder()
        for (n in files) {
            val f = File("../$n.jsonl"); if (!f.exists()) continue
            for (line in f.readLines().filter { it.isNotBlank() }) {
                val o = Json.parseToJsonElement(line).jsonObject
                val text = o["text"]!!.jsonPrimitive.content
                val label = o["label"]?.jsonPrimitive?.content ?: continue
                if (!seen.add(text)) continue
                val origin = o["origin"]?.jsonPrimitive?.content
                val sender = o["sender"]?.jsonPrimitive?.content
                val src = o["source"]?.jsonPrimitive?.content?.let { runCatching { Source.valueOf(it) }.getOrNull() } ?: Source.PASTE
                val res = (o["resolved"] as? kotlinx.serialization.json.JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
                val v = engine.analyze(Input(text, if (origin != null) Source.SHARE else src, declaredSender = sender, origin = origin, resolvedLinks = res))
                sb.append("${n.substringAfterLast('/')}\t${o["id"]?.jsonPrimitive?.content}\t$label\t${v.level}\t${if (origin != null && AlertPolicy.shouldAlert(v)) 1 else 0}\t${v.reasons.joinToString(",") { it.ruleId }}\t${text.replace('\n', ' ').replace('\t', ' ').take(200)}\n")
            }
        }
        File(out!!).writeText(sb.toString())
    }
}
