package com.tanuki.agents

import android.content.SharedPreferences
import com.tanuki.TanukiApp
import com.tanuki.browser.AgentBrowserController
import com.tanuki.device.PhoneControlService
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 工具由本机宿主提供。远程会话、模型渠道与 CLI 自身均不持有手机浏览器的连接凭据。 */
internal interface DeviceTools {
    fun names(): Set<String>
    fun runtimeRevision(): Long? = null
    fun beginTurn(): Set<String> = names()
    suspend fun finishTurn() {}
    suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean): JSONObject
}

internal object DeviceToolPolicy {
    val supported = setOf(AgentProgram.CLAUDE, AgentProgram.CODEX, AgentProgram.OPENCODE,
        AgentProgram.GEMINI, AgentProgram.QWEN, AgentProgram.PI, AgentProgram.GOOSE, AgentProgram.ANTIGRAVITY)
    fun initial(program: AgentProgram, kind: String) = if (program == AgentProgram.ANTIGRAVITY) "off"
        else modes.getValue(kind).first()
    val modes = mapOf(
        "browser" to listOf("control", "view", "off"),
        "files" to listOf("off", "view"),
        "runtime" to listOf("off", "confirm"),
        "phone" to listOf("off", "confirm"),
    )
    private val view = setOf("tabs", "snapshot", "screenshot")
    private val action = setOf("navigate", "new_tab", "select_tab", "close_tab", "click", "type", "scroll",
        "back", "forward", "reload", "find", "zoom")
    fun accepts(name: String, method: String) = when (name) {
        "status" -> method == "status"
        "browser_view" -> method in view
        "browser_action" -> method in action
        "shared_files" -> method in setOf("list", "stat", "read")
        "android_screen" -> method == "screen"
        "android_click" -> method == "tap"
        else -> false
    }

    fun offered(browser: String, files: String, phone: String): Set<String> = buildSet {
        if (browser == "control" || browser == "view") {
            add("status")
            add("browser_view")
            if (browser == "control") add("browser_action")
        }
        if (files == "view") add("shared_files")
        if (phone == "confirm") {
            add("android_screen")
            add("android_click")
        }
    }

    fun error(code: String) = JSONObject().put("ok", false).put("error", JSONObject().put("code", code))
}

/** 配置按 Agent 保存，授权票据和当前页面始终由浏览器控制器校验。 */
internal class DeviceToolRegistry(
    private val runtime: RuntimeManager,
    private val prefs: SharedPreferences = runtime.context.getSharedPreferences("douya-device-tools", 0),
    private val acquireBrowser: suspend (valid: () -> Boolean) -> AgentBrowserController? = { valid ->
        (runtime.context.applicationContext as TanukiApp).acquireBrowser(valid)
    },
) {
    private val available by lazy {
        runCatching {
            androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)
        }.getOrDefault(false)
    }

    private fun revision(program: AgentProgram) = prefs.getLong("revision.${program.name}", 0)
    private fun policy(program: AgentProgram, kind: String): String {
        val modes = DeviceToolPolicy.modes.getValue(kind)
        return prefs.getString("$kind.${program.name}", DeviceToolPolicy.initial(program, kind))
            ?.takeIf { it in modes } ?: "off"
    }

    fun list(): Map<String, Any> = synchronized(prefs) {
        mapOf("browserAvailable" to available, "items" to DeviceToolPolicy.supported.map { program ->
            mapOf("program" to program.name, "title" to program.title, "revision" to revision(program)) +
                DeviceToolPolicy.modes.keys.associateWith { policy(program, it) } + runtime.extensions.projectView(program)
        })
    }

    fun change(program: AgentProgram, kind: String, mode: String, expected: Long) = synchronized(prefs) {
        require(program in DeviceToolPolicy.supported && mode in DeviceToolPolicy.modes.getValue(kind))
        check(expected == revision(program) && expected < Long.MAX_VALUE)
        check(prefs.edit().putString("$kind.${program.name}", mode)
            .putLong("revision.${program.name}", expected + 1).commit())
    }

    fun forAgent(program: AgentProgram, sameHost: () -> Boolean): DeviceTools? {
        if (program !in DeviceToolPolicy.supported) return null
        return object : DeviceTools {
            // 审批由会话的本机扩展层负责。撤销再开启也不恢复此前的调用。
            override fun runtimeRevision(): Long? = synchronized(prefs) {
                if (policy(program,"runtime") == "confirm") revision(program) else null
            }

            override fun names(): Set<String> {
                if (!sameHost() || !runtime.state.value.remote.usingPhone) return emptySet()
                return DeviceToolPolicy.offered(policy(program,"browser"), policy(program,"files"), policy(program,"phone"))
            }

            override suspend fun invoke(
                name: String, method: String, params: JSONObject, active: () -> Boolean
            ): JSONObject = withContext(Dispatchers.IO) {
                val current = revision(program)
                fun valid() = active() && current == revision(program) && name in names() && DeviceToolPolicy.accepts(name, method)
                if (!valid()) return@withContext DeviceToolPolicy.error("tool_disabled")
                try {
                    val reply = when (name) {
                        "shared_files" -> readShared(program, method, params, ::valid)
                        "android_screen", "android_click" -> {
                            val ref = if (method == "tap") params.getString("id") else null
                            val service = checkNotNull(PhoneControlService.connected)
                            val result = service.requestFromAgent(program, ref, ::valid)
                            JSONObject().put("ok", true).put("result", result)
                        }
                        else -> {
                            if (!available) return@withContext DeviceToolPolicy.error("webview_update_required")
                            val controller = withContext(Dispatchers.Main.immediate) {
                                if (valid()) acquireBrowser(::valid) else null
                            }
                            if (controller == null || controller.state.value.closed || !valid())
                                DeviceToolPolicy.error("browser_unavailable")
                            else controller.localRequest(method, params, ::valid)
                        }
                    }
                    if (valid()) reply else DeviceToolPolicy.error("tool_disabled")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { DeviceToolPolicy.error("permission_required") }
            }
        }
    }

    private suspend fun readShared(
        program: AgentProgram, method: String, params: JSONObject, valid: () -> Boolean
    ): JSONObject {
        val path = params.getString("path")
        require((path == "/phone" || path.startsWith("/phone/")) && ".." !in path.split('/'))
        if (method == "read") require(params.getInt("length") in 1..16384)
        if (method == "list") require(params.getInt("limit") in 1..120)
        val result = runtime.fileTransfers.track("${program.title} 读取共享文件") { id ->
            runtime.phoneFiles.access.execute(method, params, isCurrent = valid) { read, total ->
                runtime.fileTransfers.update(id, read, total)
            }
        }
        return JSONObject().put("ok", true).put("result", result)
    }
}
