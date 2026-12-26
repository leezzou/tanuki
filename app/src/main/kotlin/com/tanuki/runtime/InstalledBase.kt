package com.tanuki.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal const val UBUNTU_REPAIR_NOTICE = "Ubuntu 安装记录无效，已保留原目录。请在组件维护中确认重新安装。"

/** 保留无版本文件的早期安装。损坏或重定向的版本记录不能回退成历史版本。 */
internal fun installedNodeIdentity(root: File, legacyVersion: () -> String): String? {
    if (!Files.isDirectory(root.parentFile.toPath(), NOFOLLOW_LINKS) ||
        !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) ||
        !Files.isDirectory(File(root, "bin").toPath(), NOFOLLOW_LINKS) ||
        !Files.isRegularFile(File(root, "bin/node").toPath(), NOFOLLOW_LINKS)) return null
    val marker = File(root, ".component-version")
    val version = when {
        Files.notExists(marker.toPath(), NOFOLLOW_LINKS) -> legacyVersion()
        Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) && marker.length() in 1..64 ->
            try { marker.readText().trim() } catch (_: java.io.IOException) { return null }
        else -> return null
    }
    return version.takeIf { it.matches(DshVersions.VERSION) }
}

/** 只在后台读取宿主已分配的组件目录。清单一次采样，旧文件与未完成安装都留在原处。 */
internal fun installedBaseInventory(ubuntu: File, node: File, legacyVersion: () -> String): ComponentInventory {
    require(ubuntu.parentFile == node.parentFile)
    val runtime = ubuntu.parentFile.toPath()
    if (!Files.isDirectory(runtime, NOFOLLOW_LINKS)) {
        val invalid = !Files.notExists(runtime, NOFOLLOW_LINKS)
        return ComponentInventory(incompleteUbuntu = invalid, incompleteNode = invalid)
    }
    val image = RuntimeCatalog.ubuntuFromMarker(installedUbuntuMarker(ubuntu))
    val nodeVersion = installedNodeIdentity(node, legacyVersion)
    fun brokenDirectory(dir: File) =
        !Files.notExists(dir.toPath(), NOFOLLOW_LINKS) && !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)
    val damaged = image == null && (brokenDirectory(ubuntu) ||
        !Files.notExists(File(ubuntu, ".base-verified").toPath(), NOFOLLOW_LINKS) ||
        hasComponentFiles(ubuntu) && pendingUbuntu(ubuntu) == null)
    return ComponentInventory(
        ubuntuInstalled = image != null, nodeInstalled = nodeVersion != null,
        ubuntuVersion = image?.version ?: "未安装", nodeVersion = nodeVersion ?: "未安装",
        incompleteUbuntu = damaged,
        incompleteNode = nodeVersion == null && (brokenDirectory(node) || hasComponentFiles(node)),
        npmMissing = nodeVersion != null && !npmLauncherReady(node),
    )
}

/** 初始化时还要考虑未结束的事务。完整性检查、npm 修复和仅缺组件是不同的状态。 */
internal fun ComponentInventory.baseEnvironment(recoveryPending: Boolean, unfinished: Boolean = false) = when {
    recoveryPending || npmMissing || incompleteNode || incompleteUbuntu -> EnvironmentState.REPAIR
    developmentReady -> EnvironmentState.READY
    unfinished -> EnvironmentState.REPAIR
    else -> EnvironmentState.ABSENT
}
