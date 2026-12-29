// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import org.json.JSONObject

private val cliVersion = Regex("""[0-9]{1,12}\.[0-9]{1,12}\.[0-9]{1,12}""")
internal fun JSONObject.privateVersion(key: String): String = literal(key,64,true).also {
    validHost(it.isEmpty() || cliVersion.matches(it))
}

/** 电脑独立批准并安装。手机只展示结构化进度，不接收脚本、安装源或程序路径。 */
internal data class DesktopInstall(
    val id: String, val agent: String, val action: String, val state: String, val version: String,
    val previous: String, val created: Long, val updated: Long, val elapsed: Long, val code: String,
) {
    val active get() = state in progress
    fun frame(): DesktopFrame = mapOf(
        "jobId" to id,"agentId" to agent,"action" to action,"state" to state,"version" to version,
        "previousVersion" to previous,"createdAt" to created,"updatedAt" to updated,
        "elapsedMs" to elapsed,"code" to code,
    )
    override fun toString() = "DesktopInstall(state=$state)"

    companion object {
        private val progress = setOf("pending","installing","verifying","activating")
        private val states = progress + setOf("ready","denied","cancelled","expired","failed")
        fun parse(value: JSONObject, program: String): DesktopInstall = with(value) {
            val id = atom("jobId")
            val action = atom("action")
            val state = atom("state")
            validHost(hostIdPattern.matches(id) && atom("agentId") == program &&
                action in setOf("install","update") && state in states)
            DesktopInstall(id,program,action,state,privateVersion("version"),privateVersion("previousVersion"),
                number("createdAt"),number("updatedAt"),number("elapsedMs"),atom("code",true))
        }
    }
}

internal fun JSONObject.canInstall(device: HostCredential): Boolean {
    if ("install" !in device.permissions) return false
    val values = optJSONArray("capabilities") ?: return false
    return (0 until values.length()).any { values.opt(it) == "install" }
}
