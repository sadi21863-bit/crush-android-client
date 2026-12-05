package com.crush.mobile.execution

import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.util.AppLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/** Final bounded closure: invalidation safety, POST replay and logcat redaction. */
@RunWith(RobolectricTestRunner::class)
class FinalClosureRegressionTest {

    @Test
    fun `evidence is cleared only when invalidation was durably committed`() {
        assertTrue(EvidenceInvalidation.shouldClearEvidence(true))
        assertFalse(EvidenceInvalidation.shouldClearEvidence(false))
        assertEquals(
            "recovery:replay_unavailable",
            EvidenceInvalidation.reason(
                ConfirmedApply.Unavailable(IllegalStateException("db down")),
            ),
        )
        assertEquals(
            "recovery:replay_stale",
            EvidenceInvalidation.reason(ConfirmedApply.Stale),
        )
    }

    @Test(timeout = 120_000)
    fun `the POST client does not transparently replay a connection failure`() {
        val api = CrushApi(port = 1, baseUrlOverride = "http://127.0.0.1:1")
        val client = api.postClientForTest()
        val field = okhttp3.OkHttpClient::class.java
            .getDeclaredField("retryOnConnectionFailure")
        field.isAccessible = true
        assertFalse("OkHttp must not replay a POST whose response was lost", field.get(client) as Boolean)
    }

    @Test(timeout = 120_000)
    fun `a synthetic key in a throwable is masked on logcat`() {
        ShadowLog.clear()
        val secret = "oc_sk_syntheticLogSecret1234567890"
        AppLog.e("test", "provider rejected: $secret", IllegalStateException("cause: $secret"))
        val concatenated = ShadowLog.getLogs().joinToString("\n") { it.msg.orEmpty() }
        assertFalse("raw secret must not reach logcat", concatenated.contains(secret))
        assertTrue("a masked error line must still be logged", concatenated.contains("provider rejected"))
    }
}
