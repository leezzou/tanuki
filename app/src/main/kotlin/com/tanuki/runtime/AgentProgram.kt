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
}
