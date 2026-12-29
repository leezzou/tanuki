package com.tanuki.chat

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelCatalogTest {
    private fun profile(provider: String = "google") = JSONObject()
        .put("provider", provider).put("baseUrl", "https://catalog.invalid/proxy")
        .put("apiKey", "fixture-only")

    // 全部测试由内存连接响应，连 DNS 也不需要。
    private class Page(
        url: URL, val body: String = "", val status: Int = 200, val wait: CompletableDeferred<Unit>? = null
    ) : HttpURLConnection(url) {
        val closes = AtomicInteger()
        private val release = CountDownLatch(1)
        override fun connect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream(): InputStream {
            if (wait == null) return body.byteInputStream()
            return object : InputStream() {
                override fun read(): Int {
                    wait.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    throw IOException()
                }
            }
        }
        override fun disconnect() {
            closes.incrementAndGet()
            release.countDown()
        }
    }

    private fun google(id: String, cursor: String? = null) = JSONObject()
        .put("models", org.json.JSONArray().put(JSONObject().put("name", "models/$id")))
        .put("nextPageToken", cursor).toString()

    @Test fun previewSeparatesVerifiedFactsFromWireAndFiltersSecretEcho() = runBlocking {
        val result = CompletableDeferred<ModelCatalog.Result>()
        val catalog = ModelCatalog { url ->
            Page(url, """{"models":[{"name":"models/model-x","inputTokenLimit":8096,"outputTokenLimit":321},
                {"name":"models/fixture-only","outputTokenLimit":8}]}""")
        }
        val wire = catalog.preview("lookup", { _, info -> result.complete(info) }) { profile() }
        assertEquals(listOf("model-x"), wire)
        val specs = result.await().specs
        assertEquals(8096, specs["model-x"]?.inputLimit)
        assertEquals(321, specs["model-x"]?.outputLimit)
        assertNull(specs["fixture-only"])
    }

    @Test fun hostedFactsOnlyIncludeModelsAllowedByTheAccount() {
        val specs = ModelSpecCatalog(DEEPSEEK_PROVIDER)
        val data = JSONObject("""{"data":[{"id":"chat","max_output_tokens":54,"input_modalities":["text"]},
            {"id":"image-only","input_modalities":["image"]},
            {"id":"not-chat","api_capabilities":{"embeddings":{}}}]}""")
        assertEquals(listOf("chat"), deepSeekModels(data, specs).keys.toList())
        assertEquals(54, specs["chat"]?.outputLimit)
        assertNull(specs["image-only"])
        assertNull(specs["not-chat"])
    }

    @Test fun googleEncodesOpaqueTokenWithoutFollowingUrlsOrChangingOrigin() = runBlocking {
        val pages = mutableListOf<Page>()
        val result = ModelCatalog { url ->
            val text = if (pages.isEmpty()) google("first", "https://other.invalid/a?x=+/&#")
                else """{"models":[{"name":"models/first"},{"name":"models/x/second"}]}"""
            Page(url, text).also { pages.add(it) }
        }.read(profile())
        assertEquals(listOf("first", "x/second"), result.wire())
        assertEquals(2, pages.size)
        assertEquals("pageToken=https%3A%2F%2Fother.invalid%2Fa%3Fx%3D%2B%2F%26%23", pages.last().url.query)
        pages.forEach {
            assertEquals("catalog.invalid", it.url.host)
            assertEquals("/proxy/v1beta/models", it.url.path)
            assertNull(it.url.ref)
            assertFalse(it.instanceFollowRedirects)
            assertEquals("fixture-only", it.getRequestProperty("x-goog-api-key"))
            assertNull(it.getRequestProperty("Authorization"))
            assertEquals(1, it.closes.get())
        }
    }

    @Test fun claudeAndOpenAiUseDifferentParametersAndNeverProjectCredentials() = runBlocking {
        for ((provider, param) in mapOf("anthropic" to "after_id", "openai" to "after")) {
            val pages = mutableListOf<Page>()
            val result = ModelCatalog { url ->
                val text = if (pages.isEmpty())
                    """{"data":[{"id":"ok+a"},{"id":"fixture-only"}],"has_more":true,"last_id":"ok+a"}"""
                else """{"data":[{"id":"second"},{"id":"x-fixture-only"}],"has_more":false,"last_id":"second"}"""
                Page(url, text).also { pages.add(it) }
            }.read(profile(provider))
            assertEquals(listOf("ok+a", "second"), result.wire())
            assertEquals("$param=ok%2Ba", pages.last().url.query)
            assertEquals(pages.first().url.path, pages.last().url.path)
            if (provider == "anthropic") {
                assertEquals("fixture-only", pages.last().getRequestProperty("x-api-key"))
                assertNull(pages.last().getRequestProperty("Authorization"))
            } else {
                assertEquals("Bearer fixture-only", pages.last().getRequestProperty("Authorization"))
            }
        }
    }

    @Test fun unauthenticatedMessagesGatewaysStillGetProtocolVersion() = runBlocking {
        lateinit var page: Page
        val result = ModelCatalog { url ->
            Page(url, """{"data":[{"id":"demo"}]}""").also { page = it }
        }.read(profile("anthropic").apply { remove("apiKey") }.put("noAuth", true))
        assertEquals(listOf("demo"), result.models)
        assertEquals("2023-06-01", page.getRequestProperty("anthropic-version"))
        assertNull(page.getRequestProperty("x-api-key"))
        assertNull(page.getRequestProperty("Authorization"))
    }

    @Test fun firstPageErrorsHaveSafeActionableMessagesWithoutRedirectOrRetry() = runBlocking {
        for (status in listOf(302, 401, 403, 404, 429, 502)) {
            val pages = mutableListOf<Page>()
            val catalog = ModelCatalog { url ->
                Page(url, "private-body fixture-only", status).also { pages.add(it) }
            }
            val result = runCatching { catalog.preview("one") { profile("openai") } }
            val message = result.exceptionOrNull()?.message.orEmpty()
            assertTrue(message, status.toString() in message)
            assertFalse("fixture-only" in message || "private-body" in message || "catalog.invalid" in message)
            if (status == 403) assertFalse("登录" in message || "网络" in message)
            assertFalse(pages.single().instanceFollowRedirects)
            assertEquals(1, pages.single().closes.get())
        }
    }

    @Test fun openRouterAdvancesByRawRowsEvenIfModelsAreDuplicated() = runBlocking {
        val urls = mutableListOf<URL>()
        val full = (1..100).joinToString(",") { """{"id":"same"}""" }
        val result = ModelCatalog { url ->
            urls.add(url)
            Page(url, if (urls.size == 1) """{"data":[$full]}""" else """{"data":[{"id":"last"}]}""")
        }.read(profile("openrouter"))
        assertEquals(listOf("same", "last"), result.wire())
        assertEquals(listOf("limit=100&offset=0", "limit=100&offset=100"), urls.map { it.query })
        assertTrue(urls.all { it.host == "catalog.invalid" && it.path == "/proxy/models" })
    }

    @Test fun unsupportedPagingOrBadCursorDoesNotSendAnotherRequest() = runBlocking {
        for ((provider, hint) in listOf(
            "magpie" to """"has_more":true,"last_id":"x"""",
            "deepseek" to """"next":"https://other.invalid/"""",
            "google" to """"nextPageToken":"fixture-only"""",
            "anthropic" to """"has_more":true""",
            "openai" to """"has_more":true,"last_id":"../bad""""
        )) {
            var calls = 0
            val result = ModelCatalog {
                calls++
                Page(it, """{"data":[{"id":"one"}],$hint}""")
            }.read(profile(provider))
            assertEquals(1, calls)
            assertEquals(mapOf("models" to listOf("one"), "complete" to false), result.wire())
        }
    }

    @Test fun redirectMalformedPageOrCursorLoopKeepsOnlyVerifiedEarlierRows() = runBlocking {
        for (status in listOf(302, 403, 429, 200, 201)) {
            var count = 0
            val result = ModelCatalog {
                when {
                    ++count == 1 -> Page(it, google("first", "next"))
                    status == 201 -> Page(it, google("second", "next"))
                    else -> Page(it, "broken", status)
                }
            }.read(profile())
            assertEquals(2, count)
            assertFalse(result.complete)
            assertEquals(if (status == 201) listOf("first", "second") else listOf("first"), result.models)
        }
    }

    @Test fun capsRequestsUniqueModelsAndTotalDecodedBytesSeparately() = runBlocking {
        var count = 0
        val pages = ModelCatalog { Page(it, google("same", (++count).toString())) }.read(profile())
        assertEquals(20, count)
        assertFalse(pages.complete)
        val rows = (0..1000).joinToString(",") { """{"id":"m$it"}""" }
        val models = ModelCatalog { Page(it, """{"data":[$rows]}""") }.read(profile())
        assertEquals(1000, models.models.size)
        assertFalse(models.complete)
        count = 0
        val filler = "x".repeat(1_650_000)
        val bytes = ModelCatalog {
            val page = (++count).toString()
            Page(it, """{"data":[{"id":"m$page"}],"nextPageToken":"$page","filler":"$filler"}""")
        }.read(profile())
        assertEquals(4, count)
        assertEquals(listOf("m1", "m2", "m3"), bytes.models)
        assertFalse(bytes.complete)
        val oversized = ModelCatalog { Page(it, filler + filler) }
        assertTrue(runCatching { oversized.read(profile()) }.isFailure)
    }

    @Test fun authorizationChangesDoNotReturnPartialData() = runBlocking {
        var calls = 0
        val catalog = ModelCatalog { calls++; Page(it, google("one", "next")) }
        val result = runCatching { catalog.read(profile()) { error("已撤销") } }
        assertEquals("已撤销", result.exceptionOrNull()?.message)
        assertEquals(1, calls)
    }

    @Test fun cancellingOneLookupDisconnectsItWithoutLosingAnotherReceipt() = runBlocking {
        val started = CompletableDeferred<Unit>()
        lateinit var blocked: Page
        val catalog = ModelCatalog {
            if (!started.isCompleted) Page(it, wait = started).also { page -> blocked = page }
            else Page(it, google("new"))
        }
        val pending = async { catalog.preview("1") { profile() } }
        withTimeout(2000) { started.await() }
        catalog.cancel("other")
        assertEquals(listOf("new"), catalog.preview("2") { profile() })
        assertEquals(0, blocked.closes.get())
        catalog.cancel("1")
        assertEquals(mapOf("cancelled" to true), withTimeout(2000) { pending.await() })
        assertEquals(1, blocked.closes.get())
        assertEquals(listOf("new"), catalog.preview("1") { profile() })
    }

    @Test fun timeoutClosesBlockedReadAndReturnsOnlyCompletedPages() = runBlocking {
        val started = CompletableDeferred<Unit>()
        lateinit var blocked: Page
        val result = withTimeout(3000) {
            ModelCatalog(500) {
                if (it.query == null) Page(it, google("first", "more"))
                else Page(it, wait = started).also { page -> blocked = page }
            }.read(profile())
        }
        assertTrue(started.isCompleted)
        assertEquals(1, blocked.closes.get())
        assertEquals(listOf("first"), result.models)
        assertFalse(result.complete)
    }
}
