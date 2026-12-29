package com.tanuki.chat

import android.system.Os
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlinx.coroutines.sync.withLock

/** 与受管 CLI 启动器独立计算同一 HOME。目录必须由本次创建且为空，不查阅既有账号或设置。 */
internal class BrowserLoopbackHome(private val runtime: RuntimeManager) {
    private var owned: File? = null
    private var sign: Pair<Long,Long>? = null
    private fun identity(file: File) = Os.lstat(file.absolutePath).let { it.st_dev to it.st_ino }

    suspend fun create(route: ChannelBinding, syntheticAccount: Boolean = false) = runtime.mutation.withLock {
        runtime.backends.changes.commit {
            check(owned == null && !route.direct && !route.plan)
            check(route.account == syntheticAccount && route.hosted == syntheticAccount)
            if (syntheticAccount) {
                check(route.agent == AgentProgram.CODEX || route.agent == AgentProgram.CLAUDE)
                check(validDeepSeekId(route.id) && route.model == "deepseek-flash")
            }
            val parent = File(runtime.paths.home,".local/share/douya-cli/profiles")
            check(parent.canonicalFile == parent && (parent.isDirectory || parent.mkdir()))
            val config = route.config()
            val revision = config.getString("profileRevision")
            val model = config.getString("model")
            check(revision == route.revision + "|" + model && !config.has("sessionId") && !config.has("history"))
            val provider = when (route.agent) {
                AgentProgram.CLAUDE -> "anthropic"
                AgentProgram.GEMINI -> "google"
                AgentProgram.CODEX, AgentProgram.OPENCODE -> "openai"
                else -> error("未授权该助手")
            }
            val input = """["${route.agent.name}","$provider","managed","$revision","$model"]"""
            val hash = MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
            val dir = File(parent,hash)
            check(dir.mkdir())
            owned = dir
            sign = identity(dir)
            Os.chmod(dir.absolutePath,448)
            check(dir.list()?.isEmpty() == true)
        }
    }

    fun verify() {
        val dir = checkNotNull(owned)
        check(dir.canonicalFile == dir && Files.isDirectory(dir.toPath(),NOFOLLOW_LINKS) && sign == identity(dir))
        check(dir.list()?.isNotEmpty() == true)
    }

    suspend fun close() = runtime.mutation.withLock {
        val dir = owned ?: return@withLock
        runtime.backends.changes.commit {
            check(!runtime.hasLiveChild && runtime.localAgentCount == 0)
            check(dir.canonicalFile == dir && sign == identity(dir))
            removeDirectory(dir)
            owned = null
        }
    }

    companion object {
        fun removeDirectory(dir: File) {
            val root = dir.toPath()
            check(Files.isDirectory(root,NOFOLLOW_LINKS))
            Files.walkFileTree(root,object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(folder: Path, error: IOException?): FileVisitResult {
                    check(error == null)
                    Files.delete(folder)
                    return FileVisitResult.CONTINUE
                }
            })
            check(Files.notExists(root,NOFOLLOW_LINKS))
        }
    }
}
