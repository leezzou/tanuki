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
import java.util.concurrent.atomic.AtomicInteger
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
    private val navigations = AtomicInteger()
    private val operations = java.util.concurrent.CopyOnWriteArrayList<String>()
    val tools = object : DeviceTools by delegate {
        override suspend fun invoke(
            name: String, method: String, params: JSONObject, active: () -> Boolean
        ): JSONObject {
            operations.add("$name:$method")
            if (method == "navigate" || method == "new_tab") navigations.incrementAndGet()
            val reply = delegate.invoke(name, method, params, active)
            last = reply
            val status = if (reply.optBoolean("ok")) "ok" else reply.optJSONObject("error")?.optString("code")
            stage("web-$method-$status")
            return reply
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

    /** 必须先收到真正的导航回执，再由合成上游注入错误或搜索工具。 */
    fun opening(turn: Int, input: JSONObject): Pair<String, String>? {
        val tool = input.getJSONArray("tools").objects().single { it.getString("name").endsWith("browser_action") }
        if (turn == 1) {
            check(navigations.get() == 0)
            return tool.getString("name") to JSONObject().put("action", "navigate").put("url", page.url).toString()
        }
        check(turn == 2)
        val blocks = input.getJSONArray("messages").objects().flatMap { it.optJSONArray("content")?.objects().orEmpty() }
        val call = blocks.single { it.optString("type") == "tool_use" }
        check(call.getString("name") == tool.getString("name") && call.getString("id") == "call_plan_1")
        val args = call.getJSONObject("input")
        check(args.getString("action") == "navigate" && args.getString("url") == page.url)
        val result = blocks.single { it.optString("type") == "tool_result" }
        check(result.getString("tool_use_id") == call.getString("id") && !result.optBoolean("is_error"))
        val receipt = result.getJSONArray("content").objects().single {
            it.optString("type") == "text" && "accepted" in it.optString("text")
        }
        check(JSONObject(receipt.getString("text")).getBoolean("accepted"))
        verifyOpenedOnce()
        stage("web-navigation-confirmed")
        return null
    }

    fun verifyOpenedOnce() {
        // 本机在第二次推理前拒绝授权时，上游不会收到导航回执，也不能靠它等待 WebView 加载。
        awaitTitle("Ready")
        check(navigations.get() == 1)
        check(last.getBoolean("ok") && last.getJSONObject("result").getBoolean("accepted"))
        val state = browser.state.value
        check(!state.loading && state.url == page.url && state.title == "Ready")
    }

    fun verifyClaudeFlow(snapshot: Boolean) {
        val first = listOf("browser_action:navigate")
        if (!snapshot) {
            check(operations == first)
            verifyOpenedOnce()
            return
        }
        check(operations == first + "browser_view:snapshot" && navigations.get() == 1)
        check(last.getBoolean("ok") && last.getJSONObject("result").getJSONArray("elements").objects().any {
            it.optString("label") == "DOUYA_MARKER"
        })
        val state = browser.state.value
        check(!state.loading && state.url == page.url && state.title == "Ready")
    }

    /** 官方 --bare 模式直接声明可用工具。要求真实导航、快照和两次回执，不计为搜索。 */
    fun direct(turn: Int, input: JSONObject): Pair<String, String>? {
        val names = input.getJSONArray("tools").objects().map { it.getString("name") }
        val view = "mcp__douya__browser_view"
        check("ToolSearch" !in names && "DeferredToolPlaceholder" !in names && names.count { it == view } == 1)
        if (turn == 1) return opening(turn, input)
        if (turn == 2) {
            check(opening(turn, input) == null)
            return view to """{"action":"snapshot"}"""
        }
        check(turn == 3)
        val blocks = input.getJSONArray("messages").objects().flatMap { it.optJSONArray("content")?.objects().orEmpty() }
        val calls = blocks.filter { it.optString("type") == "tool_use" }
        val results = blocks.filter { it.optString("type") == "tool_result" }
        val ids = listOf("call_plan_1","call_plan_2")
        check(calls.map { it.getString("id") } == ids && results.map { it.getString("tool_use_id") } == ids)
        check(results.none { it.optBoolean("is_error") })
        check(calls.last().getString("name") == view && calls.last().getJSONObject("input").getString("action") == "snapshot")
        check("DOUYA_MARKER" in results.last().toString())
        verifyClaudeFlow(true)
        stage("web-direct-snapshot-confirmed")
        return null
    }

    /** 由官方 CLI 自己执行 ToolSearch。若降级为全量工具或文字回执，不能算作发现成功。 */
    fun search(turn: Int, input: JSONObject): Pair<String, String>? {
        val names = input.getJSONArray("tools").objects().map { it.getString("name") }
        val view = "mcp__douya__browser_view"
        check("DeferredToolPlaceholder" !in names && names.count { it == view } == 1)
        if (turn == 1) return opening(turn, input)
        val query = "select:$view"
        if (turn == 2) {
            check(opening(turn, input) == null)
            check(names.count { it == "ToolSearch" } == 1) { "当前 Claude 未声明 ToolSearch" }
            return "ToolSearch" to JSONObject().put("query",query).toString()
        }
        check(turn in 3..4)
        val blocks = input.getJSONArray("messages").objects().flatMap { it.optJSONArray("content")?.objects().orEmpty() }
        val calls = blocks.filter { it.optString("type") == "tool_use" }
        val results = blocks.filter { it.optString("type") == "tool_result" }
        val ids = (1 until turn).map { "call_plan_$it" }
        check(calls.map { it.getString("id") } == ids && results.map { it.getString("tool_use_id") } == ids)
        check(results.none { it.optBoolean("is_error") })
        check(calls[1].getString("name") == "ToolSearch" && calls[1].getJSONObject("input").getString("query") == query)
        val reference = results[1].getJSONArray("content").objects().single { it.optString("type") == "tool_reference" }
        check(reference.length() == 2 && reference.getString("tool_name") == view)
        if (turn == 3) {
            verifyClaudeFlow(false)
            stage("web-reference-confirmed")
            return view to """{"action":"snapshot"}"""
        }
        check(calls[2].getString("name") == view && calls[2].getJSONObject("input").getString("action") == "snapshot")
        check("DOUYA_MARKER" in results[2].toString())
        verifyClaudeFlow(true)
        stage("web-snapshot-confirmed")
        return null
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
