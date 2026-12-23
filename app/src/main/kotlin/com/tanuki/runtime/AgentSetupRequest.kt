package com.tanuki.runtime

import android.content.Context

internal fun AgentProgram.bin(home: String): String? = if (this == AgentProgram.CUSTOM) null
    else "$home/.local/share/douya-agents/$name/current/node_modules/.bin"

/** 仅接受 APK 内置的安装程序。SSH 命令中无用户输入、工作区路径或凭据。 */
class AgentSetupRequest private constructor(
    val program: AgentProgram,
    private val action: String,
    private val source: String,
    private val localOnly: Boolean = false
) {
    internal fun localArgs() = listOf("/opt/node/bin/node", "-e", source, "--", action, program.name)

    internal fun remoteCommand(): String {
        require(!localOnly)
        // 用户自装的 ACP 也可能是独立二进制或 Python 程序，无需远端 Node.js。
        if (program == AgentProgram.CUSTOM) return "export PATH=\"\$HOME/.local/bin:\$PATH\" && " +
            "if command -v tanuki-acp >/dev/null 2>&1; then printf 'START\\nAVAILABLE\\n'; " +
            "else printf 'START\\nMISSING\\n'; fi"
        val quoted = source.replace("'", "'\\''")
        return "export PATH=\"\$HOME/.local/bin:\$PATH\" && " +
            "if command -v node >/dev/null 2>&1; then exec node -e '$quoted' -- $action ${program.name}; " +
            "else printf 'START\\nNO_NODE\\n'; fi"
    }

    companion object {
        internal fun codexLogin(context: Context): AgentSetupRequest {
            val check = load(context, AgentProgram.CODEX, false)
            val login = context.assets.open("acp/codex-login.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(AgentProgram.CODEX, "CHECK", check.source + "\n" + login, localOnly = true)
        }

        internal fun load(context: Context, program: AgentProgram, install: Boolean): AgentSetupRequest {
            require(!install || program != AgentProgram.CUSTOM)
            val source = context.assets.open("acp/setup.cjs").bufferedReader().use { it.readText() }
            return AgentSetupRequest(program, if (install) "INSTALL" else "CHECK", source)
        }
    }
}
