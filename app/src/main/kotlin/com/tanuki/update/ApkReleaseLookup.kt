package com.tanuki.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import org.json.JSONObject

internal data class ReleaseDocument(val text: String, val tag: String? = null)
internal class UpdateHttpError(val status: Int) : Exception("发布服务暂不可用（HTTP $status）")
internal class NoAppRelease : Exception("当前渠道暂未发布兼容版本")

/** 点击、回前台和定时任务等同一个进行中的请求。单个页面离开不会打断其他使用者。 */
internal class ApkRefresh(private val scope: CoroutineScope) {
    private var current: Deferred<ApkUpdateCheckState>? = null

    suspend fun run(block: suspend () -> ApkUpdateCheckState): ApkUpdateCheckState {
        val task = synchronized(this) {
            current?.takeUnless { it.isCompleted } ?: scope.async { block() }.also { current = it }
        }
        return task.await()
    }
}

/** 只处理发布元数据，不创建运行服务，不下载 APK。 */
internal object ApkReleaseLookup {
    private const val ROOT = "https://github.com/${AppUpdatePolicy.REPOSITORY}/releases"

    fun due(previous: ApkUpdateCheckState, now: Long, force: Boolean): Boolean {
        val interval = if (previous.status == UpdateCheckStatus.SUCCEEDED) 120_000L else 60_000L
        return force || previous.lastCheckedAt <= 0L || now - previous.lastCheckedAt !in 0 until interval
    }

    fun lookup(
        installed: AppInstallIdentity, sdk: Int, preview: Boolean, read: (String) -> ReleaseDocument
    ): AppUpdateAsset? {
        if (!preview) {
            val doc = try { read("$ROOT/latest/download/app-update.json") }
            catch (error: UpdateHttpError) { if (error.status == 404) throw NoAppRelease() else throw error }
            return AppReleaseManifest.selectDirect(JSONObject(doc.text), requireNotNull(doc.tag), installed, sdk)
        }
        // 发布流水线要求 patch 与 code 同向递增。按数值排正规发布，不被旧版说明里的链接干扰。
        val tags = AppReleaseManifest.releaseTags(read("$ROOT.atom").text)
            .sortedWith { a,b ->
                val lhs = a.removePrefix("v")
                val rhs = b.removePrefix("v")
                val x = BackgroundUpdateChecks.isValidVersion(lhs)
                val y = BackgroundUpdateChecks.isValidVersion(rhs)
                if (x && y) VersionOrder.compare(rhs,lhs) else y.compareTo(x)
            }
        var invalid = false
        for (tag in tags) {
            val doc = try { read("$ROOT/download/$tag/app-update.json") }
            catch (error: UpdateHttpError) { if (error.status == 404) continue else throw error }
            try {
                val json = JSONObject(doc.text)
                val asset = AppReleaseManifest.selectDirect(json,tag,installed,sdk)
                if (asset != null) return asset
                val packages = json.getJSONArray("packages")
                if ((0 until packages.length()).any { packages.getJSONObject(it).getString("packageName") == installed.packageName }) {
                    // 新发布无法验证时，旧版清单不能证明没有更新。
                    if (invalid) break
                    return null
                }
            } catch (_: Exception) { invalid = true }
        }
        if (invalid) error("更新清单与本机不匹配")
        throw NoAppRelease()
    }

    fun success(installed: AppInstallIdentity, candidate: AppUpdateAsset?, now: Long, previous: ApkUpdateCheckState) =
        ApkUpdateCheckState(
            status = UpdateCheckStatus.SUCCEEDED,
            installedVersion = installed.versionName,
            installedCode = installed.versionCode,
            latestVersion = candidate?.versionName ?: installed.versionName,
            latestCode = candidate?.versionCode ?: installed.versionCode,
            available = candidate != null, candidate = candidate, lastCheckedAt = now,
            notifiedVersion = previous.notifiedVersion
        )

    /** 磁盘中的版本号本身不能让红点亮起。复用下载地址前再次验证包名、签名和设备要求。 */
    fun restore(saved: ApkUpdateCheckState, installed: AppInstallIdentity, sdk: Int): ApkUpdateCheckState {
        val active = saved.candidate?.takeIf {
            it.versionCode == saved.latestCode && it.versionName == saved.latestVersion &&
                runCatching { AppUpdatePolicy.requireCompatible(it, installed, sdk) }.isSuccess
        }
        val fresh = saved.installedCode == installed.versionCode && saved.installedVersion == installed.versionName
        if (active == null && (saved.available || saved.candidate != null || !fresh)) {
            return ApkUpdateCheckState(installedVersion = installed.versionName, installedCode = installed.versionCode)
        }
        return saved.copy(installedVersion = installed.versionName, installedCode = installed.versionCode,
            available = active != null, candidate = active, lastCheckedAt = if (fresh) saved.lastCheckedAt else 0)
    }

    fun encode(asset: AppUpdateAsset) = JSONObject()
        .put("packageName",asset.packageName).put("versionName",asset.versionName)
        .put("versionCode",asset.versionCode).put("minSdk",asset.minSdk).put("assetName",asset.assetName)
        .put("sha256",asset.sha256).put("bytes",asset.bytes)
        .put("certificateSha256",asset.certificateSha256).put("url",asset.url)

    fun decode(value: JSONObject) = AppUpdateAsset(
        value.getString("packageName"),value.getString("versionName"),value.getLong("versionCode"),
        value.getInt("minSdk"),value.getString("assetName"),value.getString("sha256"),
        value.getLong("bytes"),value.getString("certificateSha256"),value.getString("url")
    )
}
