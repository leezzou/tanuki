// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 只在主线程使用。窗口失焦后，即使再次回到同一地址，也必须重新确认。 */
internal class DesktopRoutePage(private val foreground: () -> Boolean) {
    private var visit = Any()

    fun leave() { visit = Any() }

    fun capture(): () -> Boolean {
        val start = visit
        val active = foreground()
        return { active && start === visit && foreground() }
    }
}

/** 地址簿只保存用户勾选过的数字私网端点，绝不用于后台重试或自动切换。 */
internal const val MAX_SAVED_ROUTES = 2

internal interface DesktopRouteVault {
    fun savedRoutes(device: HostCredential): List<String>
    suspend fun rememberAndReplace(expected: HostCredential, address: DesktopAddress)
    suspend fun forgetRoute(expected: HostCredential, address: DesktopAddress)
}

// 对齐自研电脑端的可保存网段。回环只用于用户已有的本机隧道，不能记作跨网地址。
internal val DesktopAddress.canRemember: Boolean
    get() {
        val bytes = NumericHost.parse(address).address
        val first = bytes[0].toInt() and 255
        if (bytes.size == 16) return first == 0xfc || first == 0xfd
        val second = bytes[1].toInt() and 255
        return first == 10 || first == 172 && second in 16..31 ||
            first == 192 && second == 168 || first == 100 && second in 64..127
    }

internal val DesktopAddress.canCheck: Boolean
    get() = canRemember || address == "127.0.0.1" || address == "::1"

internal fun DesktopAddress.matchesEndpoint(text: String): Boolean {
    val other = DesktopAddress.parse(text)
    return port == other.port && NumericHost.parse(address) == NumericHost.parse(other.address)
}

// 仅解析本机加密快照的可选字段。旧档、损坏或含重复项的地址簿不得影响配对本身。
internal fun readDesktopRoutes(record: JSONObject): List<String> {
    val array = record.optJSONArray("savedRoutes") ?: return emptyList()
    if (array.length() !in 1..MAX_SAVED_ROUTES) return emptyList()
    val kept = mutableListOf<String>()
    for (i in 0 until array.length()) {
        val text = array.opt(i) as? String ?: return emptyList()
        val route = try { DesktopAddress.parse(text) } catch (_: HostFailure) { return emptyList() }
        if (!route.canRemember || kept.any(route::matchesEndpoint)) return emptyList()
        kept += route.text
    }
    return Collections.unmodifiableList(kept)
}

internal class DesktopRouteCheck(val verifiedMs: Long? = null, val problem: String = "") {
    override fun toString() = "DesktopRouteCheck"
}

/** 单次已授权的只读核验。无发现、配对、任务订阅或降级重试，不更新主连接状态。 */
internal suspend fun HostWire.checkDesktopRoute(target: HostCredential): DesktopRouteCheck {
    val started = System.nanoTime()
    return try {
        val info = withTimeoutOrNull(6_000) { request(target, HostCall("host.info")) }
            ?: throw HostFailure("offline")
        target.checkInfo(info)
        DesktopRouteCheck(verifiedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        val message = when ((error as? HostFailure)?.code) {
            "offline" -> "连不上这个地址。请核对电脑端窗口、监听地址和两端的组网连接。"
            "identity" -> "证书核验失败。请核对原电脑的主机指纹和两端时间。"
            "forbidden" -> "这台手机的授权未通过。请在电脑端检查已配对手机。"
            "stale" -> "工作区、助手或权限与原配对不符。请按原设置启动电脑端。"
            "busy", "capacity", "unavailable" -> "电脑端暂时无法响应，请稍后再检查。"
            else -> "无法核对电脑端响应，请检查两端版本和地址。"
        }
        DesktopRouteCheck(problem = message)
    }
}
