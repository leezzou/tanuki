package com.tanuki.agents

import java.io.Closeable
import java.io.File
import java.util.UUID

internal fun recoveryToken() = UUID.randomUUID().toString().replace("-","")

/** 仅原生宿主使用。此类没有按客户路径打开、覆盖、删除或重放残留文件的接口。 */
internal class RecoveryFiles private constructor(
    private val directory: ByteArray, private val base: Int, private val projects: Int
) : Closeable {
    companion object {
        private val workspaces = "workspaces".toByteArray()
        private val outputName = Regex("""恢复副本-[0-9a-f]{32}\.txt""")

        fun open(trusted: File, workspace: File): RecoveryFiles? {
            if (!trusted.isAbsolute || workspace != File(trusted,"workspaces")) return null
            val directory = trusted.absolutePath.toByteArray()
            val base = ProjectFiles.base(directory)
            if (base < 0) return null
            val projects = ProjectFiles.child(base,workspaces,false)
            if (projects < 0) {
                ProjectFiles.release(base)
                return null
            }
            return RecoveryFiles(directory,base,projects)
        }
    }

    override fun close() {
        ProjectFiles.release(projects)
        ProjectFiles.release(base)
    }

    private fun current() = ProjectFiles.matches(-1,directory,base) &&
        ProjectFiles.matches(base,workspaces,projects)

    class Candidates(val names: List<String>, val truncated: Boolean)

    fun candidates(): Candidates? {
        val data = ProjectFiles.candidates(base) ?: return null
        if (data.isEmpty() || (data.size - 1) % 32 != 0 || !current()) return null
        val names = (1 until data.size step 32).map {
            "douya-project-" + String(data,it,32,Charsets.US_ASCII)
        }
        return Candidates(names,data[0] != 0.toByte())
    }

    private class Part(val identity: List<Long>, val stamp: List<Long>, val body: ByteArray) {
        val fingerprint = (identity + stamp).joinToString(":") + ":" + recoveryDigest(body)
    }

    private fun part(name: ByteArray, receipt: Boolean, fd: Int): Part? {
        val identity = ProjectFiles.identity(fd)?.toList() ?: return null
        val stamp = ProjectFiles.stamp(fd) ?: return null
        val data = ProjectFiles.read(fd) ?: return null
        if (!stamp.contentEquals(ProjectFiles.stamp(fd)) ||
            !ProjectFiles.residualMatches(base,name,receipt,fd)) return null
        return Part(identity,stamp.toList(),data)
    }

    // 只有已通过本机密钥认证且与当前私有文件匹配的目录名才允许在此核验。
    // 不读旧路径上的正文；用户移动项目后仍可另存，但不能再把记录归属到同名新项目。
    private fun sameParents(origin: RecoveryJournal.Origin): Boolean {
        val chain = mutableListOf<Pair<ByteArray,Int>>()
        val ids = mutableListOf<Long>()
        var parent = projects
        try {
            for (part in listOf(origin.project) + origin.path.split('/').dropLast(1)) {
                val name = part.toByteArray()
                val fd = ProjectFiles.child(parent,name,false)
                if (fd < 0) return false
                chain.add(name to fd)
                ids.addAll(ProjectFiles.identity(fd)?.toList() ?: return false)
                parent = fd
            }
            if (ids.joinToString(":") != origin.parents) return false
            parent = projects
            for ((name,fd) in chain) {
                if (!ProjectFiles.matches(parent,name,fd)) return false
                parent = fd
            }
            return true
        } finally {
            for ((_,fd) in chain) ProjectFiles.release(fd)
        }
    }

    /** 对话和页面状态都不保存副本内容，用户另存前会重新打开并核验所有身份。 */
    class Item(
        val fingerprint: String, val origin: RecoveryJournal.Origin?,
        val modifiedMs: Long, val body: ByteArray, val text: String
    )

    fun inspect(key: String, journal: RecoveryJournal): Item? {
        if (!current()) return null
        val roots = (ProjectFiles.identity(base)?.toList() ?: return null) +
            (ProjectFiles.identity(projects)?.toList() ?: return null)
        val name = key.toByteArray()
        val fd = ProjectFiles.residual(base,name,false)
        if (fd < 0) return null
        try {
            val body = part(name,false,fd) ?: return null
            val text = body.body.toString(Charsets.UTF_8)
            if (!ProjectRules.textAllowed(text) || !text.toByteArray().contentEquals(body.body)) return null
            val record = ProjectFiles.residual(base,name,true)
            if (record < -1) return null
            try {
                val proof = if (record < 0) null else (part(name,true,record) ?: return null)
                val origin = journal.classify(key,roots,body.identity,body.body,proof?.body)?.takeIf(::sameParents)
                if (!current() || !ProjectFiles.residualMatches(base,name,false,fd) ||
                    body.stamp != ProjectFiles.stamp(fd)?.toList()) return null
                if (record >= 0 && (!ProjectFiles.residualMatches(base,name,true,record) ||
                    proof?.stamp != ProjectFiles.stamp(record)?.toList())) return null
                val stamp = listOf(roots.joinToString(":"),body.fingerprint,proof?.fingerprint,origin?.kind)
                return Item(stamp.joinToString("|"),origin,
                    body.stamp[1] * 1000 + body.stamp[2] / 1_000_000,body.body,text)
            } finally {
                if (record >= 0) ProjectFiles.release(record)
            }
        } finally {
            ProjectFiles.release(fd)
        }
    }

    fun available(name: String) = outputName.matches(name) && current() && ProjectRules.visible(name) &&
        ProjectFiles.absent(projects,name.toByteArray())

    /** 新建的副本固定在工作区根目录，绝不回写旧路径。只有本次独占创建的暂存才可在 finally 释放。 */
    fun copy(
        key: String, expected: String, output: String, journal: RecoveryJournal,
        active: () -> Boolean, changed: () -> Unit
    ): String {
        if (!active() || !available(output)) return "changed"
        val item = inspect(key,journal)?.takeIf { it.fingerprint == expected } ?: return "changed"
        val name = ("douya-project-" + recoveryToken()).toByteArray()
        val draft = ProjectFiles.stage(base,name,item.body)
        if (draft < 0) return "unavailable"
        val leaf = output.toByteArray()
        try {
            if (!available(output) || inspect(key,journal)?.fingerprint != expected || !active()) return "changed"
            val issue = projectCreateError({
                ProjectFiles.publish(base,name,projects,leaf,draft)
            },changed) {
                current() && ProjectFiles.matches(projects,leaf,draft) &&
                    ProjectFiles.read(draft)?.contentEquals(item.body) == true &&
                    ProjectFiles.matches(projects,leaf,draft) && current()
            }
            return when (issue) {
                null -> "saved"
                "create_failed" -> if (available(output)) "unavailable" else "changed"
                else -> "uncertain"
            }
        } finally {
            ProjectFiles.discard(base,name,draft)
        }
    }
}
