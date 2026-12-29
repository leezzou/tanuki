package com.tanuki.runtime

/** 入口只能来自枚举。自选程序由用户在目标主机安装为 douya-agent。 */
enum class AgentProgram(val title: String, executable: String) {
    CODEX("Codex", "codex"),
    CLAUDE("Claude Code", "claude"),
    GEMINI("Gemini CLI", "gemini"),
    OPENCODE("OpenCode", "opencode"),
    ANTIGRAVITY("Antigravity", "agy"),
    QWEN("Qwen Code", "qwen"),
    GOOSE("Goose", "goose"),
    PI("Pi", "pi"),
    CUSTOM("自定义 CLI", "douya-agent");

    val argv = listOf(executable)

    // 仅约束豆芽启动的助手。普通终端和已有的用户配置不参与登录决策。
    val requiresModelChannel: Boolean get() = this == CLAUDE || this == GEMINI
    val allowsLoginTerminal: Boolean get() = when (this) {
        OPENCODE, QWEN, GOOSE, PI, ANTIGRAVITY -> true
        else -> false
    }
}
