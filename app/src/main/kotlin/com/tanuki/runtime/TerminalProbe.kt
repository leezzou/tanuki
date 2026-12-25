package com.tanuki.runtime

/** 只在用户执行诊断时创建临时 PTY。检查双向收发和两次窗口调整，不启动交互 Shell 或读取用户配置。 */
internal object TerminalProbe {
    private val code = """
        import fcntl, os, select, struct, termios, tty
        master, slave = os.openpty()
        try:
            if not os.isatty(slave) or not os.access('/bin/bash',os.X_OK):
                raise RuntimeError('pty')
            tty.setraw(slave)
            for size in ((23,79,0,0),(31,93,0,0)):
                request = struct.pack('HHHH',*size)
                fcntl.ioctl(master,termios.TIOCSWINSZ,request)
                actual = fcntl.ioctl(slave,termios.TIOCGWINSZ,bytes(8))
                if actual != request:
                    raise RuntimeError('resize')
            for source, target in ((slave,master),(master,slave)):
                if os.write(source,b'k') != 1 or not select.select([target],[],[],2)[0] or os.read(target,1) != b'k':
                    raise RuntimeError('io')
        finally:
            os.close(slave)
            os.close(master)
        print('TANUKI_ENGINE_OK')
    """.trimIndent()
    val args = listOf("/usr/bin/python3","-I","-B","-u","-c",code)
    fun matches(command: GuestCommand) = command.kind == CommandKind.PROBE && command.args == args
}
