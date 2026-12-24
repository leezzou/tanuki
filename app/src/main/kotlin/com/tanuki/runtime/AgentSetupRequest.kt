package com.tanuki.runtime

import android.content.Context

internal fun AgentProgram.bin(home: String): String? = if (this == AgentProgram.CUSTOM) null
    else "$home/.local/share/douya-cli/$name/current/node_modules/.bin"

/** 仅接受 APK 内置的安装程序。SSH 命令中无用户输入、工作区路径或凭据。 */
class AgentSetupRequest private constructor(
    val program: AgentProgram,
    private val action: String,
    private val source: String,
    private val localOnly: Boolean = false,
    private val gateway: String = ""
) {
    /** 只有本 APK 的对话桥可以随启动设置切换。安装、检查和登录保持兼容环境。 */
    internal val chatBridge: Boolean get() = action.isEmpty() && !localOnly

    internal fun localArgs() = listOf("/opt/node/bin/node", "-e", gateway + source, "--") + arguments()
    private fun arguments() = when (action) {
        "" -> listOf(program.name)
        "INVENTORY" -> listOf(action)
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
        internal fun launch(context: Context, program: AgentProgram): AgentSetupRequest {
            val source = context.assets.open("cli/bridge.cjs").bufferedReader().use { it.readText() }
            val gateway = context.assets.open("cli/model-gateway.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(program, "", source, gateway = gateway + "\n")
        }

        internal fun login(context: Context, program: AgentProgram): AgentSetupRequest {
            require(program != AgentProgram.CUSTOM && program != AgentProgram.CODEX)
            val source = context.assets.open("cli/interactive.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(program, "", source, localOnly = true)
        }

        internal fun codexLogin(context: Context): AgentSetupRequest {
            val check = load(context, AgentProgram.CODEX, false)
            val login = context.assets.open("cli/codex-login.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(AgentProgram.CODEX, "CHECK", check.source + "\n" + login, localOnly = true)
        }

        internal fun inventory(context: Context): AgentSetupRequest {
            val source = context.assets.open("cli/setup.cjs").bufferedReader().use { it.readText() }
            // 不将任何程序的私有目录加入 PATH。这里只使用公共的安装检查租约。
            return AgentSetupRequest(AgentProgram.CUSTOM, "INVENTORY", source)
        }

        internal fun load(context: Context, program: AgentProgram, install: Boolean): AgentSetupRequest {
            require(!install || program != AgentProgram.CUSTOM)
            val source = context.assets.open("cli/setup.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(program, if (install) "INSTALL" else "CHECK", source)
        }
    }
}
