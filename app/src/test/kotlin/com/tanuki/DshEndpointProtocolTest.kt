package com.tanuki

import com.tanuki.web.DshApiProtocol
import com.tanuki.web.DshEndpoint
import org.junit.Assert.*
import org.junit.Test

class DshEndpointProtocolTest {
    @Test fun connectUrlReusesLaunchTokenAndAddsApiInteractionMode() {
        val origin = "http://127.0.0.1:43210"
        val endpoint = DshEndpoint(origin, "$origin/?token=secret-token")
        val connect = DshApiProtocol.connectUrl(endpoint, interactions = "answer")
        assertNotNull(connect)
        assertTrue(connect!!.startsWith("$origin/connect?"))
        assertTrue(connect.contains("token=secret-token"))
        assertTrue(connect.endsWith("&interactions=answer"))
        val replaced = DshApiProtocol.connectUrl(DshEndpoint(origin, "$origin/?token=secret-token&interactions=none"), interactions = "answer")
        assertNotNull(replaced)
        assertEquals(1, Regex("interactions=").findAll(replaced!!).count())
        assertTrue(replaced.endsWith("interactions=answer"))
        // 只读调用仍可显式回到 none，避免把交互能力写死在协议层。
        val readOnly = DshApiProtocol.connectUrl(DshEndpoint(origin, "$origin/?token=secret-token"), interactions = "none")
        assertNotNull(readOnly)
        assertTrue(readOnly!!.endsWith("interactions=none"))
        assertNull(DshApiProtocol.connectUrl(endpoint, interactions = "bad"))
    }

    @Test fun connectUrlRejectsForeignOriginMissingTokenAndNonHttp() {
        assertNull(DshApiProtocol.connectUrl(DshEndpoint("http://127.0.0.1:1", "http://127.0.0.1:2/?token=x")))
        assertNull(DshApiProtocol.connectUrl(DshEndpoint("https://127.0.0.1:1", "https://127.0.0.1:1/?token=x")))
        assertNull(DshApiProtocol.connectUrl(DshEndpoint("http://127.0.0.1:1", "http://127.0.0.1:1/")))
        assertNull(DshApiProtocol.connectUrl(DshEndpoint("http://127.0.0.1:1", "http://localhost:1/?token=x")))
    }

    @Test fun apiRoutesAreBuiltFromTheCurrentLoopbackOriginOnly() {
        val origin = "http://127.0.0.1:43210"
        assertEquals("$origin/api/session/list", DshApiProtocol.apiUrl(origin, "session/list"))
        assertEquals("$origin/api/session/projections", DshApiProtocol.apiUrl(origin, "session/projections"))
        assertEquals("$origin/api/session/page", DshApiProtocol.apiUrl(origin, "session/page"))
        assertNull(DshApiProtocol.apiUrl("http://localhost:43210", "session/list"))
        assertNull(DshApiProtocol.apiUrl("https://127.0.0.1:43210", "session/list"))
        assertNull(DshApiProtocol.apiUrl(origin, "../session/list"))
        assertNull(DshApiProtocol.apiUrl(origin, "session/../list"))
    }
}
