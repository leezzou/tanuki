package com.tanuki.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

/** 只用合成的 HOME、PATH 和占位文件验证命令解析，不读取开发机的 Node、密钥或用户启动脚本。 */
class SshEnvironmentTest {
    @Test fun 非交互路径保留已配置优先级且补全固定安装目录() {
        val root = Files.createTempDirectory("douya-ssh-").toFile()
        try {
            val home = File(root, "home with spaces").apply { mkdir() }
            val user = File(root, "chosen")
            val brew = File(root, "apple")
            val intel = File(root, "intel")
            val local = File(home, ".local/bin")
            val managed = File(requireNotNull(AgentProgram.GEMINI.bin(home.path)))
            fun executable(dir: File, name: String = "node"): File {
                dir.mkdirs()
                return File(dir, name).apply { writeText("#!/bin/sh\nexit 5\n"); check(setExecutable(true)) }
            }
            executable(root)
            executable(File(root, "relative"))
            executable(home, ".profile")
            // 只替换两条已知固定前缀，以便没有 Homebrew 的 Linux 测试机获得相同结论。
            fun resolve(path: String, program: AgentProgram? = null, userHome: String = home.path): String {
                val setup = sshSearchPath(program)
                    .replace("/opt/homebrew/bin", brew.path)
                    .replace("/usr/local/bin", intel.path)
                val target = if (program == null) "node" else "gemini"
                val process = ProcessBuilder("/bin/sh", "-c", "$setup && { command -v $target || :; }")
                    .directory(root)
                    .apply {
                        environment().clear()
                        environment()["HOME"] = userHome
                        environment()["PATH"] = path
                    }.start()
                val output = process.inputStream.bufferedReader().readText().trim()
                assertEquals(0, process.waitFor())
                return output
            }
            assertEquals("", resolve(":.::relative:"))
            assertEquals(executable(local).path, resolve(""))
            assertEquals("", resolve("", userHome = "relative"))
            assertEquals("", resolve("", userHome = home.path + ":" + root.path))
            assertEquals(executable(intel).path, resolve("/usr/bin-not-present"))
            assertEquals(executable(brew).path, resolve(""))
            assertEquals(executable(user).path, resolve(":relative:${user.path}:."))
            executable(user, "gemini")
            assertEquals(executable(managed, "gemini").path, resolve(user.path, AgentProgram.GEMINI))
        } finally {
            root.deleteRecursively()
        }
    }
}
