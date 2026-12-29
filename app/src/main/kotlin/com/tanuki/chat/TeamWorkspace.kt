// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.text.Normalizer
import java.util.Locale

internal enum class TeamRelation { OVERLAP, UNKNOWN, SEPARATE }

/**
 * scope 是宿主给出的冲突域，例如手机、SSH 主机指纹、电脑服务的主机号。不能用登录名或连接别名。
 * identity 是经宿主核实的工作区标识。verified 仅在宿主另已证实真实路径、挂载与别名边界时置真。
 * 光有配对、不同主机号、路径哈希或 pwd 不足以证明独立。两项证据均不能从界面参数取得。
 */
internal data class TeamWorkspace(
    val scope: String, val platform: String, val cwd: String,
    val identity: String = "", val verified: Boolean = false,
) {
    private val path by lazy(LazyThreadSafetyMode.NONE) { parse() }
    val valid get() = path != null
    override fun toString() = "TeamWorkspace(valid=$valid)"

    fun relation(other: TeamWorkspace): TeamRelation {
        val a = path ?: return TeamRelation.UNKNOWN
        val b = other.path ?: return TeamRelation.UNKNOWN
        if (identity.isNotBlank() && identity == other.identity) return TeamRelation.OVERLAP
        val proven = verified && other.verified && identity.isNotBlank() && other.identity.isNotBlank()
        val shared = scope == other.scope || a.network || b.network || !proven
        val common = minOf(a.parts.size, b.parts.size)
        if (shared && a.root == b.root &&
            (0 until common).all { a.parts[it] == b.parts[it] }) return TeamRelation.OVERLAP
        if (!proven || a.network || b.network || a.alias || b.alias) return TeamRelation.UNKNOWN
        if (scope == other.scope && a.root != b.root) return TeamRelation.UNKNOWN
        return TeamRelation.SEPARATE
    }

    private class Path(val root: String, val parts: List<String>, val network: Boolean, val alias: Boolean)

    // 全部按路径段比较，大小写与规范等价字符从严合并。不要在手机端对远端目录调用 File.canonicalPath。
    private fun parse(): Path? {
        if (scope.isBlank() || cwd.isBlank() || cwd.length > 4096 || cwd.any {
                it.isISOControl() || it.category == CharCategory.FORMAT || it == '\uFFFD'
            } || !Charsets.UTF_8.newEncoder().canEncode(cwd)) return null
        val windows = when (platform.lowercase(Locale.ROOT)) {
            "windows", "win32" -> true
            "android", "phone", "linux", "posix", "darwin" -> false
            "ssh" -> cwd.startsWith("\\\\") || drive.containsMatchIn(cwd)
            else -> return null
        }
        val value = Normalizer.normalize(cwd, Normalizer.Form.NFC).uppercase(Locale.ROOT)
        val path = if (windows) value.replace('\\', '/') else value
        val unc = windows && path.startsWith("//") && !path.startsWith("///")
        val prefix = when {
            unc -> "//"
            windows && drive.containsMatchIn(path) -> path.take(3)
            !windows && path.startsWith('/') && !path.startsWith("//") -> "/"
            else -> return null
        }
        val parts = path.drop(prefix.length).split('/').filter { it.isNotEmpty() }
        if (unc && parts.size < 2) return null
        for (s in parts) {
            if (s == "." || s == "..") return null
            if (windows && (s.endsWith(' ') || s.endsWith('.') || s.any { it in "<>:\"|?*" } ||
                    reserved.matches(s.substringBefore('.').trimEnd()))) return null
        }
        val root = if (unc) "//" + parts[0] + "/" + parts[1] else prefix
        return Path(root, if (unc) parts.drop(2) else parts, unc, windows && parts.any { '~' in it })
    }

    companion object {
        private val drive = Regex("""^[A-Za-z]:[\\/]""")
        private val reserved = Regex("""CON|AUX|PRN|NUL|CONIN[$]|CONOUT[$]|(?:COM|LPT)[0-9¹²³]""")
    }
}
