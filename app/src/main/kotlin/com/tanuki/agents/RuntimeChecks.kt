package com.tanuki.agents

import com.tanuki.runtime.CommandKind
import com.tanuki.runtime.CommandResult
import com.tanuki.runtime.GuestCommand
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SelectedLaunch
import com.tanuki.runtime.launchTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** 查询由用户在本机逐项批准。程序、参数和回包格式固定，不接收脚本、工作目录或命令文本。 */
internal enum class RuntimeVersion(val program: String, val label: String, val args: List<String>, prefix: String) {
    NODE("node","Node.js",listOf("/opt/node/bin/node","--version"),""),
    PYTHON("python","Python",listOf("/usr/bin/python3","-I","-S","--version"),"Python "),
    GIT("git","Git",listOf("/usr/bin/git","--version"),"git version ");

    private val output = Regex(Regex.escape(prefix) + "(" + (if (program == "node") "v" else "") +
        "[0-9]{1,4}(?:[.][0-9]{1,4}){2})")
    fun version(reply: CommandResult): String? {
        if (reply.exitCode != 0 || reply.stdout.length > 48) return null
        return output.matchEntire(reply.stdout.removeSuffix("\n").removeSuffix("\r"))?.groupValues?.get(1)
    }
}

internal object RuntimeChecks {
    const val NAME = "runtime_check"

    fun permit(target: SelectedLaunch, generation: Long, stopped: Boolean) =
        target.takeIf { !it.privileged && !stopped && it.generation == generation }

    /** 在创建本机会话的 IO 协程内捕获目标。没有有效选择、环境缺失或已停机时省略该工具。 */
    fun target(runtime: RuntimeManager): SelectedLaunch? {
        val owner = runtime.backends
        return try {
            val selected = owner.picker().launchTarget(owner.workspaceGeneration.value)
            permit(selected,owner.workspaceGeneration.value,owner.stopped)
                ?.takeIf { owner.find(it.id).maintenance.baseReady() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    suspend fun execute(runtime: RuntimeManager, issued: SelectedLaunch, check: RuntimeVersion,
                        active: () -> Boolean): CommandResult = withContext(Dispatchers.IO) {
        val backend = runtime.backends.find(issued.id)
        val paths = runtime.paths
        val command = GuestCommand(paths.root,check.args,paths.home,File(paths.runtime,"cli-data"),
            backend.workspace.projectsRoot(),paths.engines,kind = CommandKind.CLIENT)
        // 批准之后重新选择一次，不能沿用已过期的会话或落到另一台设备。
        val current = checkNotNull(target(runtime))
        check(current.id == issued.id && current.generation == issued.generation && active())
        backend.execute(command,timeoutMs = 8_000L)
    }

    suspend fun run(method: String, params: JSONObject, active: () -> Boolean,
                    approve: suspend (RuntimeVersion) -> Boolean,
                    execute: suspend (RuntimeVersion) -> CommandResult): JSONObject {
        fun disabled() = DeviceToolPolicy.error("tool_disabled")
        fun failed() = DeviceToolPolicy.error("runtime_check_failed")
        val item = RuntimeVersion.entries.firstOrNull { method == it.program + "_version" }
        if (item == null || params.length() != 0) return DeviceToolPolicy.error("invalid_request")
        if (!active()) return disabled()
        val allowed = approve(item)
        if (!active()) return disabled()
        if (!allowed) return DeviceToolPolicy.error("user_denied")
        val reply = try { execute(item) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return if (active()) failed() else disabled() }
        if (!active()) return disabled()
        val version = item.version(reply) ?: return failed()
        val data = JSONObject().put("program",item.program).put("version",version)
        return JSONObject().put("ok",true).put("result",data)
    }
}
