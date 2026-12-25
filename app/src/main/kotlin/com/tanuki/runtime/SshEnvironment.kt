package com.tanuki.runtime

/**
 * SSH 非交互会话不会保证加载登录配置。优先保留已配置的绝对目录，再补 Homebrew 和用户安装目录。
 * 只使用 shell 内建操作，不读取配置文件、不枚举版本目录，也不从工作区或空路径查找可执行文件。
 */
internal fun sshSearchPath(program: AgentProgram? = null): String {
    val managed = program?.bin("\$HOME")
    // 已明确安装到豆芽目录的程序仍先取自己的版本，其他软件优先使用 SSH 原有的 PATH。
    val preferred = managed?.let { "$it:" }.orEmpty()
    return $$"""
        _douya_path=
        _douya_left="${PATH-}:"
        while [ -n "$_douya_left" ]; do
            _douya_dir="${_douya_left%%:*}"
            _douya_left="${_douya_left#*:}"
            case "$_douya_dir" in /*) _douya_path="$_douya_path$_douya_dir:" ;; esac
        done
        PATH="${_douya_path}/opt/homebrew/bin:/usr/local/bin"
        case "${HOME-}" in
            *:*) ;;
            /*) PATH="$${preferred}$PATH:$HOME/.local/bin" ;;
        esac
        unset _douya_path _douya_left _douya_dir
        export PATH
    """.trimIndent()
}
