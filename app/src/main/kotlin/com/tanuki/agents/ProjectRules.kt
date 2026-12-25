package com.tanuki.agents

import org.json.JSONObject

/** 唯一可送给授权界面的快照。写入使用同一份字符串，批准后不再访问传入的 JSON。 */
internal data class ProjectRequest(
    val project: String,
    val method: String,
    val path: String,
    val text: String?,
    val bytes: Int,
    val expectedVersion: String? = null,
)

internal object ProjectRules {
    const val LIMIT = 16 * 1024
    private const val DEPTH = 12
    fun visible(name: String) = com.tanuki.storage.WorkspaceProjectName.visible(name)

    /** 文本保留真实换行和制表符，拦截二进制、双向控制和不可见的格式指令。 */
    fun textAllowed(text: String): Boolean {
        if (text.length > LIMIT) return false
        val bytes = text.toByteArray()
        if (bytes.size > LIMIT || bytes.toString(Charsets.UTF_8) != text) return false
        var index = 0
        while (index < text.length) {
            val point = Character.codePointAt(text, index)
            if (Character.getType(point) == Character.FORMAT.toInt()) return false
            if (Character.isISOControl(point) && point != '\n'.code && point != '\t'.code &&
                !(point == '\r'.code && text.getOrNull(index + 1) == '\n')) return false
            index += Character.charCount(point)
        }
        return true
    }

    fun parse(name: String, method: String, params: JSONObject, project: String): ProjectRequest? {
        val fields = when {
            name == "workspace_write" && method == "propose_edit" -> 3
            name == "workspace_write" && method == "create" -> 2
            name == "workspace_read" && method in setOf("list", "read") -> 1
            else -> return null
        }
        if (!visible(project) || params.length() != fields) return null
        val path = params.opt("path") as? String ?: return null
        if (path.isEmpty()) {
            if (method != "list") return null
        } else {
            if (path.length > DEPTH * 151) return null
            val parts = path.split('/')
            if (parts.size > DEPTH || !parts.all(::visible)) return null
        }
        val text = if (fields > 1) {
            val value = params.opt("text") as? String ?: return null
            if (!textAllowed(value)) return null
            value
        } else null
        val expected = if (method == "propose_edit") {
            val token = params.opt("expectedVersion") as? String ?: return null
            if (token.length != 32 || token.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            token
        } else null
        return ProjectRequest(project, method, path, text, text?.toByteArray()?.size ?: 0, expected)
    }
}
