package com.tanuki.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

internal fun installedIdentity(app: Context): AppInstallIdentity = identity(app.packageManager.getPackageInfo(app.packageName, signatureFlags()))
@Suppress("DEPRECATION")
internal fun signatureFlags(): Int = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
@Suppress("DEPRECATION")
internal fun identity(info: PackageInfo): AppInstallIdentity {
    val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
    val signers = signatures.orEmpty().map { signature ->
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
    }.toSet()
    return AppInstallIdentity(info.packageName, info.versionName.orEmpty(),
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong(),
        info.applicationInfo?.minSdkVersion ?: error("APK 缺少 Android 兼容信息"), signers)
}
