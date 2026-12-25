package com.tanuki.runtime

import android.content.Context

/** 只传递两个经过顺序校验的版本号，禁止 URL、包名与命令进入远端参数。 */
internal data class AgentUpgrade(val from: String, val target: String) {
    init {
        require(valid(from) && valid(target))
        val parts = from.split('.').zip(target.split('.'))
        val first = requireNotNull(parts.firstOrNull { (a, b) -> a != b })
        require(first.first.toInt() < first.second.toInt())
    }
    companion object {
        private val version = Regex("""(?:0|[1-9]\d{0,5})(?:\.(?:0|[1-9]\d{0,5})){2}""")
        fun valid(value: String) = version.matches(value)
    }
}

internal fun AgentProgram.bin(home: String): String? = if (this == AgentProgram.CUSTOM) null
    else "$home/.local/share/douya-cli/$name/current/node_modules/.bin"

/** 仅接受 APK 内置的安装程序。SSH 命令中无用户输入、工作区路径或凭据。 */
class AgentSetupRequest private constructor(
    val program: AgentProgram,
    private val action: String,
    private val source: String,
    private val localOnly: Boolean = false,
    private val gateway: String = "",
    private val upgrade: AgentUpgrade? = null
) {
    /** 只有本 APK 的对话桥可以随启动设置切换。安装、检查和登录保持兼容环境。 */
    internal val chatBridge: Boolean get() = action.isEmpty() && !localOnly

    internal fun localArgs() = if (action == "PTY") ptyArgs(source, program.name)
        else listOf("/opt/node/bin/node", "-e", gateway + source, "--") + arguments()
    private fun arguments() = when (action) {
        "" -> listOf(program.name)
        "INVENTORY" -> listOf(action)
        "UPDATES" -> if (program == AgentProgram.CUSTOM) listOf(action) else listOf(action, program.name)
        "UPDATE" -> requireNotNull(upgrade).let { listOf(action, program.name, it.from, it.target) }
        else -> listOf(action, program.name)
    }

    internal fun remoteCommand(): String {
        require(!localOnly)
        val quoted = source.replace("'", "'\\''")
        return "export PATH=\"\$HOME/.local/bin:\$PATH\" && " +
            "if command -v node >/dev/null 2>&1; then exec node -e '$quoted' -- ${arguments().joinToString(" ")}; " +
            "else printf 'START\\nNO_NODE\\n'; fi"
    }

    companion object {
        internal fun bridgeProbe(context: Context): String {
            val script = launch(context, AgentProgram.CUSTOM)
            return "new Function(" + org.json.JSONObject.quote(script.gateway + script.source) + ");"
        }

        internal fun launch(context: Context, program: AgentProgram): AgentSetupRequest {
            val source = context.assets.open("cli/bridge.cjs").bufferedReader().use { it.readText() }
            val gateway = context.assets.open("cli/model-gateway.cjs").bufferedReader().use { it.readText() }
            val local = if (program in com.tanuki.agents.DeviceToolPolicy.supported) {
                val schema = context.assets.open("tools/douya-mcp.mjs").use { it.readBytes() }
                val broker = context.assets.open("cli/local-tools.cjs").bufferedReader().use { it.readText() }
                "const douyaToolSource='" + java.util.Base64.getEncoder().encodeToString(schema) + "';\n" + broker
            } else ""
            val script = gateway + "\n" + local + "\n"
            check((script + source).toByteArray().size < 125_000) { "本机桥超过单参数长度限制" }
            return AgentSetupRequest(program, "", source, gateway = script)
        }

        internal fun login(context: Context, program: AgentProgram): AgentSetupRequest {
            require(program != AgentProgram.CUSTOM && program != AgentProgram.CODEX)
            return AgentSetupRequest(program, "PTY", ptySource(context), localOnly = true)
        }

        private fun ptySource(context: Context) =
            context.assets.open("cli/guest_pty.py").bufferedReader().use { it.readText() }

        private fun ptyArgs(source: String, program: String) =
            listOf("/usr/bin/python3", "-I", "-u", "-c", source, program)

        internal fun terminalArgs(context: Context) = ptyArgs(ptySource(context), "SHELL")

        internal fun codexLogin(context: Context): AgentSetupRequest {
            val check = load(context, AgentProgram.CODEX, false)
            val login = context.assets.open("cli/codex-login.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(AgentProgram.CODEX, "CHECK", check.source + "\n" + login, localOnly = true)
        }

        internal fun inventory(context: Context, online: Boolean = false, only: AgentProgram? = null): AgentSetupRequest {
            require(only == null || (online && only != AgentProgram.CUSTOM))
            val source = context.assets.open("cli/setup.cjs").bufferedReader().use { it.readText() }
            // 不将任何程序的私有目录加入 PATH。这里只使用公共的安装检查租约。
            return AgentSetupRequest(only ?: AgentProgram.CUSTOM, if (online) "UPDATES" else "INVENTORY", source)
        }

        internal fun update(context: Context, program: AgentProgram, upgrade: AgentUpgrade): AgentSetupRequest {
            require(program != AgentProgram.CUSTOM)
            val source = context.assets.open("cli/setup.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(program, "UPDATE", source, upgrade = upgrade)
        }

        internal fun load(context: Context, program: AgentProgram, install: Boolean): AgentSetupRequest {
            require(!install || program != AgentProgram.CUSTOM)
            val source = context.assets.open("cli/setup.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(program, if (install) "INSTALL" else "CHECK", source)
        }
    }
}
