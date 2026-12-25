package com.tanuki.chat

import android.content.ContextWrapper
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.AgentBrowserControlTest
import com.tanuki.agents.DeviceToolRegistry
import com.tanuki.agents.DeviceTools
import com.tanuki.browser.AgentBrowserController
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import java.io.File
import org.json.JSONObject

/** 只加载本地合成页面，独立的标签库和授权设置随测试销毁。 */
internal class BrowserToolScenario(
    runtime: RuntimeManager, program: AgentProgram, private val stage: (String) -> Unit
) : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "browser-tool-" + System.nanoTime()
    private val scratch = File(context.cacheDir, name).apply { check(mkdirs()) }
    private val page = AgentBrowserControlTest.LocalPage().apply {
        htmlOverride = """<!doctype html><title>Ready</title>
            <button onclick="document.title='Clicked';document.body.innerText='DOUYA_CLICKED'">DOUYA_MARKER</button>"""
    }
    private lateinit var browser: AgentBrowserController
    private fun ui(block: () -> Unit) = instrumentation.runOnMainSync(block)
    init {
        ui {
            val isolated = object : ContextWrapper(context) { override fun getFilesDir() = scratch }
            browser = AgentBrowserController(isolated) { emptySet() }
            // 对话期间浏览器页不在前台，只保持当前标签活跃。
            browser.setBackgroundEnabled(true)
            browser.activateDefaultControl()
            check(browser.state.value.authorizedClient != null)
        }
    }
    private val registry = DeviceToolRegistry(runtime, context.getSharedPreferences(name, 0)) { browser }
    private val delegate = checkNotNull(registry.forAgent(program) { true })
    init {
        val other = if (program == AgentProgram.CLAUDE) AgentProgram.CODEX else AgentProgram.CLAUDE
        val secondary = checkNotNull(registry.forAgent(other) { true })
        check(registry.forAgent(AgentProgram.CUSTOM) { true } == null)
        check(checkNotNull(registry.forAgent(program) { false }).names().isEmpty())
        if (program == AgentProgram.ANTIGRAVITY) {
            // 旧的通用允许策略不能影响新增助手，先确认默认不提供浏览器，再由测试端显式分配。
            check(delegate.names().isEmpty())
            registry.change(program,"browser","control",0)
            check(runCatching { registry.change(program,"browser","off",0) }.isFailure)
        }
        check("browser_action" in delegate.names())
        registry.change(other,"browser","view",0)
        check("browser_action" !in secondary.names() && "browser_view" in secondary.names())
        check(runCatching { registry.change(other,"browser","control",0) }.isFailure)
        registry.change(other,"browser","off",1)
        check(secondary.names().isEmpty() && "browser_action" in delegate.names())
        registry.change(other,"files","view",2)
        check(secondary.names() == setOf("shared_files") && "shared_files" !in delegate.names())
        registry.change(other,"phone","confirm",3)
        check("android_click" in secondary.names() && "android_click" !in delegate.names())
    }

    @Volatile private var last = JSONObject()
    val tools = object : DeviceTools by delegate {
        override suspend fun invoke(
            name: String, method: String, params: JSONObject, active: () -> Boolean
        ): JSONObject = delegate.invoke(name, method, params, active).also {
            last = it
            val status = if (it.optBoolean("ok")) "ok" else it.optJSONObject("error")?.optString("code")
            stage("web-$method-$status")
        }
    }

    private fun awaitTitle(title: String) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!browser.state.value.loading && browser.state.value.title == title) return
            Thread.sleep(50)
        }
        error("测试网页未完成预期操作")
    }

    fun next(turn: Int, input: JSONObject): Pair<String, String>? {
        val names = input.getJSONArray("tools").objects().map { it.getString("name") }
        if (names.none { it.endsWith("browser_view") }) stage("web-tools-absent")
        val view = names.single { it.endsWith("browser_view") }
        val act = names.single { it.endsWith("browser_action") }
        fun returned(marker: String) {
            val result = input.getJSONArray("messages").objects().flatMap {
                it.optJSONArray("content")?.objects().orEmpty()
            }.last { it.optString("type") == "tool_result" }
            check(marker in result.toString()) { "模型未收到第 $turn 轮预期结果" }
        }
        stage("web-turn-$turn")
        return when (turn) {
            1 -> act to """{"action":"new_tab","url":"${page.url}"}"""
            2 -> {
                check(last.getBoolean("ok"))
                awaitTitle("Ready")
                view to """{"action":"snapshot"}"""
            }
            3 -> {
                returned("DOUYA_MARKER")
                val snapshot = last.getJSONObject("result")
                val node = snapshot.getJSONArray("elements").objects().single { it.getString("label") == "DOUYA_MARKER" }
                act to JSONObject().put("action","click").put("documentId", snapshot.getString("documentId"))
                    .put("elementId", node.getString("elementId")).toString()
            }
            4 -> {
                check(last.getBoolean("ok"))
                awaitTitle("Clicked")
                ui { browser.revoke() }
                act to """{"action":"navigate","url":"${page.url}?denied"}"""
            }
            5 -> {
                check(last.getJSONObject("error").getString("code") == "permission_required")
                returned("permission_required")
                view to """{"action":"snapshot"}"""
            }
            6 -> {
                returned("DOUYA_CLICKED")
                awaitTitle("Clicked")
                check(browser.state.value.authorizedClient == null)
                null
            }
            else -> error("多余的工具请求")
        }
    }

    override fun close() {
        ui { browser.close() }
        page.close()
        context.deleteSharedPreferences(name)
        scratch.deleteRecursively()
    }
}
