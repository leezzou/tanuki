package com.tanuki.runtime

import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val CHECK_TIMEOUT_MS = 6_000

/** 检查只等 SSH 主机公钥响应。传输层在认证前拒绝未知公钥，指纹不交给表单或信任库。 */
internal fun interface ComputerHandshake {
    suspend fun probe(config: RemoteHostConfig, stage: (RemoteConnectionStage) -> Unit)
}

internal val directHandshake = ComputerHandshake { config, stage ->
    JschSshTransport(timeoutMs = CHECK_TIMEOUT_MS).probeHostKey(config, stage)
}

internal enum class ComputerCheckResult(val message: String) {
    CHECKING("正在检查 SSH，不发送登录信息…"),
    RESPONDED("SSH 已响应。尚未登录，连接时仍需核对电脑身份。"),
    ADDRESS("找不到这台电脑。请核对主机名，或改用电脑的 IP 地址。"),
    NETWORK("网络无法到达电脑。请检查网络和局域网访问权限。"),
    REFUSED("电脑未接受连接。请开启远程登录（SSH），并核对端口。"),
    TIMEOUT("检查超时。请确认电脑在线，已开启远程登录（SSH），并核对端口。"),
    NO_SSH("未能完成 SSH 握手。请确认已开启远程登录，填写的是 SSH 端口。");

    val failed get() = this != CHECKING && this != RESPONDED
}

// 同一目标连续两次可能得到相同结果。界面只接受与本次状态对象对应的点击。
internal class ComputerCheckState(val busy: Boolean = false, val result: ComputerCheckResult? = null)

/** 表单独享一次拨号，不经过远程主机控制器，不读取登录表单或改变已有连接。 */
internal class ComputerConnectionCheck(
    private val scope: CoroutineScope,
    private val handshake: ComputerHandshake = directHandshake,
    private val timeoutMs: Long = CHECK_TIMEOUT_MS.toLong()
) {
    private val progress = MutableStateFlow(ComputerCheckState())
    val state = progress.asStateFlow()
    private var active: Job? = null
    private var dial: SshPendingDial? = null

    @Synchronized fun start(target: ComputerTarget): Boolean {
        if (active != null || !scope.isActive) return false
        // 粘贴的 SSH 地址也可能包含用户名。仅把已解析的主机和单个端口交给探测。
        val endpoint = RemoteHostConfig(host = target.host, sshPort = target.port, sshOnly = true)
        val pending = SshPendingDial()
        val request = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            // 超时只等待结果，不等待阻塞中的解析器或套接字自行返回。
            val reader = async(Dispatchers.IO + pending) {
                pending.ensureOpen()
                inspect(endpoint)
            }
            try {
                val outcome = withTimeoutOrNull(timeoutMs) { reader.await() } ?: ComputerCheckResult.TIMEOUT
                synchronized(this@ComputerConnectionCheck) {
                    if (isActive && dial === pending) progress.value = ComputerCheckState(true, outcome)
                }
            } finally {
                pending.cancel()
                reader.cancel()
            }
        }
        dial = pending
        active = request
        progress.value = ComputerCheckState(true, ComputerCheckResult.CHECKING)
        request.invokeOnCompletion { failure ->
            synchronized(this) {
                if (active === request) {
                    active = null
                    dial = null
                    progress.value = ComputerCheckState(result = progress.value.result.takeIf { failure == null })
                }
            }
        }
        request.start()
        return true
    }

    @Synchronized fun clear() {
        // 立即撤下旧提示，等本次工作者退出后再接受下一次点击。
        progress.value = ComputerCheckState(busy = active != null)
        dial?.cancel()
        active?.cancel()
    }

    private suspend fun inspect(config: RemoteHostConfig): ComputerCheckResult {
        var stage = RemoteConnectionStage.TCP
        return try {
            handshake.probe(config) { stage = it }
            ComputerCheckResult.RESPONDED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // 只使用分类。不展示原始对端数据，也不把握手失败误报成用户认证失败。
            when (RemoteConnectionErrors.from(error, stage).kind) {
                RemoteFailureKind.NETWORK -> ComputerCheckResult.NETWORK
                RemoteFailureKind.TIMEOUT -> ComputerCheckResult.TIMEOUT
                RemoteFailureKind.TCP -> if (generateSequence<Throwable>(error) { it.cause }.take(8)
                    .any { it is UnknownHostException }) ComputerCheckResult.ADDRESS else ComputerCheckResult.REFUSED
                else -> ComputerCheckResult.NO_SSH
            }
        }
    }
}
