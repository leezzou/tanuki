package com.tanuki.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.operationActive

/** 文件页始终保留运行时抽屉的宿主。入口归属随任务切换，离场不缓存旧任务或回调。 */
internal class FileOperationOverlay(snapshot: Snapshot, val render: @Composable (Modifier) -> Unit) {
    val ownsTransfers = fileProgressHost(snapshot, false) == FileProgressHost.RUNTIME
    // 历史失败仍可与文件传输共用抽屉，但失败本身只在顶部显示，不给空入口预留高度。
    val active = snapshot.operationActive
}

internal val LocalFileOperationOverlay = compositionLocalOf<FileOperationOverlay?> { null }

internal enum class FileProgressHost { NONE, FILE_TRANSFER, RUNTIME }

internal fun fileProgressHost(snapshot: Snapshot, hasTransfers: Boolean): FileProgressHost = when {
    snapshot.operationActive || operationFailure(snapshot) != null -> FileProgressHost.RUNTIME
    hasTransfers -> FileProgressHost.FILE_TRANSFER
    else -> FileProgressHost.NONE
}

internal const val FILE_INSTALL_WRITE_NOTICE = "环境操作正在进行，文件可继续浏览；请等待操作完成后再写入。"
