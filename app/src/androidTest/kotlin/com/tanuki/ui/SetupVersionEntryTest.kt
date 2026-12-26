package com.tanuki.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tanuki.runtime.ComponentInventory
import com.tanuki.runtime.EnvironmentState
import com.tanuki.runtime.RequiredToolsStatus
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.UpdateState
import com.tanuki.ui.design.TanukiDesignTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 合成已准备基础组件但没有 DSH 的设置页，回调只计数。 */
class SetupVersionEntryTest {
    @get:Rule val compose = createComposeRule()

    private val idle = Snapshot(environment = EnvironmentState.READY)
    private val checking = idle.copy(update = UpdateState.CHECKING, versionActivity = UpdateState.CHECKING)
    private val state = mutableStateOf(idle)
    private var checks = 0

    private fun open(initial: Snapshot = idle) {
        state.value = initial
        val callbacks = TanukiUiCallbacks(
            command = {}, install = {}, checkUpdates = { checks++ }, importFiles = {},
            measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {},
            appSettings = {}, notifications = {},
        )
        val model = TanukiUiModel(
            idle, emptyList(), emptyList(), "", "", null, "test", 0L,
            components = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true, ubuntuVersion = "24.04"),
            tools = RequiredToolsStatus(checked = true, ubuntuMarker = "24.04 synthetic"),
        )
        compose.setContent {
            TanukiDesignTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SetupOverview(model.copy(snapshot = state.value), callbacks, openDsh = {})
                }
            }
        }
        openSteps()
    }

    private fun openSteps() {
        compose.onNodeWithText("组件与下载设置").performScrollTo().performClick()
        compose.onNodeWithText("刷新版本列表").assertExists()
    }

    private fun publish(snapshot: Snapshot, expected: Int) {
        compose.runOnIdle { state.value = snapshot }
        compose.runOnIdle { assertEquals(expected, checks) }
    }

    @Test fun cancellationAndFailureDoNotAutoRetryUntilAnExplicitNewVisit() {
        open()
        compose.runOnIdle { assertEquals(1, checks) }
        publish(checking, 1)
        publish(idle, 1)
        compose.onNodeWithText("刷新版本列表").performScrollTo().performClick()
        publish(checking, 2)
        publish(idle.copy(update = UpdateState.CHECK_FAILED), 2)
        compose.onNodeWithText("返回准备页面").performScrollTo().performClick()
        openSteps()
        compose.runOnIdle { assertEquals(3, checks) }
    }

    @Test fun alreadyCheckingWhenOpenedCountsEvenIfRecoveryStatusIsProtected() {
        open(checking.copy(update = UpdateState.RESTORED_PENDING_CHECK))
        publish(idle.copy(update = UpdateState.RESTORED_PENDING_CHECK), 0)
    }

    @Test fun unrelatedBusyStateOnlyDefersTheFirstRequest() {
        open(idle.copy(operation = "initialize"))
        compose.runOnIdle { assertEquals(0, checks) }
        publish(idle, 1)
        publish(idle.copy(operation = "initialize"), 1)
        publish(idle, 1)
    }
}
