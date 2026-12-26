package com.tanuki.runtime

import com.jcraft.jsch.JSchAlgoNegoFailException
import com.jcraft.jsch.JSchSessionDisconnectException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 远程连接的分阶段进度。
 *
 * SSH 认证后按模式检查环境、准备托管服务或直接建立转发。
 * UI 只按这个顺序展示，失败时停在对应阶段，避免把“连接失败”混成一句话。
 */
enum class RemoteConnectionStage(val label: String, val order: Int) {
    TCP("TCP 连接", 0),
    SSH_HANDSHAKE("SSH 握手", 1),
    AUTHENTICATION("用户认证", 2),
    MANAGED_CHECK("检查 Node.js 和 npm", 3),
    MANAGED_RESOLVE("检查 DSH 最新版", 4),
    MANAGED_INSTALL("安装 DSH", 5),
    MANAGED_START("启动托管 DSH", 6),
    PORT_FORWARD("端口转发", 7),
    DSH_PROBE("DSH 探测", 8),
    COMPLETE("完成", 9);

    companion object {
        /** 测试连接需要展示的五个阶段；完成态单独展示。 */
        val testStages: List<RemoteConnectionStage> = listOf(TCP, SSH_HANDSHAKE, AUTHENTICATION, PORT_FORWARD, DSH_PROBE)
        private val sshStages = testStages.takeWhile { it.order <= AUTHENTICATION.order }

        fun forMode(sshOnly: Boolean, checkLatest: Boolean = false) = when {
            sshOnly -> sshStages
            checkLatest -> sshStages + MANAGED_CHECK
            else -> testStages
        }
    }
}

/** 失败分类；用于决定 UI 是否提供重试，以及提示用户先修正哪一类输入。 */
enum class RemoteFailureKind {
    VALIDATION,
    RELAY,
    TCP,
    TIMEOUT,
    SSH_HANDSHAKE,
    AUTHENTICATION,
    HOST_KEY,
    PORT_FORWARD,
    DSH_PROBE,
    NETWORK,
    UNKNOWN
}

/**
 * 可直接展示的失败信息：阶段 + 中文原因 + 下一步建议。
 *
 * 这里只使用固定的中文文案和经过审核的领域异常消息，不回显底层异常文本，
 * 避免把密码、私钥或 token 带进错误提示。
 */
data class RemoteFailureInfo(
    val stage: RemoteConnectionStage?,
    val kind: RemoteFailureKind,
    val reason: String,
    val suggestion: String,
    val retryable: Boolean = true,
    val changedKey: HostKeyReview? = null,
    /** 仅在中继明确拒绝原配对时提供更换入口，不能据提示文案推断。 */
    val canReplaceRelayLink: Boolean = false
) {
    val stageLabel: String get() = stage?.label ?: "连接"

    val message: String get() = "$reason；$suggestion"
}

/** 仅指向本次直连失败和当时的旧信任记录，不包含用户名或登录凭据。 */
class HostKeyReview internal constructor(
    internal val receipt: Long,
    internal val saved: RemoteHostStorage.StoredFingerprint,
    internal val address: String,
    internal val observed: String
) {
    internal val previous: String get() = saved.value
}

/**
 * 配对失败的中文原因与下一步。
 *
 * 中继错误码先按 [RelayFailureKind] 分流，再给用户一个可以立即执行的动作；
 * 这里只使用固定文案，不回显 token、配对链接或原始对端数据。
 */
object RemotePairingGuidance {
    /** 一条配对失败建议；[reason] 说明发生了什么，[suggestion] 说明下一步做什么。 */
    data class Advice(val reason: String, val suggestion: String)

    fun of(kind: RelayFailureKind): Advice = when (kind) {
        RelayFailureKind.EXPIRED -> Advice(
            reason = "配对链接已过期：中继已不保留这次配对",
            suggestion = "回到电脑上重新生成配对链接，再把新链接复制到手机；旧链接不能继续使用"
        )
        RelayFailureKind.ROOM_NOT_FOUND -> Advice(
            reason = "中继上找不到这个配对房间",
            suggestion = "确认链接来自电脑上正在运行的那次配对；中继重启或链接失效时，请在电脑上重新生成链接"
        )
        RelayFailureKind.HOST_OFFLINE -> Advice(
            reason = "电脑端当前不在线，中继无法把它和手机接起来",
            suggestion = "确认电脑已开机，SSH 和中继连接程序仍在运行。电脑刚重启时请重新生成链接"
        )
        RelayFailureKind.PIN_MISMATCH -> Advice(
            reason = "中继证书指纹与配对链接不一致，已拒绝连接",
            suggestion = "先不要继续连接：重新从电脑复制最新配对链接；若仍不一致，可能有人在替换中继，请核对电脑上显示的中继证书指纹"
        )
        RelayFailureKind.NETWORK, RelayFailureKind.IO -> Advice(
            reason = "中继端口不可达：手机没能和链接里的中继地址建立连接",
            suggestion = "确认手机当前网络能访问该地址和端口（可切换 Wi-Fi/移动网络重试），并确认中继服务在运行；地址或端口变化后需重新生成链接"
        )
        RelayFailureKind.TLS -> Advice(
            reason = "中继 TLS 握手失败，无法确认中继身份",
            suggestion = "确认中继证书仍有效、手机系统时间正确；使用自签名中继时必须使用带证书指纹的新配对链接"
        )
        RelayFailureKind.AUTH -> Advice(
            reason = "中继拒绝了配对密钥",
            suggestion = "链接里的配对密钥已失效或不属于该房间；请在电脑上重新生成配对链接后重试"
        )
        RelayFailureKind.ROOM_BUSY -> Advice(
            reason = "该配对房间已有另一个客户端在使用",
            suggestion = "先在另一台手机上断开，或等当前连接结束后重试；必要时在电脑上重新生成链接"
        )
        RelayFailureKind.PROTOCOL -> Advice(
            reason = "中继协议不兼容，连接已停止",
            suggestion = "确认手机和电脑上的连接组件版本匹配；更新后再试，仍失败请保留错误阶段信息反馈"
        )
    }
}

/** 把底层异常映射成阶段化中文提示；纯函数，便于 JVM 回归。 */
object RemoteConnectionErrors {
    fun validation(problem: String): RemoteFailureInfo = RemoteFailureInfo(
        stage = null,
        kind = RemoteFailureKind.VALIDATION,
        reason = problem,
        suggestion = "请按上方提示修改后再试"
    )

    fun from(error: Throwable, stage: RemoteConnectionStage?): RemoteFailureInfo {
        // 主机密钥变化优先于普通 SSH 错误：必须明确拒绝，且不提供“直接重试”。
        if (error is RemoteHostKeyChangedException) {
            return RemoteFailureInfo(
                stage = RemoteConnectionStage.SSH_HANDSHAKE,
                kind = RemoteFailureKind.HOST_KEY,
                reason = "远程主机密钥已变化：与已保存记录不一致，已拒绝连接",
                suggestion = "可能是电脑重装，也可能有人冒充电脑。请在电脑上核对新指纹，无法确认变更原因时请停止连接。",
                retryable = false
            )
        }
        if (error is RemoteRelayException) {
            val advice = RemotePairingGuidance.of(error.kind)
            return RemoteFailureInfo(
                stage = RemoteConnectionStage.TCP,
                kind = RemoteFailureKind.RELAY,
                reason = advice.reason,
                suggestion = advice.suggestion,
                retryable = error.retryable,
                canReplaceRelayLink = when (error.kind) {
                    RelayFailureKind.EXPIRED, RelayFailureKind.ROOM_NOT_FOUND, RelayFailureKind.AUTH -> true
                    else -> false
                }
            )
        }
        if (error is RemoteHostFailure) {
            val message = error.message.orEmpty()
            if (message.startsWith("托管 DSH")) {
                return RemoteFailureInfo(
                    stage = stage?.takeIf { it in RemoteConnectionStage.MANAGED_CHECK..RemoteConnectionStage.MANAGED_START }
                        ?: RemoteConnectionStage.DSH_PROBE,
                    kind = RemoteFailureKind.DSH_PROBE,
                    reason = message,
                    suggestion = "需要 DSH 时请在电脑的 SSH 终端检查对应命令。只使用其他助手可改选「仅 SSH」"
                )
            }
            if (message.contains("DSH")) {
                return RemoteFailureInfo(
                    stage = RemoteConnectionStage.DSH_PROBE,
                    kind = RemoteFailureKind.DSH_PROBE,
                    reason = message,
                    suggestion = "SSH 已连接。只用其他助手可改选「仅 SSH」。使用 DSH 请核对电脑的服务端口或选「托管 DSH」"
                )
            }
            if (message.contains("主机密钥交换")) {
                return RemoteFailureInfo(
                    stage = RemoteConnectionStage.SSH_HANDSHAKE,
                    kind = RemoteFailureKind.SSH_HANDSHAKE,
                    reason = message,
                    suggestion = "核对 SSH 端口与电脑上的主机密钥，支持 Ed25519、RSA-SHA2 和 ECDSA"
                )
            }
            if (message.contains("中继")) {
                return RemoteFailureInfo(
                    stage = RemoteConnectionStage.TCP,
                    kind = RemoteFailureKind.RELAY,
                    reason = message,
                    suggestion = "确认中继地址可达、配对链接未过期；必要时重新生成配对链接"
                )
            }
            if (message.contains("凭据") || message.contains("Cookie") || message.contains("信任记录") ||
                message.contains("隧道端口")
            ) {
                // 这些是收尾/本机存储问题，不应误报成 TCP 或 SSH 阶段失败。
                return RemoteFailureInfo(
                    stage = null,
                    kind = RemoteFailureKind.UNKNOWN,
                    reason = message,
                    suggestion = "请重试；若持续失败，重启应用后重新配置，仍失败请保留错误阶段信息反馈"
                )
            }
            return forStage(stage, message)
        }

        // JSch 会包装连接错误。限制遍历深度和匹配文本，原始异常只用于分类，绝不显示或记录。
        val causes = generateSequence(error) { it.cause }.take(8).toList()
        val text = causes.joinToString(" ") { it.message.orEmpty().take(512) }.lowercase()
        val disconnect = causes.filterIsInstance<JSchSessionDisconnectException>().firstOrNull()?.reasonCode
        return when {
            causes.any { it is SshIdentityFailure } -> privateKeyFailure()
            causes.any { it is UnknownHostException } || text.contains("unknownhost") -> RemoteFailureInfo(
                stage = RemoteConnectionStage.TCP,
                kind = RemoteFailureKind.TCP,
                reason = "无法解析主机地址",
                suggestion = "检查主机名拼写，或改用 IP 地址；局域网连接请确认手机和电脑在同一 Wi-Fi/热点"
            )
            causes.any { it is SocketTimeoutException } || text.contains("timeout") ||
                text.contains("timed out") || text.contains("etimedout") -> {
                val current = stage ?: RemoteConnectionStage.TCP
                RemoteFailureInfo(
                    stage = current,
                    kind = RemoteFailureKind.TIMEOUT,
                    reason = "${current.label}超时",
                    suggestion = when (current) {
                        RemoteConnectionStage.TCP -> "核对电脑地址与 SSH 端口，检查防火墙。同一 Wi-Fi 下请确认未开启设备隔离"
                        RemoteConnectionStage.SSH_HANDSHAKE -> "端口已连通，请确认它提供 SSH 服务，检查防火墙和电脑上的 sshd"
                        RemoteConnectionStage.AUTHENTICATION -> "电脑未及时完成认证，请核对 SSH 用户名及登录方式"
                        else -> forStage(current, "").suggestion
                    }
                )
            }
            causes.any { it is NoRouteToHostException } || text.contains("enetunreach") ||
                text.contains("ehostunreach") || text.contains("network is unreachable") -> RemoteFailureInfo(
                stage = RemoteConnectionStage.TCP,
                kind = RemoteFailureKind.NETWORK,
                reason = "当前网络无法到达这台电脑",
                suggestion = "局域网地址需要手机和电脑在同一网络。跨网请改用双方可访问的中继"
            )
            causes.any { it is SocketException } && (text.contains("eacces") || text.contains("eperm")) ->
                RemoteFailureInfo(
                    stage = RemoteConnectionStage.TCP,
                    kind = RemoteFailureKind.NETWORK,
                    reason = "系统拒绝了网络连接",
                    suggestion = "检查豆芽的联网和局域网访问权限，以及 VPN 或防火墙规则"
                )
            causes.any { it is ConnectException } || text.contains("connection refused") ||
                text.contains("econnrefused") -> RemoteFailureInfo(
                stage = RemoteConnectionStage.TCP,
                kind = RemoteFailureKind.TCP,
                reason = "目标端口拒绝连接",
                suggestion = "在电脑开启远程登录或 SSH 服务（sshd），确认 SSH 端口。不要填写 DSH 或网页端口"
            )
            causes.any { it is JSchAlgoNegoFailException } || disconnect == 3 ||
                text.contains("algorithm negotiation") -> RemoteFailureInfo(
                stage = RemoteConnectionStage.SSH_HANDSHAKE,
                kind = RemoteFailureKind.SSH_HANDSHAKE,
                reason = "手机与电脑没有共同的 SSH 算法",
                suggestion = "检查电脑的 SSH 服务版本和配置。主机密钥支持 Ed25519、RSA-SHA2 和 ECDSA"
            )
            text.contains("privatekey") || text.contains("invalid key") || text.contains("passphrase") ->
                privateKeyFailure()
            text.contains("auth fail") || text.contains("auth cancel") || text.contains("userauth") ||
                text.contains("permission denied") || disconnect == 14 -> RemoteFailureInfo(
                stage = RemoteConnectionStage.AUTHENTICATION,
                kind = RemoteFailureKind.AUTHENTICATION,
                reason = "SSH 用户认证失败",
                suggestion = when {
                    text.contains("methods 'publickey'") -> "电脑要求公钥认证。核对 SSH 用户名，选择与电脑已登记公钥对应的私钥"
                    text.contains("methods 'password'") -> "电脑要求密码认证。请使用电脑的 SSH 用户名和登录密码"
                    else -> "请核对用户名和电脑登录密码，或选择与电脑已登记公钥对应的私钥"
                }
            )
            text.contains("hostkey") || text.contains("host key") -> RemoteFailureInfo(
                stage = RemoteConnectionStage.SSH_HANDSHAKE,
                kind = RemoteFailureKind.SSH_HANDSHAKE,
                reason = "远程主机密钥校验失败，已拒绝连接",
                suggestion = "确认远程 sshd 主机密钥正常；不要通过关闭校验来绕过，请先核对指纹"
            )
            text.contains("forward") || text.contains("direct-tcpip") -> RemoteFailureInfo(
                stage = RemoteConnectionStage.PORT_FORWARD,
                kind = RemoteFailureKind.PORT_FORWARD,
                reason = "SSH 已认证，但远程端口转发失败",
                suggestion = "确认远程 DSH 正在监听 127.0.0.1:<远程 DSH 端口>，且 sshd 未禁用 AllowTcpForwarding"
            )
            stage == RemoteConnectionStage.SSH_HANDSHAKE &&
                (causes.any { it is java.io.IOException } || disconnect != null ||
                    text.contains("connection is closed") || text.contains("invalid server") ||
                    text.contains("invalid ssh") || text.contains("identification string")) -> RemoteFailureInfo(
                stage = stage,
                kind = RemoteFailureKind.SSH_HANDSHAKE,
                reason = "端口已连通，SSH 握手中断",
                suggestion = "核对电脑的 SSH 端口，通常是 22。使用中继时也需开启电脑的 SSH 服务"
            )
            error is java.io.IOException -> forStage(stage, "网络连接中断")
            else -> forStage(stage, "连接未完成")
        }
    }

    private fun privateKeyFailure() = RemoteFailureInfo(
        stage = RemoteConnectionStage.AUTHENTICATION,
        kind = RemoteFailureKind.AUTHENTICATION,
        reason = "无法读取或解锁 SSH 私钥",
        suggestion = "选择完整的 OpenSSH 或 PEM 私钥文件。加密私钥请填写它的口令，不要选择 .pub 公钥"
    )

    private fun forStage(stage: RemoteConnectionStage?, reason: String): RemoteFailureInfo {
        val actual = stage ?: RemoteConnectionStage.TCP
        val kind = when (actual) {
            RemoteConnectionStage.TCP -> RemoteFailureKind.TCP
            RemoteConnectionStage.SSH_HANDSHAKE -> RemoteFailureKind.SSH_HANDSHAKE
            RemoteConnectionStage.AUTHENTICATION -> RemoteFailureKind.AUTHENTICATION
            RemoteConnectionStage.PORT_FORWARD -> RemoteFailureKind.PORT_FORWARD
            RemoteConnectionStage.MANAGED_CHECK, RemoteConnectionStage.MANAGED_RESOLVE,
            RemoteConnectionStage.MANAGED_INSTALL, RemoteConnectionStage.MANAGED_START,
            RemoteConnectionStage.DSH_PROBE -> RemoteFailureKind.DSH_PROBE
            RemoteConnectionStage.COMPLETE -> RemoteFailureKind.UNKNOWN
        }
        val suggestion = when (actual) {
            RemoteConnectionStage.TCP ->
                "确认主机地址、SSH 端口和网络可达；局域网连接确认手机与电脑在同一网络，防火墙已放行"
            RemoteConnectionStage.SSH_HANDSHAKE ->
                "确认对端端口运行的是 sshd，且主机密钥算法受支持；可先在电脑上执行 ssh -p <端口> <用户>@<主机> 验证"
            RemoteConnectionStage.AUTHENTICATION ->
                "核对用户名与密码/私钥；确认远程账号允许 SSH 登录，对应的公钥已加入 authorized_keys"
            RemoteConnectionStage.PORT_FORWARD ->
                "确认远程 DSH 监听 127.0.0.1:<远程 DSH 端口>，且 sshd 允许 TCP 转发"
            RemoteConnectionStage.MANAGED_CHECK, RemoteConnectionStage.MANAGED_RESOLVE,
            RemoteConnectionStage.MANAGED_INSTALL, RemoteConnectionStage.MANAGED_START ->
                "检查电脑的 Node.js、npm、可用空间及到 npm 官方仓库的网络后重试"
            RemoteConnectionStage.DSH_PROBE ->
                "确认远程 DSH 已启动并监听配置的端口；必要时在远程主机查看 DSH 日志"
            RemoteConnectionStage.COMPLETE ->
                "连接已建立但收尾失败，请重试；若持续失败请返回上一步检查配置"
        }
        return RemoteFailureInfo(actual, kind, reason, suggestion)
    }
}
