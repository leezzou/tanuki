package com.tanuki

import com.tanuki.runtime.DshRemoteServer
import org.junit.Assert.*
import org.junit.Test

class DshRemoteServerTest {
    private val server = DshRemoteServer.CHINA

    @Test fun acceptsOnlyRelativeAuthEntrypointsAndIgnoresUnknownFields() {
        val document = """{"items":[
            {"displayName":"One","startUrl":"/api/v1/auth/oauth/one/start","unknown":42},
            {"displayName":"Two","startUrl":"/api/v1/auth/oauth/start"},
            {"displayName":"Bad","startUrl":"//bad.example/api/v1/auth/oauth/start"},
            {"displayName":"Bad","startUrl":"/api/v1/auth/oauth/../start"},
            {"displayName":"Bad","startUrl":"/api/v1/auth/oauth/%2F/start"},
            {"displayName":"Bad","startUrl":"/api/v1/auth/oauth/a/start?return_to=//bad.example"},
            {"displayName":"Bad","startUrl":"/api/v1/auth/oauth/start#malformed"},
            {"displayName":"Bad","startUrl":"https://bad.example"}
        ]}"""
        val providers = server.parseProviders(document)
        assertEquals(listOf("One", "Two"), providers.map { it.name })
        assertEquals("https://dsh.r2049.cn/api/v1/auth/oauth/one/start?return_to=%2Fapp", providers.first().url)
    }

    @Test fun rejectsCleartextLookalikesAndDeviceTickets() {
        assertTrue(server.allowMainFrame(server.web))
        assertTrue(server.allowMainFrame("https://github.com/login/oauth/authorize"))
        for (bad in listOf(
            "http://dsh.r2049.cn/app", "https://dsh.r2049.cn.evil.test", "https://bad.test@" + server.host,
            "https://dsh.r2049.cn:8080/app", "https://dsh.r2049.cn/pair#v1.synthetic",
            "https://dsh.r2049.cn/pair/#v1.synthetic", "https://dsh.r2049.cn/s/%2e%2e/pair#v1.synthetic",
            "javascript:alert(1)", "file:///etc/hosts", "intent://host", "http://127.0.0.1",
            "https://ds-harness-remote.com/app"
        )) assertFalse(bad, server.allowMainFrame(bad))
    }
}
