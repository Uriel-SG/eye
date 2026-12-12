package app.eye.android

import app.eye.android.core.notif.BackgroundAiCheck
import app.eye.android.data.ExceptionStore
import app.eye.android.data.TextCrypto
import app.eye.engine.ActionVector
import app.eye.engine.ExceptionKind
import app.eye.engine.Extracted
import app.eye.engine.Level
import app.eye.engine.Reason
import app.eye.engine.UserException
import app.eye.engine.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExceptionFlowTest {
    private object PlainCrypto : TextCrypto {
        override fun encrypt(plain: String) = "x$plain"
        override fun decrypt(stored: String) = stored.removePrefix("x")
    }

    private fun store(box: Array<String?>) = ExceptionStore({ box[0] }, { box[0] = it }, PlainCrypto)

    @Test fun contactsSurviveSaveAndReload() {
        val box = arrayOfNulls<String>(1)
        val e = UserException("1", ExceptionKind.TRUSTED, "com.banca", "Banca", setOf("a b c"), setOf("banca.it"), "p", 5L, setOf("URL-01"), setOf("800123456"))
        assertTrue(store(box).add(e))
        val back = store(box).snapshot().single()
        assertEquals(setOf("800123456"), back.contacts)
        assertEquals(e, back)
    }

    @Test fun removeAndClearWork() {
        val box = arrayOfNulls<String>(1)
        val s = store(box)
        fun ex(id: String) = UserException(id, ExceptionKind.SUSPICIOUS, null, null, setOf("a b c"), emptySet(), "", 0L)
        s.add(ex("1")); s.add(ex("2"))
        s.remove("1")
        assertEquals(listOf("2"), store(box).snapshot().map { it.id })
        s.clear()
        assertTrue(store(box).snapshot().isEmpty())
    }

    @Test fun trustedMessageNeverGetsABackgroundAiAlert() {
        fun v(vararg ids: String) = Verdict(
            Level.NESSUN_SEGNALE, 0, ids.map { Reason(it, "x", 0) }, emptyList(), Extracted(), null, 1,
            setOf(ActionVector.PHONE),
        )
        assertTrue(BackgroundAiCheck.eligible(v("URG-05")))
        assertFalse(BackgroundAiCheck.eligible(v("USR-01", "URG-05")))
    }
}
