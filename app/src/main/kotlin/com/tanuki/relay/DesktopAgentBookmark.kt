package com.tanuki.relay

import java.util.Collections
import org.json.JSONArray
import org.json.JSONObject

/**
 * 仅保存本机创建的实例和发出前登记的随机消息号。外层必须保存在原配对的加密记录中。
 * model 是新建时的基线，不能用一次断线后的外部状态替换。既不记录消息，也不记录待批操作。
 */
internal class DesktopAgentBookmark private constructor(
    val pairingId: String, val pairingRevision: String, val agent: DesktopAgent,
    val key: String, val instance: String, val cwd: String, val mode: String,
    val model: String?, submissions: List<String>
) {
    val identity = DesktopAgentIdentity(agent,key,instance,cwd)
    val submissions: List<String> = Collections.unmodifiableList(submissions.toList())

    init {
        pairRequire(computer.matches(pairingId) && DesktopAgentPolicy.uuid.matches(pairingRevision) &&
            key.startsWith("${agent.id}/") && DesktopAgentPolicy.uuid.matches(key.substringAfter('/')) &&
            DesktopAgentPolicy.uuid.matches(instance) && DesktopAgentPolicy.validPath(cwd) &&
            DesktopAgentPolicy.allowedMode(agent,mode) && (model == null || DesktopAgentPolicy.modelId(model)) &&
            submissions.size <= LIMIT && submissions.all { DesktopAgentPolicy.uuid.matches(it) } &&
            submissions.toSet().size == submissions.size, INVALID)
    }

    fun toJson() = JSONObject().put("v",1).put("pairingId",pairingId).put("pairingRevision",pairingRevision)
        .put("agent",agent.id).put("key",key).put("instance",instance).put("cwd",cwd).put("mode",mode)
        .put("model",model ?: JSONObject.NULL).put("submissions",JSONArray(submissions))

    fun next(id: String) = DesktopAgentBookmark(pairingId,pairingRevision,agent,key,instance,cwd,mode,model,submissions + id)

    fun sameOwner(other: DesktopAgentBookmark) =
        pairingId == other.pairingId && pairingRevision == other.pairingRevision && agent == other.agent &&
        key == other.key && instance == other.instance && cwd == other.cwd && mode == other.mode && model == other.model

    fun requirePair(id: String, revision: String) {
        pairRequire(pairingId == id && pairingRevision == revision,"电脑配对已变化，不能恢复旧会话")
    }

    companion object {
        const val LIMIT = 250
        private const val INVALID = "本机会话记录不完整，无法确认归属"
        private val computer = Regex("desktop:[0-9a-f]{64}")

        fun created(id: String, revision: String, identity: DesktopAgentIdentity, mode: String, model: String?) =
            DesktopAgentBookmark(id,revision,identity.agent,identity.key,identity.instance,identity.cwd,mode,model,emptyList())

        fun fromJson(obj: JSONObject): DesktopAgentBookmark = try {
            obj.fields("v","pairingId","pairingRevision","agent","key","instance","cwd","mode","model","submissions")
            require(obj.length() == 10 && obj.number("v") == 1L && obj.has("model"))
            val receipts = obj.getJSONArray("submissions")
            require(receipts.length() <= LIMIT)
            DesktopAgentBookmark(obj.text("pairingId"),obj.text("pairingRevision"),
                DesktopAgent.entries.single { it.id == obj.opt("agent") },obj.text("key"),obj.text("instance"),
                obj.text("cwd"),obj.text("mode"),if (obj.isNull("model")) null else obj.text("model"),
                (0 until receipts.length()).map { receipts.get(it) as String })
        } catch (_: Exception) {
            throw PairProblem(INVALID)
        }
    }
}
