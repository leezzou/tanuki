package com.tanuki

import com.tanuki.ui.FileEmptyCommand
import com.tanuki.ui.TanukiFileVisuals
import com.tanuki.ui.dispatchFileEmptyCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileEmptyStateTest {
    @Test fun `空工作区只提供创建和导入项目`() {
        val actions = TanukiFileVisuals.emptyActions("", false, true, projectRoot = true)
        assertEquals("新建项目", actions.primaryLabel)
        assertEquals(FileEmptyCommand.CREATE_PROJECT, actions.primary)
        assertEquals("从手机导入", actions.secondaryLabel)
        assertEquals(FileEmptyCommand.IMPORT, actions.secondary)
        assertEquals("暂无项目", TanukiFileVisuals.emptyCopy("", false, true, projectRoot = true).title)
        assertEquals(FileEmptyCommand.CLEAR_QUERY, TanukiFileVisuals.emptyActions("abc", false, true, true).primary)
        assertEquals(FileEmptyCommand.SHOW_HIDDEN, TanukiFileVisuals.emptyActions("", true, true, true).primary)
        assertEquals(FileEmptyCommand.RELOAD, TanukiFileVisuals.emptyActions("", false, false, true).primary)
    }

    @Test fun `项目内空目录可新建文本文件或文件夹`() {
        val actions = TanukiFileVisuals.emptyActions(query = "", hasEntries = false, writable = true)
        assertEquals("新建文本文件", actions.primaryLabel)
        assertEquals(FileEmptyCommand.CREATE_TEXT, actions.primary)
        assertEquals("新建文件夹", actions.secondaryLabel)
        assertEquals(FileEmptyCommand.CREATE_FOLDER, actions.secondary)
    }

    @Test fun `搜索隐藏文件与只读位置仍只有一个真实动作`() {
        val searching = TanukiFileVisuals.emptyActions(query = "hello", hasEntries = true, writable = true)
        assertEquals("清除搜索", searching.primaryLabel)
        assertEquals(FileEmptyCommand.CLEAR_QUERY, searching.primary)
        assertNull(searching.secondary)

        val hiddenOnly = TanukiFileVisuals.emptyActions(query = "", hasEntries = true, writable = true)
        assertEquals("显示隐藏文件", hiddenOnly.primaryLabel)
        assertEquals(FileEmptyCommand.SHOW_HIDDEN, hiddenOnly.primary)
        assertNull(hiddenOnly.secondary)

        val readOnly = TanukiFileVisuals.emptyActions(query = "", hasEntries = false, writable = false)
        assertEquals("刷新", readOnly.primaryLabel)
        assertEquals(FileEmptyCommand.RELOAD, readOnly.primary)
        assertNull(readOnly.secondary)
    }

    @Test fun `导入任务不能与普通网页下载混淆`() {
        val download = com.tanuki.runtime.FileTransferProgress(1, "下载网页文件", 30, 100, com.tanuki.runtime.OperationTiming())
        val importing = com.tanuki.runtime.FileTransferProgress(2, "复制到工作区", 2, -1,
            com.tanuki.runtime.OperationTiming(), com.tanuki.runtime.FileTransferKind.IMPORT)
        assertEquals(listOf(importing), com.tanuki.ui.FileTransferPresentation.imports(listOf(download, importing)))
    }

    @Test fun `空态按钮回调按命令分派`() {
        val calls = mutableListOf<String>()
        fun dispatch(command: FileEmptyCommand) = dispatchFileEmptyCommand(
            command = command,
            onImport = { calls += "从手机导入" },
            onCreateFolder = { calls += "新建文件夹" },
            onCreateProject = { calls += "新建项目" },
            onCreateText = { calls += "新建文本文件" },
            onClearQuery = { calls += "清除搜索" },
            onShowHidden = { calls += "显示隐藏文件" },
            onReload = { calls += "刷新" },
        )
        dispatch(FileEmptyCommand.CREATE_PROJECT)
        dispatch(FileEmptyCommand.CREATE_TEXT)
        dispatch(FileEmptyCommand.IMPORT)
        dispatch(FileEmptyCommand.CREATE_FOLDER)
        dispatch(FileEmptyCommand.CLEAR_QUERY)
        dispatch(FileEmptyCommand.SHOW_HIDDEN)
        dispatch(FileEmptyCommand.RELOAD)
        assertEquals(listOf("新建项目", "新建文本文件", "从手机导入", "新建文件夹", "清除搜索", "显示隐藏文件", "刷新"), calls)
    }
}
