// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.download.Downloader
import com.tanuki.update.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 显式启用的公开附件回归。只取固定的历史样本，验证后立即清理，不交给系统安装器。 */
class PublicUpdateDeliveryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun mark(stage: String) = instrumentation.sendStatus(
        1, Bundle().apply { putString("delivery", stage) }
    )

    @Test fun pauseResumeAndVerifyPublishedArchive() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" &&
            args.getString("publicApk") == "v0.1.69")
        val app = instrumentation.targetContext.applicationContext as TanukiApp
        check(app.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        check(!app.runtime.hasLiveChild && !app.appUpdates.hasActiveOperation)
        val name = "Tanuki-0.1.69-workspacecheck-arm64-release.apk"
        val asset = AppUpdateAsset(
            "com.tanuki.modern.workspacecheck", "0.1.69", 76L, 26, name,
            "cf2f193c5fd7a1c5fd2d2141aaf605270a9450230c4f2dcdf735cebabb4b80b3", 54291519L,
            "371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f",
            "https://github.com/${AppUpdatePolicy.REPOSITORY}/releases/download/v0.1.69/$name"
        )
        // 兼容性比较对象为历史测试样本，不替换也不伪装设备当前的安装身份。
        val prior = AppInstallIdentity(asset.packageName, "0.1.68", 75L, 26, setOf(asset.certificateSha256))
        AppUpdatePolicy.requireCompatible(asset, prior, Build.VERSION.SDK_INT)
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "download-check-").toFile()
        val target = File(dir, name)
        try {
            check(dir.usableSpace > 3L * asset.bytes)
            runBlocking(Dispatchers.IO) {
                withTimeout(240_000) {
                    val start = SystemClock.elapsedRealtime()
                    var pausedAt = 0L
                    var offset = 0L
                    val download = async {
                        val current = currentCoroutineContext().job
                        ApkTransfer.fetch(asset, target) { done, total ->
                            check(total == asset.bytes)
                            if (done >= 1536L * 1024L && offset == 0L) {
                                offset = done
                                pausedAt = SystemClock.elapsedRealtime()
                                current.cancel()
                            }
                        }
                    }
                    try {
                        download.await()
                        error("下载未按要求暂停")
                    } catch (_: CancellationException) {
                        currentCoroutineContext().ensureActive()
                    }
                    val stoppedAt = SystemClock.elapsedRealtime()
                    check(offset > 0 && !target.exists())
                    val retained = ApkTransfer.retained(asset, target)
                    mark("paused bytes=$offset retained=$retained startMs=${pausedAt-start} stopMs=${stoppedAt-pausedAt}")
                    // 如果服务器不提供可靠的强校验标识，安全重下仍不能计作通过续传。
                    check(retained == offset)
                    var position = retained
                    var first = true
                    val file = ApkTransfer.fetch(asset, target) { done, total ->
                        check(total == asset.bytes && done in position..total)
                        if (first) check(done == retained)
                        first = false
                        position = done
                    }
                    check(!first && position == asset.bytes && file.canonicalFile == target.canonicalFile)
                    check(file.length() == asset.bytes && Downloader.hash(file) == asset.sha256)
                    val info = checkNotNull(app.packageManager.getPackageArchiveInfo(file.absolutePath, signatureFlags()))
                    AppUpdatePolicy.requireArchive(asset, prior, identity(info), Build.VERSION.SDK_INT)
                    mark("verified bytes=$position resumeMs=${SystemClock.elapsedRealtime()-stoppedAt}")
                }
            }
        } catch (failure: Exception) {
            // 临时重定向地址和供应商原文都不进入诊断。
            val line = failure.stackTrace.firstOrNull { it.fileName == "PublicUpdateDeliveryTest.kt" }?.lineNumber
            error("公开更新包回归失败 ${ApkTransferIssue.from(failure).name} ${line ?: 0}")
        } finally {
            check(dir.deleteRecursively())
            mark("removed")
        }
    }
}
