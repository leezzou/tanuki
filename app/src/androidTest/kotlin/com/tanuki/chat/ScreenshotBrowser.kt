package com.tanuki.chat

import android.content.ContextWrapper
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.AgentBrowserControlTest
import com.tanuki.agents.DeviceToolRegistry
import com.tanuki.agents.DeviceTools
import com.tanuki.browser.AgentBrowserController
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.FutureTask
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** 仅测试盘使用。页面由测试专用回环服务提供，独立的标签库和授权设置销毁时清除。 */
internal class ScreenshotBrowser(
    private val runtime: RuntimeManager,
    private val program: AgentProgram,
    private val stage: (String) -> Unit,
) : DeviceTools, AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "douya-image-" + UUID.randomUUID()
    private val scratch = File(context.cacheDir, name).apply { check(mkdirs()) }
    private val page = AgentBrowserControlTest.LocalPage()
    private val canary = "private-" + UUID.randomUUID()
    private lateinit var browser: AgentBrowserController
    private lateinit var tools: DeviceTools
    private lateinit var publicId: String
    @Volatile private var loginId = ""
    @Volatile private var methods = 0

    private fun ui(block: () -> Unit) {
        val task = FutureTask { block() }
        instrumentation.runOnMainSync(task)
        task.get()
    }

    suspend fun open() {
        ui {
            val isolated = object : ContextWrapper(context) { override fun getFilesDir() = scratch }
            browser = AgentBrowserController(isolated) { emptySet() }
            browser.setBackgroundEnabled(true)
            browser.revoke()
            publicId = browser.state.value.activeTab
            val html = """<!doctype html><meta charset="utf-8">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none';style-src 'unsafe-inline'">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <meta name="color-scheme" content="only light"><title>DOUYA_VISIBLE</title>
                <style>body{margin:0}div{height:800px}</style>
                <div style="background:#e2272f"></div><div style="background:#21c850"></div>
                <div style="background:#295bdd"></div>"""
            // 使用真实导航路径，避免内存 HTML 的 data:/about:blank 回调触发普通网页地址限制。
            page.htmlOverride = html
            browser.navigate(page.url)
        }
        val registry = DeviceToolRegistry(runtime, context.getSharedPreferences(name, 0)) { browser }
        registry.change(program, "browser", "view", 0)
        tools = checkNotNull(registry.forAgent(program) { true })
        withTimeout(15_000L) {
            while (browser.state.value.let { it.loading || it.title != "DOUYA_VISIBLE" }) delay(50)
        }
        check(names() == setOf("browser_view"))
        stage("page-ready")
    }

    /** 和浏览器权限回归相同，仅给独立测试标签加上敏感标记，不打开真实授权网址。 */
    fun protectTab() = ui {
        check(methods == 1 && browser.state.value.activeTab == publicId)
        loginId = checkNotNull(browser.newTab())
        check(loginId != publicId && loginId == browser.state.value.activeTab)
        val tabs = AgentBrowserController::class.java.getDeclaredField("tabs")
            .apply { isAccessible = true }.get(browser) as List<*>
        val tab = tabs.last()!!
        tab.javaClass.getDeclaredField("privateLogin").apply { isAccessible = true }.setBoolean(tab, true)
        tab.javaClass.getDeclaredField("url").apply { isAccessible = true }.set(tab, "https://example.test/?code=$canary")
        tab.javaClass.getDeclaredField("title").apply { isAccessible = true }.set(tab, canary)
    }

    private fun hidden(text: String) {
        check(canary !in text && (loginId.isEmpty() || loginId !in text))
    }

    fun inspect(turn: Int, body: String) {
        check(methods == turn)
        check(browser.state.value.authorizedClient == null)
        if (turn >= 2) check(loginId.isNotEmpty() && browser.state.value.activeTab == loginId)
        hidden(body)
        stage("request-$turn")
    }

    override fun names(): Set<String> {
        val offered = tools.names()
        check("browser_action" !in offered)
        return offered.intersect(setOf("browser_view"))
    }

    override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean): JSONObject {
        check(name in names())
        check(method == listOf("screenshot", "snapshot", "screenshot", "tabs")[methods])
        val reply = tools.invoke(name, method, params, active)
        hidden(reply.toString())
        when (methods) {
            0 -> {
                check(reply.getBoolean("ok"))
                val image = reply.getJSONObject("result")
                check(image.getString("scope") == "full_document" && image.getString("mimeType") == "image/png")
                check(image.getInt("sourceHeight") > image.getInt("viewportHeight") && image.getInt("viewportHeight") > 0)
                verifyImage("image/png", image.getString("base64"))
            }
            1, 2 -> {
                check(!reply.getBoolean("ok") && !reply.has("result"))
                check(reply.getJSONObject("error").getString("code") == "private_page")
            }
            3 -> {
                check(reply.getBoolean("ok"))
                val result = reply.getJSONObject("result")
                check(result.getString("activeTab").isEmpty())
                val tab = result.getJSONArray("tabs").objects().single()
                check(tab.getString("id") == publicId && tab.getString("title") == "DOUYA_VISIBLE")
            }
        }
        stage("browser-$method-" + if (reply.getBoolean("ok")) "ok" else "private-page")
        methods++
        return reply
    }

    /** 官方客户端可重编码和等比缩放，仍须保留整页首、中、尾三个色带。 */
    fun verifyImage(mime: String, encoded: String) {
        check(encoded.length in 1..(4 * 1024 * 1024))
        val bytes = Base64.getDecoder().decode(encoded)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        check(bounds.outMimeType == mime && mime in setOf("image/png", "image/jpeg", "image/webp"))
        check(bounds.outWidth in 1..2048 && bounds.outHeight in 3..2048)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            listOf(0xe2272f, 0x21c850, 0x295bdd).forEachIndexed { i, rgb ->
                val pixel = bitmap.getPixel(bitmap.width / 2, (2 * i + 1) * bitmap.height / 6)
                for (bit in listOf(0, 8, 16)) {
                    check(abs(((pixel shr bit) and 255) - ((rgb shr bit) and 255)) <= 32)
                }
            }
        } finally {
            bitmap.recycle()
        }
        stage(if (methods == 0) "browser-pixels" else "model-pixels")
    }

    override fun close() {
        try {
            if (::browser.isInitialized) ui { browser.close() }
        } finally {
            page.close()
            context.deleteSharedPreferences(name)
            scratch.deleteRecursively()
        }
    }
}
