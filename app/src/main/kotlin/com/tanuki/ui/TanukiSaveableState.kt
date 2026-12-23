package com.tanuki.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import com.tanuki.storage.WorkspaceFileManager

/** 阅读页显示状态 Saver；分段游标、编码、滚动偏移和行号随 Activity 重建恢复。 */
val ReaderViewStateSaver: Saver<ReaderViewState, Any> = listSaver(
    save = { state ->
        with(state.normalized()) {
            listOf(encoding, scrollOffset, showLineNumbers, pageIndex,
                offsets.toLongArray(), lineStarts.toIntArray(), resolvedEncoding.orEmpty())
        }
    },
    restore = { saved ->
        ReaderViewState(
            encoding = saved.getOrNull(0) as? String ?: "自动",
            scrollOffset = (saved.getOrNull(1) as? Number)?.toInt() ?: 0,
            showLineNumbers = saved.getOrNull(2) as? Boolean ?: true,
            pageIndex = (saved.getOrNull(3) as? Number)?.toInt() ?: 0,
            offsets = (saved.getOrNull(4) as? LongArray)?.toList() ?: listOf(0L),
            lineStarts = (saved.getOrNull(5) as? IntArray)?.toList() ?: listOf(1),
            resolvedEncoding = saved.getOrNull(6) as? String,
        ).normalized()
    },
)

/**
 * 当前打开文件的 Saver。
 *
 * 文件条目是普通 data class，不能直接放进 Bundle；保存恢复阅读所需字段，
 * 特别是 `linked`，避免重建后把符号链接误判为可编辑文件。
 */
val WorkspaceEntrySaver: Saver<WorkspaceFileManager.Entry?, Any> = Saver(
    save = { entry ->
        entry?.let {
            listOf(it.path, it.name, it.directory, it.bytes, it.linked, it.modified)
        }
    },
    restore = { saved ->
        (saved as? List<*>)?.takeIf { it.size >= 6 }?.let { values ->
            WorkspaceFileManager.Entry(
                path = values[0] as? String ?: return@let null,
                name = values[1] as? String ?: return@let null,
                directory = values[2] as? Boolean ?: false,
                bytes = (values[3] as? Number)?.toLong() ?: 0L,
                linked = values[4] as? Boolean ?: false,
                modified = (values[5] as? Number)?.toLong() ?: 0L,
            )
        }
    },
)
