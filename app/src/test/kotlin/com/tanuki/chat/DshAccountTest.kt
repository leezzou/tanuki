package com.tanuki.chat

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DshAccountTest {
    private class Host {
        val origin = "http://127.0.0.1:45921"
        var target: Pair<String, Long>? = origin to 1L
        var phase = ""
        var stored = false
        var id = "fixture-1"
        var url = "https://platform.deepseek.com/dsh/authorize?authorize_id=synthetic"
        var opens = 0
        var starts = 0
        var initializations = 0
        var rejectInit = false
        var cancels = 0
        var calls = 0
        var afterStart: () -> Unit = {}
        var noBrowser = false
        fun account() = LocalDshSignIn({ method, args ->
            calls++
            when (method) {
                "account/getState" -> if (phase == "initializing") phase = "waiting-browser"
                "account/startSignIn" -> {
                    starts++
                    assertEquals(origin, args.getString("callbackOrigin"))
                    assertEquals("web", args.getString("loginSource"))
                    val client = args.getJSONObject("client")
                    assertTrue(client.getString("version").isNotBlank())
                    assertTrue(client.getString("locale").isNotBlank())
                    assertTrue(client.getInt("timezoneOffsetSeconds") in -43200..50400)
                    phase = "initializing"
                    afterStart()
                }
                "account/cancelSignIn" -> {
                    assertEquals(id, args.getString("attemptId"))
                    cancels++
                    phase = "cancelled"
                }
                "models/initializeDefaultModel" -> {
                    initializations++
                    if (rejectInit) error("synthetic-private-do-not-echo")
                }
                else -> error("不允许访问其余接口")
            }
            val view = JSONObject().put("status", if (stored) "credential-stored" else "signed-out")
            if (phase.isNotEmpty()) view.put("attempt", JSONObject().put("id", id).put("phase", phase)
                .put("authorizeUrl", url))
            view
        }, { target }) {
            if (noBrowser) error("模拟系统浏览器缺失")
            assertTrue(it == url)
            opens++
        }
    }

    @Test fun startsOnceAndOnlyReturnsStatus() = runBlocking {
        val host = Host()
        val login = host.account()
        assertEquals(mapOf("status" to "ready"), login.state())
        host.url += "&redirect_uri=http%3A%2F%2F127.0.0.1%3A45921%2Foauth%2Fcallback"
        assertEquals(mapOf("status" to "pending", "canCancel" to true), login.start())
        assertEquals(mapOf("status" to "pending", "canCancel" to true), login.state())
        assertEquals(mapOf("status" to "pending", "canCancel" to true), login.start())
        assertEquals(1, host.opens)
        assertEquals(1, host.starts)
        host.stored = true
        assertEquals(mapOf("status" to "signedIn"), login.cancel())
        assertEquals(mapOf("status" to "signedIn"), login.start())
        assertEquals(0, host.cancels)
        assertEquals(1, host.starts)
    }

    @Test fun onlyOwnerCanCancelAndReplacementIsUntouched() = runBlocking {
        val host = Host()
        val owner = host.account()
        val guest = host.account()
        assertEquals("pending", owner.start()["status"])
        val waiting = mapOf("status" to "pending", "canCancel" to false)
        assertEquals(waiting, guest.state())
        assertEquals(waiting, guest.start())
        assertEquals(waiting, guest.cancel())
        assertEquals(0, host.cancels)
        assertEquals(1, host.opens)
        assertEquals("ready", owner.cancel()["status"])
        owner.cancel()
        assertEquals(1, host.cancels)
        host.phase = ""
        owner.start()
        host.id = "replacement"
        assertEquals(waiting, owner.cancel())
        assertEquals(1, host.cancels)
    }

    @Test fun committingAndChangedHostsCannotCancelEvenWithMatchingId() = runBlocking {
        val host = Host()
        val login = host.account()
        assertEquals(true, login.start()["canCancel"])
        host.phase = "committing"
        assertEquals(false, login.state()["canCancel"])
        assertEquals(false, login.cancel()["canCancel"])
        host.phase = "waiting-browser"
        host.target = host.origin to 2L
        assertEquals(false, login.cancel()["canCancel"])
        assertEquals(0, host.cancels)
        assertEquals(1, host.opens)
    }

    @Test fun remoteAndMalformedOriginsAreNeverContacted() = runBlocking {
        val host = Host()
        for (origin in listOf(null, "http://localhost:123", "http://127.0.0.1:0", "http://127.0.0.1:65536",
            "http://127.0.0.1:123/path", "http://127.0.0.1:123@host", "https://127.0.0.1:123")) {
            host.target = origin?.let { it to 1L }
            assertEquals(mapOf("status" to "failed"), host.account().start())
        }
        assertEquals(0, host.calls)
    }

    @Test fun aHostChangeDuringStartNeverOpensOrCancels() = runBlocking {
        val host = Host()
        host.afterStart = { host.target = host.origin to 2L }
        val login = host.account()
        assertEquals("failed", login.start()["status"])
        login.cancel()
        assertEquals(0, host.opens)
        assertEquals(0, host.cancels)
    }

    @Test fun rejectsUnsafeDestinationsAndDropsPrivateErrorDetails() = runBlocking {
        val good = Host().url
        for (url in listOf(good.replace("https:", "http:"), good.replace(".com/", ".com.example/"),
            good.replace(".com/", ".com:444/"), good.replace("platform", "user@platform"),
            good.replace("authorize?", "authorize/other?"), "$good#bad", "$good&token=fixture",
            "$good&authorize_id=second", "$good&redirect_uri=http://127.0.0.1:45922/oauth/callback",
            "$good&redirect_uri=http://127.0.0.1:45921/oauth/other", good)) {
            val host = Host().apply { this.url = url; noBrowser = url == good }
            assertEquals(mapOf("status" to "failed"), host.account().start())
            assertEquals(0, host.opens)
            assertEquals(1, host.cancels)
        }
    }

    @Test fun storedLoginInitializesModelsOnlyOncePerConnectionAndRetriesAfterFailure() = runBlocking {
        val host = Host().apply { stored=true; rejectInit=true }
        val account=host.account()
        val first=account.state()
        assertEquals("signedIn",first["status"])
        assertNotNull(first["modelIssue"])
        assertFalse(first.toString().contains("synthetic-private"))
        host.rejectInit=false
        assertEquals(mapOf("status" to "signedIn"),account.state())
        account.state()
        assertEquals(2,host.initializations)
        host.target=host.origin to 2L
        account.state()
        assertEquals(3,host.initializations)
    }
}
