package com.tanuki.agents

import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.KeyValueStore
import com.tanuki.runtime.SecretVault
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal fun recoveryDigest(data: ByteArray): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data))

/** 归属信息只在用户明确提交修改时产生。记录不包含源码、对话、授权令牌或可执行指令。 */
internal class RecoveryJournal(factory: (KeyValueStore) -> SecretVault) {
    companion object {
        val device by lazy { RecoveryJournal { AndroidKeystoreVault(it,"douya.recovery.v1") } }
        private val pattern = Regex("douya-project-[0-9a-f]{32}")
    }

    // 只借用现有密钥管理。密文由固定目录描述符写入，不进入账号或普通偏好设置。
    private class Buffer : KeyValueStore {
        var encrypted: String? = null
        override fun getString(key: String) = encrypted
        override fun putString(key: String, value: String) { encrypted = value }
        override fun remove(key: String) { clear() }
        override fun clear() { encrypted = null }
    }
    private val buffer = Buffer()
    private val vault by lazy { factory(buffer) }

    private fun fingerprint(identity: List<Long>, bytes: ByteArray): String {
        require(identity.size == 2)
        return identity.joinToString(":") + ":" + recoveryDigest(bytes)
    }

    private fun location(project: String, path: String) = ProjectRules.parse(
        "workspace_read","read",JSONObject().put("path",path),project
    ) != null

    @Synchronized fun seal(
        name: String, original: ProjectRevision, draft: List<Long>, replacement: ByteArray
    ): ByteArray {
        require(pattern.matches(name) && location(original.project,original.path))
        require(original.identity.size == 4 + original.path.count { it == '/' })
        require(original.identity.all { it.size == 2 } && original.identity.last() != draft)
        val record = JSONObject().put("v",1).put("name",name)
            .put("project",original.project).put("path",original.path)
            .put("root",original.identity.take(2).flatten().joinToString(":"))
            .put("parents",original.identity.drop(2).dropLast(1).flatten().joinToString(":"))
            .put("before",fingerprint(original.identity.last(),original.text.toByteArray()))
            .put("after",fingerprint(draft,replacement)).toString()
        try {
            vault.put("entry",record)
            check(vault.get("entry") == record)
            return checkNotNull(buffer.encrypted).toByteArray().also { require(it.size in 1..ProjectRules.LIMIT) }
        } finally {
            buffer.clear()
        }
    }

    class Origin(val kind: String, val project: String, val path: String, val parents: String)

    /** 加密记录只作为说明，不提供路径权限。密钥失效、未知版本和调包均不得猜测原位置。 */
    @Synchronized fun classify(
        name: String, root: List<Long>, identity: List<Long>, body: ByteArray, receipt: ByteArray?
    ): Origin? {
        if (receipt == null || receipt.size !in 1..ProjectRules.LIMIT || !pattern.matches(name)) return null
        return try {
            buffer.encrypted = receipt.toString(Charsets.UTF_8)
            val row = JSONObject(vault.get("entry") ?: return null)
            if (row.opt("v") != 1 || row.opt("name") != name ||
                row.opt("root") != root.joinToString(":")) return null
            val project = row.getString("project")
            val path = row.getString("path")
            if (!location(project,path)) return null
            val kind = when (fingerprint(identity,body)) {
                row.opt("before") -> "original"
                row.opt("after") -> "staged"
                else -> return null
            }
            Origin(kind,project,path,row.getString("parents"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            buffer.clear()
        }
    }
}
