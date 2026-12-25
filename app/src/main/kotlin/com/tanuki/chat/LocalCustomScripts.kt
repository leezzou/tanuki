package com.tanuki.chat

import android.os.SystemClock
import android.util.AtomicFile
import com.tanuki.agents.ProjectFiles
import com.tanuki.agents.ProjectRules
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.KeyValueStore
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.RuntimeWorkspace
import com.tanuki.runtime.WorkspaceTicket
import com.tanuki.runtime.WorkspaceUse
import java.io.File
import java.util.Base64

/** 独立于账号、聊天、项目和 Linux 文件系统。解密失败不得被当作首次使用而恢复 PATH。 */
private class LocalScriptFile(private val file: File) : KeyValueStore {
    private val atomic = AtomicFile(file)
    fun exists() = file.exists() || File(file.path + ".bak").exists() || File(file.path + ".new").exists()

    override fun getString(key: String): String? {
        if (!exists()) return null
        return atomic.openRead().use {
            check(it.channel.size() in 1..196608L)
            it.readBytes().decodeToString(throwOnInvalidSequence = true)
        }
    }

    override fun putString(key: String, value: String) {
        val stream = atomic.startWrite()
        try {
            stream.write(value.toByteArray())
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (failure: Throwable) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    override fun remove(key: String) = error("移除时需要记录已停用")
    override fun clear() = error("移除时需要记录已停用")
}

internal fun localCustomCli(runtime: RuntimeManager, window: () -> Long, active: () -> Boolean): CustomCli {
    val file = LocalScriptFile(File(runtime.context.noBackupFilesDir, "douya-custom-cli.v1"))
    val vault = AndroidKeystoreVault(file, "douya.custom-cli.v1")
    return CustomCli(vault, file::exists, LocalScriptSource { runtime.backends.current.workspace },
        { runtime.backends.workspaceGeneration.value to window() }, SystemClock::elapsedRealtime, active)
}

/** 只在本机界面读取可见项目。每次重新固定目录链，不向脚本授予工具权限或原始描述符。 */
internal class LocalScriptSource(private val selected: () -> RuntimeWorkspace) : CustomScriptSource {
    private class Pin(val parent: Int, val name: ByteArray, val fd: Int)

    override fun projects(): List<String> {
        val access = WorkspaceTicket(selected, WorkspaceUse.TOOL_READ)
        access.checkAccess()
        return access.workspace.projects().also { access.checkAccess() }
    }

    private fun <T> pinned(project: String, segments: List<String>, run: (Int, String) -> T): T {
        require(ProjectRules.visible(project) && segments.all(ProjectRules::visible))
        val access = WorkspaceTicket(selected, WorkspaceUse.TOOL_READ)
        access.checkAccess()
        val workspaces = access.workspace.projectsRoot()
        check(workspaces.name == "workspaces" && workspaces.isAbsolute)
        val chain = mutableListOf<Pin>()
        try {
            val base = workspaces.parentFile!!.absolutePath.toByteArray()
            var fd = ProjectFiles.base(base)
            check(fd >= 0)
            chain.add(Pin(-1, base, fd))
            for (part in listOf(workspaces.name, project) + segments) {
                val name = part.toByteArray()
                val next = ProjectFiles.child(fd, name, false)
                check(next >= 0)
                chain.add(Pin(fd, name, next))
                fd = next
            }
            val signature = chain.joinToString("/") { checkNotNull(ProjectFiles.identity(it.fd)).joinToString(":") }
            val result = run(fd, signature)
            check(chain.all { ProjectFiles.matches(it.parent, it.name, it.fd) })
            access.checkAccess()
            return result
        } finally {
            chain.asReversed().forEach { ProjectFiles.release(it.fd) }
        }
    }

    override fun read(project: String, path: String): CustomScriptFile {
        val parts = path.split('/')
        require(ProjectRules.visible(parts.last()) && CustomScript.kind(parts.last()) != null)
        return pinned(project, parts.dropLast(1)) { fd, chain ->
            val data = checkNotNull(ProjectFiles.userScriptRead(fd, parts.last().toByteArray()))
            check(data.size in 49..65584)
            val stamp = Base64.getEncoder().encodeToString(data.copyOfRange(0, 48))
            CustomScriptFile("$chain/$stamp", data.copyOfRange(48, data.size))
        }
    }

    override fun list(project: String, path: String): Map<String, Any?> {
        val parts = if (path.isEmpty()) emptyList() else path.split('/')
        return pinned(project, parts) { fd, _ ->
            val rows = mutableListOf<Pair<String, Boolean>>()
            val data = checkNotNull(ProjectFiles.userScriptList(fd))
            var offset = 1
            while (offset < data.size) {
                val folder = data[offset++].toInt() == 1
                val start = offset
                while (offset < data.size && data[offset].toInt() != 0) offset++
                check(offset < data.size)
                val name = data.decodeToString(start, offset++)
                if (ProjectRules.visible(name) && if (folder) parts.size < 11 else CustomScript.kind(name) != null)
                    rows += name to folder
            }
            val items = rows.sortedWith(compareByDescending<Pair<String, Boolean>> { it.second }.thenBy { it.first })
            mapOf("entries" to items.map { mapOf("name" to it.first, "folder" to it.second) },
                "truncated" to (data[0].toInt() != 0))
        }
    }
}
