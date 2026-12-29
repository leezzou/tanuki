package com.tanuki.chat

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import com.tanuki.agents.DeviceToolRegistry
import com.tanuki.agents.DeviceTools
import com.tanuki.browser.AgentBrowserController
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** 真正的 WebView、原生权限门和 DOM 快照。唯一页面由内存提供，不向网络放行任何资源请求。 */
internal class BrowserLoopbackPage(
    private val runtime: RuntimeManager, private val relay: BrowserLoopbackRelay,
    private val stage: (String) -> Unit
) {
    private val context = runtime.context
    private val profile = UUID.randomUUID()
    private val storage = File(context.cacheDir,"loopback-$profile")
    private val loads = AtomicInteger()
    private val generation = runtime.backends.workspaceGeneration.value
    private var controller: AgentBrowserController? = null
    private var directoryOwned = false

    private fun local() = runtime.state.value.remote.usingPhone && !runtime.backends.stopped &&
        !runtime.backends.current.getCapabilities().privileged && generation == runtime.backends.workspaceGeneration.value

    private fun fixture(delegate: WebViewClient) = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        @Deprecated("兼容旧回调")
        override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            if (request.isForMainFrame && request.url.toString() == relay.url && request.method == "GET" &&
                !request.isRedirect && delegate.shouldInterceptRequest(view,request) == null && loads.incrementAndGet() == 1) {
                val html = "<!doctype html><html><head><title>Ready</title></head>" +
                    "<body><button>" + relay.marker + "</button></body></html>"
                return WebResourceResponse("text/html","utf-8",200,"OK",mapOf(
                    "Cache-Control" to "no-store", "Referrer-Policy" to "no-referrer",
                    "Content-Security-Policy" to "default-src 'none'; base-uri 'none'; form-action 'none'"
                ),html.byteInputStream())
            }
            return WebResourceResponse("text/plain","utf-8",403,"Forbidden",emptyMap(),"".byteInputStream())
        }
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) =
            delegate.onPageStarted(view,url,favicon)
        override fun onPageFinished(view: WebView, url: String?) = delegate.onPageFinished(view,url)
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) =
            delegate.onRenderProcessGone(view,detail)
    }

    suspend fun open(agent: AgentProgram = AgentProgram.CLAUDE): DeviceTools {
        check(local() && storage.mkdir())
        directoryOwned = true
        val isolated = object : ContextWrapper(context) { override fun getFilesDir() = storage }
        val browser = withContext(Dispatchers.Main.immediate) {
            val store = ProfileStore.getInstance()
            check(receipts(context).isEmpty()) { "请先在独立进程回收上一轮测试资料" }
            check(profile.toString() !in store.allProfileNames)
            check(receipt(context,profile.toString()).createNewFile())
            val instance = AgentBrowserController(isolated,profile)
            controller = instance
            val view = instance.webView
            check(WebViewCompat.getProfile(view).name == profile.toString())
            view.webViewClient = fixture(view.webViewClient)
            instance.setBackgroundEnabled(true)
            instance.activateDefaultControl()
            check(instance.state.value.authorizedClient != null && instance.state.value.url.isEmpty())
            instance
        }
        val prefs = context.getSharedPreferences(storage.name,Context.MODE_PRIVATE)
        val registry = DeviceToolRegistry(runtime,prefs) { browser }
        val delegate = checkNotNull(registry.forAgent(agent,::local))
        check(delegate.names().containsAll(relay.names))
        stage("isolated-view")
        return object : DeviceTools {
            override fun names() = delegate.names().intersect(relay.names.toSet())
            override suspend fun invoke(
                name: String, method: String, params: JSONObject, active: () -> Boolean
            ): JSONObject {
                val index = relay.beforeTool(name,method,params)
                check(local() && active())
                if (index == 1) verify()
                val result = delegate.invoke(name,method,params,active)
                check(result.opt("ok") == true)
                if (index == 0) {
                    withTimeout(12_000) {
                        browser.state.first { !it.loading && it.url == relay.url && it.title == "Ready" }
                    }
                    verify()
                    stage("page-loaded")
                }
                relay.afterTool(index,result.getJSONObject("result"))
                return result
            }
        }
    }

    fun verify() {
        val state = checkNotNull(controller).state.value
        check(local() && !state.closed && !state.loading && state.url == relay.url && state.title == "Ready")
        check(loads.get() == 1 && state.tabs.size == 1 && !state.privatePage)
    }

    companion object {
        // 只认本次测试独占的空文件凭据。未留凭据的资料即使名字相似也不读取或删除。
        private fun receipts(context: Context): List<String> =
            checkNotNull(context.noBackupFilesDir.list()).mapNotNull { file ->
                if (!file.startsWith("douya-browser-loopback-") || !file.endsWith(".guard")) return@mapNotNull null
                val name = file.removePrefix("douya-browser-loopback-").removeSuffix(".guard")
                val id = UUID.fromString(name)
                check(id.version() == 4 && id.variant() == 2 && id.toString() == name)
                val marker = receipt(context,name)
                check(java.nio.file.Files.isRegularFile(marker.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))
                check(marker.length() == 0L && marker.canonicalFile == marker)
                name
            }

        private fun receipt(context: Context, name: String) =
            File(context.noBackupFilesDir, "douya-browser-loopback-$name.guard")

        // WebView 进程已加载过的资料可能无法删除。仅在第二次独立的仪器启动时执行。
        suspend fun release(context: Context) {
            val store = ProfileStore.getInstance()
            val before = store.allProfileNames.toSet()
            val owned = receipts(context).single()
            check(owned in before && store.deleteProfile(owned))
            check(store.allProfileNames.toSet() == before - owned)
            // 删除成功后资料索引仍可能是延迟写回的，保留凭据直到第三个进程独立复查。
            kotlinx.coroutines.delay(13_000)
            check(store.allProfileNames.toSet() == before - owned)
        }

        fun verifyRelease(context: Context) {
            val owned = receipts(context).single()
            check(owned !in ProfileStore.getInstance().allProfileNames)
            check(receipt(context,owned).delete())
        }
    }

    suspend fun close() {
        try {
            withContext(Dispatchers.Main.immediate) {
                val current = controller
                controller = null
                if (current != null) {
                    // 部分 WebView 版本批量保存资料索引。仅在测试进程等待写回，实际回收由新进程校验。
                    check(receipts(context).single() == profile.toString())
                    check(profile.toString() in ProfileStore.getInstance().allProfileNames)
                    kotlinx.coroutines.delay(13_000)
                }
                current?.close()
                check(current == null || current.state.value.closed && current.state.value.authorizedClient == null)
            }
        } finally {
            if (directoryOwned) {
                context.deleteSharedPreferences(storage.name)
                check(storage.canonicalFile == storage && storage.parentFile == context.cacheDir)
                BrowserLoopbackHome.removeDirectory(storage)
            }
        }
    }
}
