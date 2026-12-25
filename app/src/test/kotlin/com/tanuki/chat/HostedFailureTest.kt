package com.tanuki.chat

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Test

class HostedFailureTest {
    @Test fun dshFailureOnlyMatchesTheActiveConnectionAndSessionOnce() {
        var now = 1L
        val scope = "8adf0000-0000-0000-a111-111111111111"
        val state = DshAccountIssues(scope) { now }
        val other = DshAccountIssues("6ace0000-0000-0000-a111-111111111111") { now }
        val tag = "3db60737e98eac470b35c353af2d925f51e6a42e106d07d3b43ac8a32c9e00c0"
        state.record(tag, "403R", true)
        assertEquals(null, state.consume("other"))
        assertEquals("403R-D", state.consume("synthetic-session"))
        assertEquals(null, state.consume("synthetic-session"))
        other.record(tag, "403R", true)
        assertEquals(null, other.consume("synthetic-session"))
        state.record(tag, "403R", false)
        assertEquals("403R-P", state.consume("synthetic-session"))
        state.record(tag, "403", true)
        assertEquals("403", state.consume("synthetic-session"))
        state.record(tag, "429", true)
        state.clear(tag)
        assertEquals(null, state.consume("synthetic-session"))
        state.record(tag, "429", false)
        now += 20000
        assertEquals(null, state.consume("synthetic-session"))
        state.record(tag, "403R", false)
        repeat(64) { state.record(it.toString().padStart(64, '0'), "403", false) }
        assertEquals(null, state.consume("synthetic-session"))
    }

    @Test fun onlyLocalDeepSeekValidationHasTheLocalMarker() {
        val bad = """{"model":"deepseek-flash","messages":[{"role":"user","content":[{"type":"host_path"}]}]}"""
        val local = runCatching {
            deepSeekRequest("deepseek-flash",bad.toByteArray(),allowThinking=false)
        }.exceptionOrNull() as Exception
        assertEquals("422L",hostedStatus(local,verified=true,negotiated=true))
        assertEquals("403",hostedStatus(local,verified=false,negotiated=true))
        assertEquals("422",hostedStatus(local,verified=true,negotiated=false))
        assertEquals("422",hostedStatus(PlanApiFailure(422),verified=true,negotiated=true))
    }

    @Test fun keepKnownErrorsDistinctFromPermissionFailures() {
        for (code in listOf(400,401,402,403,404,408,409,413,422,429,500,502,503,504)) {
            assertEquals(code, hostedFailure(PlanApiFailure(code), true))
        }
        assertEquals(502, hostedFailure(PlanApiFailure(302), true))
        assertEquals(502, hostedFailure(PlanApiFailure(200), true))
    }

    @Test fun localFailuresNeverImplyProviderRejection() {
        assertEquals(504, hostedFailure(SocketTimeoutException(), true))
        assertEquals(502, hostedFailure(IOException(), true))
        assertEquals(409, hostedFailure(CancellationException(), true))
        assertEquals(409, hostedFailure(IllegalStateException(), true))
        assertEquals(422, hostedFailure(IllegalArgumentException(), true))
        assertEquals(422, hostedFailure(org.json.JSONException("无效请求"), true))
        assertEquals(500, hostedFailure(Exception(), true))
    }

    @Test fun onlyVerifiedProviderRefusalCanMarkTheHostedStatus() {
        val rejection = PlanApiFailure(403)
        for (negotiated in listOf(true,false)) {
            assertEquals("403",hostedStatus(rejection,verified=false,negotiated))
            assertEquals("403",hostedStatus(Exception(),verified=false,negotiated))
            assertEquals("401",hostedStatus(PlanApiFailure(401),verified=true,negotiated))
            assertEquals("502",hostedStatus(IOException(),verified=true,negotiated))
        }
        assertEquals("403",hostedStatus(rejection,verified=true,negotiated=false))
        assertEquals("403R",hostedStatus(rejection,verified=true,negotiated=true))
    }

    @Test fun rejectUntrustedHandshakeWithoutExposingInternals() {
        for (error in listOf(PlanApiFailure(401),IllegalStateException(),IOException(),Exception()))
            assertEquals(403, hostedFailure(error,false))
    }
}
