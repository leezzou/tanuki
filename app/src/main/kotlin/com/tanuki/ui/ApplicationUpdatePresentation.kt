package com.tanuki.ui

import com.tanuki.ui.design.TanukiStatusTone
import com.tanuki.update.ApkReleaseLookup
import com.tanuki.update.ApkUpdateCheckState
import com.tanuki.update.ApkTransferMeter
import java.util.Locale
import com.tanuki.update.AppUpdatePhase
import com.tanuki.update.AppUpdateState
import com.tanuki.update.UpdateCheckStatus

internal data class ApkProgress(val fraction: Float, val amount: String, val detail: String)
internal data class AppVersionStatus(val label: String, val tone: TanukiStatusTone)

/** 主体只说用户需要知道的结论，安装约束和原始检查信息留在可展开的详情里。 */
internal object ApplicationUpdatePresentation {
    const val summary = "只会安装同一来源的更高版本，下载后会校验完整性"
    const val details = "仅接收本项目同包名、同签名且版本更高的 APK；下载后校验大小和 SHA-256，安装前再次核对。Android 安装器会继续校验签名并等待你的确认。"
    const val dataNotice = "覆盖更新保留已安装的 Ubuntu、Node.js、DSH 和项目。不要卸载旧应用，也不要清除数据；正式签名与开发签名不能相互覆盖。"

    private fun bytes(value: Long): String = when {
        value >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", value / (1024.0 * 1024))
        value >= 1024L -> String.format(Locale.ROOT, "%.1f KiB", value / 1024.0)
        else -> "$value B"
    }

    /** 只显示真实字节进度。刚连接、暂停、恢复或网络停顿时隐藏上一段速度和估算时间。 */
    fun progress(state: AppUpdateState, now: Long): ApkProgress? {
        val active = state.phase == AppUpdatePhase.DOWNLOADING
        if (!active && state.phase != AppUpdatePhase.CANCELLED && state.phase != AppUpdatePhase.FAILED) return null
        if (state.total <= 0 || (!active && state.received <= 0)) return null
        val done = state.received.coerceIn(0, state.total)
        val remaining = state.total - done
        val amount = "${(100.0 * done / state.total).toInt()}% · ${bytes(done)} / ${bytes(state.total)}"
        val detail = when {
            remaining == 0L -> if (active) "正在核对文件" else "文件已下载，仍需校验"
            !active -> "已保留进度，剩余 ${bytes(remaining)}"
            else -> buildString {
                append("剩余 ${bytes(remaining)}")
                val last = state.lastByteAt.takeIf { it > 0 } ?: state.startedAt
                if (now - last >= ApkTransferMeter.STALE_MS) append(" · 等待网络响应")
                else if (state.bytesPerSecond > 0 && state.lastByteAt > 0) {
                    append(" · ${bytes(state.bytesPerSecond)}/s")
                    val seconds = (remaining - 1) / state.bytesPerSecond + 1
                    if (seconds <= 3_600) append(if (seconds < 60) " · 约 $seconds 秒" else " · 约 ${(seconds + 59) / 60} 分钟")
                }
            }
        }
        return ApkProgress(state.byteFraction, amount, detail)
    }

    fun checkError(background: ApkUpdateCheckState): String = ApkReleaseLookup.displayError(background.lastError)

    fun resolve(transfer: AppUpdateState, catalog: ApkUpdateCheckState): AppUpdateState {
        if (transfer.busy || (transfer.phase != AppUpdatePhase.IDLE && transfer.candidate == catalog.candidate)) return transfer
        catalog.candidate?.let { return AppUpdateState(AppUpdatePhase.AVAILABLE, candidate = it) }
        return when {
            catalog.checking -> AppUpdateState(AppUpdatePhase.CHECKING)
            catalog.status == UpdateCheckStatus.FAILED -> AppUpdateState(message = checkError(catalog))
            catalog.noRelease -> AppUpdateState(AppUpdatePhase.NO_RELEASE)
            catalog.status == UpdateCheckStatus.SUCCEEDED -> AppUpdateState(AppUpdatePhase.CURRENT)
            else -> AppUpdateState()
        }
    }

    fun status(state: AppUpdateState, background: ApkUpdateCheckState): AppVersionStatus = when {
        state.phase == AppUpdatePhase.READY -> AppVersionStatus("待安装", TanukiStatusTone.Success)
        state.phase == AppUpdatePhase.DOWNLOADING -> AppVersionStatus("下载中", TanukiStatusTone.Info)
        state.phase == AppUpdatePhase.VERIFYING -> AppVersionStatus("校验中", TanukiStatusTone.Info)
        state.phase == AppUpdatePhase.CANCELLED && state.candidate != null -> AppVersionStatus(
            if (state.received > 0 && state.received == state.total) "待校验" else "已暂停", TanukiStatusTone.Neutral)
        state.phase == AppUpdatePhase.FAILED && state.candidate != null -> AppVersionStatus("更新未完成", TanukiStatusTone.Warning)
        state.phase == AppUpdatePhase.CHECKING -> AppVersionStatus("正在检查", TanukiStatusTone.Info)
        state.phase == AppUpdatePhase.CURRENT -> AppVersionStatus("已是最新", TanukiStatusTone.Success)
        state.candidate != null || background.available -> AppVersionStatus("有新版本", TanukiStatusTone.Info)
        state.phase == AppUpdatePhase.NO_RELEASE -> AppVersionStatus("暂无可用更新", TanukiStatusTone.Neutral)
        state.phase == AppUpdatePhase.FAILED -> AppVersionStatus("检查未完成", TanukiStatusTone.Warning)
        background.status == UpdateCheckStatus.SUCCEEDED -> AppVersionStatus("已是最新", TanukiStatusTone.Success)
        background.status == UpdateCheckStatus.CHECKING -> AppVersionStatus("正在检查", TanukiStatusTone.Info)
        background.status == UpdateCheckStatus.FAILED -> AppVersionStatus("检查未完成", TanukiStatusTone.Warning)
        else -> AppVersionStatus("尚未检查", TanukiStatusTone.Neutral)
    }

    fun message(state: AppUpdateState): String = when (state.phase) {
        AppUpdatePhase.IDLE -> "检查是否有新版本。"
        AppUpdatePhase.CHECKING -> "正在检查新版本…"
        AppUpdatePhase.CURRENT -> "你正在使用最新版本。"
        AppUpdatePhase.NO_RELEASE -> "暂时没有可用更新，稍后再来看看。"
        AppUpdatePhase.AVAILABLE -> "发现新版本，可以下载更新。"
        AppUpdatePhase.DOWNLOADING -> "正在下载更新…"
        AppUpdatePhase.VERIFYING -> "正在校验下载文件…"
        AppUpdatePhase.READY -> "更新已准备好，点击安装继续。"
        AppUpdatePhase.FAILED -> "更新没有完成，请稍后重试，或展开详情查看原因。"
        AppUpdatePhase.CANCELLED -> "下载已暂停。"
    }
}
