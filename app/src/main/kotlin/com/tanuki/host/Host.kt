package com.tanuki.host

import android.content.Context
import com.tanuki.runtime.AgentAccess
import com.tanuki.runtime.AgentSetupRequest
import com.tanuki.runtime.RemoteHostController
import com.tanuki.runtime.AgentPipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.AgentUpgrade
import com.tanuki.runtime.RemoteHostStatus
import com.tanuki.runtime.RemotePhase
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone

/** 每个实例绑定一台设备的一次连接。执行请求没有可供调用方随意改写的主机字段。 */
internal interface Host {
    val key: HostKey
    val kind: String
    val name: String
    fun connected(): Boolean
    fun selected(): Boolean
}

/** 手机上的运行环境和 SSH 都以管道托管 CLI。电脑服务由远端托管，使用带回执的消息协议。 */
internal interface PipeHost : Host {
    suspend fun inventory(online: Boolean, only: AgentProgram?): AgentPipe
    suspend fun prepare(program: AgentProgram, install: Boolean): AgentPipe
    suspend fun upgrade(program: AgentProgram, version: AgentUpgrade): AgentPipe
    suspend fun launch(program: AgentProgram): AgentPipe
}

/** 沿用本机租约与 SSH 固定白名单命令。电脑本地账号和手机渠道分开处理。 */
internal abstract class BoundHost : PipeHost {
    protected suspend fun admitted(open: suspend () -> AgentPipe): AgentPipe {
        check(connected() && selected()) { "执行设备已变化，请重新选择" }
        val pipe = open()
        if (connected()) return pipe
        runCatching { pipe.close() }
        error("设备已断开")
    }
}

internal class AndroidHost(private val runtime: RuntimeManager) : BoundHost() {
    override val key = HostKey.Phone
    override val kind = "phone"
    override val name = "本机"
    override fun connected() = true
    override fun selected() = runtime.state.value.remote.usingPhone
    override suspend fun inventory(online: Boolean, only: AgentProgram?) =
        admitted { runtime.openAgentInventory(null, online, only) }
    override suspend fun prepare(program: AgentProgram, install: Boolean) =
        admitted { runtime.openAgentSetup(program, install, null) }
    override suspend fun upgrade(program: AgentProgram, version: AgentUpgrade) =
        admitted { runtime.openAgentUpdate(program, version, null) }
    override suspend fun launch(program: AgentProgram) = admitted { runtime.openProgram(program, null) }
}

internal fun RemoteHostStatus.hostKeyOrNull(): HostKey? = when {
    usingPhone -> HostKey.Phone
    sshConnected && agentConnectionId != null && agentScope.isNotBlank() && fingerprint.isNotBlank() ->
        HostKey.ssh(agentConnectionId, agentScope, fingerprint)
    else -> null
}

internal class SshHost(
    private val context: Context,
    private val remote: RemoteHostController,
    private val access: AgentAccess,
    private val status: RemoteHostStatus,
) : BoundHost() {
    override val key = checkNotNull(status.hostKeyOrNull()).also { require(it != HostKey.Phone) }
    override val kind = if (status.phase == RemotePhase.SSH_ONLY) "ssh" else "dsh"
    override val name get() = remote.connectionLabel(status)
    fun matches(profile: com.tanuki.runtime.RemoteHostProfile) =
        profile.id == remote.profileFor(status) && profile.config.sshOnly == (kind == "ssh") &&
            profile.config.cookieScope() == status.agentScope
    private val id = checkNotNull(key.connectionId)
    override fun connected() = remote.keeps(status)
    override fun selected() = connected() && remote.ui.value.status.hostKeyOrNull() == key

    // 先建立具体主机上的互斥关系。排队后再次确认页面仍在原连接，不能误触另一台机器的安装器。
    private suspend fun command(install: Boolean?, load: () -> AgentSetupRequest): AgentPipe {
        val request = withContext(Dispatchers.IO) { load() }
        return access.open(id, request.program, install) {
            admitted { remote.openAgentSetup(request, id) }
        }
    }

    override suspend fun inventory(online: Boolean, only: AgentProgram?) =
        command(false) { AgentSetupRequest.inventory(context, online, only) }
    override suspend fun prepare(program: AgentProgram, install: Boolean) =
        command(install) { AgentSetupRequest.load(context, program, install) }
    override suspend fun upgrade(program: AgentProgram, version: AgentUpgrade): AgentPipe {
        val request = withContext(Dispatchers.IO) { AgentSetupRequest.update(context, program, version) }
        return access.update(id, program) { admitted { remote.openAgentSetup(request, id) } }
    }
    override suspend fun launch(program: AgentProgram) = command(null) { AgentSetupRequest.launch(context, program) }
}
