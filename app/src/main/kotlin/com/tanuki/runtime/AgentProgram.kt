package com.tanuki.runtime

/** 启动程序由原生宿主固定。自选适配器在目标主机提前安装为 tanuki-acp。 */
enum class AgentProgram(val title: String, val argv: List<String>) {
    CODEX("Codex", listOf("codex-acp")),
    CLAUDE("Claude Code", listOf("claude-agent-acp")),
    GEMINI("Gemini CLI", listOf("gemini", "--acp")),
    OPENCODE("OpenCode", listOf("opencode", "acp")),
    CUSTOM("其他 ACP", listOf("tanuki-acp"))
}
