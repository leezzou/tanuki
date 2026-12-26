package com.tanuki

import com.tanuki.runtime.preparingComponents

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 页面不再渲染常驻进度卡的源码契约。
 *
 * JVM 单测没有 Compose 运行时，这里直接锁定页面入口：全局只能调用细进度入口，
 * 旧卡片函数不得重新出现在页面或组件文件里。
 */
class OperationProgressLayoutTest {
    @Test fun nativeSetupShowsOnlyOneProgressIndicator() {
        val first = com.tanuki.runtime.Snapshot(operation = "initialize", phasePercent = 38)
        assertTrue(first.preparingComponents)
        assertTrue(first.copy(operation = "component-tools").preparingComponents)
        assertFalse(first.copy(operation = null).preparingComponents)
        assertFalse(first.copy(operation = "backup").preparingComponents)
        assertTrue(ui("TanukiUi.kt").contains("tab != 1 || !s.preparingComponents"))
    }

    private fun ui(name: String): String = File("src/main/kotlin/com/tanuki/ui/$name").readText()

    @Test fun `全局只保留细进度入口`() {
        val page = ui("TanukiUi.kt")
        assertTrue("全局应接入细进度入口", page.contains("OperationProgressEntry("))
        assertFalse("进度入口不能占用 topBar 的测量高度",
            page.substringAfter("topBar = {").substringBefore("}) { padding ->").contains("OperationProgressEntry("))
        assertFalse("抽屉导航不占底部空间", page.contains("bottomBar ="))
        assertFalse(page.contains("GlassNavigationBar("))
        assertFalse("页面不得再调用常驻进度卡", page.contains("OperationBanner("))

        val progress = ui("OperationProgress.kt")
        assertFalse("旧卡片函数必须移除", progress.contains("fun OperationBanner"))
        assertTrue("入口和抽屉共用连续进度条", progress.contains("OperationProgressBar("))
        assertFalse("进度详情不应再用旧 AlertDialog 卡片", progress.contains("AlertDialog"))
    }

    @Test fun `系统栏由外层统一避让且文件页只有一个进度宿主`() {
        val page = ui("TanukiUi.kt")
        assertTrue(page.contains(".padding(padding)"))
        assertTrue(page.contains(".consumeWindowInsets(padding)"))
        assertTrue(page.contains(".imePadding()"))
        assertFalse(page.contains("bottom = if (floatingNavigation) 0.dp"))
        assertTrue(page.contains("val bottomInset = 0.dp"))
        assertEquals("全局进度入口只定义一次", 1, Regex("OperationProgressEntry\\s*\\(").findAll(page).count())
        assertTrue("文件页不得同时渲染外壳进度入口", page.contains("if (tab != 2) progressEntry("))
        assertTrue("文件页常驻进度宿主，不能在任务结束时直接卸载", page.contains(
            "LocalFileOperationOverlay provides FileOperationOverlay(s, progressEntry)"))
        assertFalse(page.contains("if (hasRuntimeProgress) progressEntry else null"))
        assertTrue("运行时空闲时不重复显示传输进度", progressEntrySubscribesOnlyWhenNeeded())
        assertFalse(page.contains("showFileTransfers = tab != 2"))

        val files = ui("WorkspaceFilesPage.kt")
        val viewerStart = "visibleEntry?.let { entry ->"
        val viewerBranches = files.substringAfter("externalDocument?.let { document ->")
        assertTrue("应先核验保存的文件再显示查看器", viewerStart in viewerBranches)
        val externalViewer = viewerBranches
            .substringBefore(viewerStart)
        val workspaceViewer = viewerBranches.substringAfter(viewerStart)
            .substringBefore("Surface(pageModifier.fillMaxSize()")
        val list = files.substringAfter("Surface(pageModifier.fillMaxSize()")
            .substringBefore("private fun FileListState(")
        listOf(externalViewer, workspaceViewer, list).forEach { branch ->
            assertEquals("每条文件页面路径只能有一个进度宿主", 1,
                Regex("FileTransferOverlay\\s*\\(").findAll(branch).count())
        }
        listOf(externalViewer, workspaceViewer).forEach { viewer ->
            assertTrue("查看器分支必须提前返回，不能叠加列表宿主", viewer.contains("return@TanukiPageTransitionHost"))
            assertTrue("查看器应上报实测操作栏高度", viewer.contains("onActionBarHeightChanged = { viewerActionBarHeight = it }"))
            assertTrue("进度宿主需按全屏状态和实测操作栏高度避让", viewer.contains(
                "viewerActionBarVisible = !fullscreen, viewerActionBarHeight = viewerActionBarHeight"))
        }
    }

    private fun progressEntrySubscribesOnlyWhenNeeded(): Boolean = ui("OperationProgress.kt").contains(
        "showFileTransfers && LocalFileOperationOverlay.current?.ownsTransfers != false"
    )

    @Test fun `运行时浮层优先且传输退出缓存不能形成第二个入口`() {
        val overlay = ui("WorkspaceFilesPage.kt").substringAfter("internal fun FileTransferOverlay(")
            .substringBefore("private fun PermissionChip(")
        assertTrue("运行时与传输共用操作栏避让计算", overlay.contains(
            "val progressBottom = FileViewerLayout.transferPillBottomPadding(bottomInset, viewerActionBarVisible, viewerActionBarHeight)"))
        assertTrue("运行时入口使用同一避让高度", overlay.contains(
            "runtimeOverlay?.render?.invoke(Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp).padding(bottom = progressBottom))"))
        assertTrue("进度宿主与入口可见性分开判断", overlay.contains(
            "val runtimeOwnsTransfers = runtimeOverlay?.ownsTransfers == true"))
        assertFalse("退出时仍需调用运行时宿主", overlay.contains("if (runtimeOverlay != null)"))
        assertTrue("只有没有运行时浮层时才能显示传输入口", overlay.contains(
            "val pillVisible = !runtimeOwnsTransfers && summary != null"))
        assertTrue("退出动画保留最后一次传输摘要", overlay.contains("lastSummary = summary"))
        assertTrue("退出动画保留最后一次任务标识", overlay.contains("lastIdentity = FileTransferPresentation.motionIdentity(items)"))
        assertTrue("运行时浮层出现时，退出缓存也必须立即停止渲染", overlay.contains(
            "(summary ?: lastSummary)?.takeIf { !runtimeOwnsTransfers }?.let"))
        assertEquals("活动摘要与退出缓存共用一个传输入口", 1, Regex("TransferPill\\s*\\(").findAll(overlay).count())
        assertTrue("退出中的传输入口不可交互", overlay.contains("enabled = pillVisible"))
        assertTrue("退出中的入口不能打开抽屉", overlay.contains("onOpen = { if (pillVisible) sheet = true }"))
        assertTrue("任务变化时撤销按压，回调只取消点选的那批任务",
            overlay.contains("key(cancelIds)") && overlay.contains("pillVisible && transfers.value.map") &&
                overlay.contains("== cancelIds") && overlay.contains("cancelIds.forEach(onCancelTransfer)"))
        assertTrue("运行时浮层出现后应关闭传输抽屉", Regex(
            "LaunchedEffect\\(runtimeOwnsTransfers\\)\\s*\\{\\s*if \\(runtimeOwnsTransfers\\) sheet = false"
        ).containsMatchIn(overlay))
        assertEquals("传输抽屉只能有一个常驻宿主", 1, Regex("TransferSheet\\s*\\(").findAll(overlay).count())
        assertTrue("传输抽屉通过 visible 与运行时浮层互斥", Regex(
            "TransferSheet\\s*\\(\\s*visible\\s*=\\s*sheet && !runtimeOwnsTransfers\\s*,"
        ).containsMatchIn(overlay))
        // 宿主调用必须位于函数体直属层级；外包 if/let 会提前卸载并截断退出动画。
        val beforeSheet = overlay.substringBefore("TransferSheet(")
        assertEquals("禁止在外层条件块中提前卸载传输抽屉", 1,
            beforeSheet.count { it == '{' } - beforeSheet.count { it == '}' })
        assertFalse("不得恢复旧的外层挂载条件", Regex(
            "if\\s*\\(sheet\\s*&&\\s*!runtimeOwnsTransfers\\)"
        ).containsMatchIn(overlay))
    }

    @Test fun `全局失败详情保留单一常驻宿主并传递可空模型`() {
        val page = ui("TanukiUi.kt")
        assertEquals("失败详情只能有一个常驻宿主", 1, Regex("FailureDetailSheet\\s*\\(").findAll(page).count())
        assertTrue("关闭时应向宿主传递可空失败模型", Regex(
            "val shownFailure = failureDetail\\s+FailureDetailSheet\\s*\\(\\s*failure = shownFailure,"
        ).containsMatchIn(page))
        val beforeSheet = page.substringBefore("FailureDetailSheet(")
        assertEquals("失败详情不得被外层 if/let 提前卸载", 1,
            beforeSheet.count { it == '{' } - beforeSheet.count { it == '}' })
    }

    @Test fun `更新页工程说明收起且检查按钮为主操作`() {
        val card = ui("ApplicationUpdateCard.kt")
        assertTrue(card.contains("TanukiPillButton(text = \"检查更新\""))
        assertTrue(card.contains("TanukiPillButtonTone.Filled"))
        assertTrue(card.contains("if (details)"))
        assertTrue(card.contains("ApplicationUpdatePresentation.summary"))
        assertTrue(card.contains("TanukiStatusDot(versionStatus.tone"))
    }

    @Test fun `主线新增导入与手机传输入口也遵守安装期门禁`() {
        val files = ui("WorkspaceFilesPage.kt")
        assertTrue(files.contains("text = \"＋ 导入\", onClick = ::requestImport"))
        assertTrue(files.substringAfter("fun startPhoneTransfer").substringBefore("busy = true").contains("if (environmentBusy)"))
    }

    @Test fun `文件页空态复用通用三态并显示导入进度`() {
        val files = ui("WorkspaceFilesPage.kt")
        assertTrue("空态应复用 TanukiStateView", files.contains("TanukiStateView("))
        assertTrue("可写空目录应提供从手机导入", files.contains("FileEmptyCommand.IMPORT"))
        assertTrue("导入中应显示进度行", files.contains("正在导入文件"))
        assertTrue("导入进度行复用传输行", files.contains("TransferRow("))
    }
}
