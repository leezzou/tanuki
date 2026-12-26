package com.tanuki.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiDesignTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** 仅使用合成的后端声明和回调，不打开真实设置、下载或请求授权。 */
class ComponentControlsDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val operations = mutableListOf<String>()
    private val callbacks = TanukiUiCallbacks(
        command = { operations += it }, install = {}, checkUpdates = {}, importFiles = {},
        measureStorage = {}, showNotices = {}, updateWebView = {}, webViewSettings = {}, appSettings = {}, notifications = {},
        prepareSources = { operations += "prepare" }, testSources = { operations += "probe" },
    )
    private val model = TanukiUiModel(
        Snapshot(environment = EnvironmentState.REPAIR), emptyList(), emptyList(), "", "", null, "test", 0L,
        components = ComponentInventory(nodeInstalled = true, nodeVersion = RuntimeManager.NODE, npmMissing = true),
        componentControls = ComponentControls()
    )

    @Test fun toolsRequireAnAvailableBackendEvenWhenBothComponentsArePresent() {
        val reason = mutableStateOf<String?>("请先启动环境")
        val installed = model.copy(
            snapshot = Snapshot(environment = EnvironmentState.READY),
            components = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true))
        compose.setContent {
            TanukiDesignTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FoundationTools(installed, callbacks.copy(maintenanceHints = { MaintenanceHints(tools = reason.value) }))
                }
            }
        }
        compose.onNodeWithText("请先启动环境").assertExists()
        compose.onNodeWithText("检查并补齐").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(operations.isEmpty()); reason.value = null }
        compose.onNodeWithText("检查并补齐").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("TOOLS"), operations) }
    }

    @Test fun deniedSwitchDoesNotDisableStandbyRemoval() {
        val item = InstalledDshVersion("2.0.0", 123, 123, false, true, true)
        val reason = "请先启动环境"
        compose.setContent {
            TanukiDesignTheme {
                DshVersionManagerDialog(
                    activeVersion = "1.0.0", idle = true, inventoryKey = setOf(item.version),
                    load = { InstalledDshInventory(listOf(item)) }, switchHint = reason,
                    onSwitch = { operations += it }, onUninstall = {}, onDismiss = {})
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("切换") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(reason).assertExists()
        compose.onNodeWithText("切换").assertIsNotEnabled()
        compose.onNodeWithText("卸载").assertIsEnabled()
        compose.runOnIdle { assertTrue(operations.isEmpty()) }
    }

    @Test fun unsupportedBackendHasNoDownloadOrRemovalAndPartialBackendShowsOnlyRemove() {
        val state = mutableStateOf(model)
        compose.setContent {
            TanukiDesignTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { EnvironmentSection(state.value, callbacks) }
            }
        }
        compose.onNodeWithText("系统组件").assertDoesNotExist()
        compose.onNode(hasText("运行组件") and hasClickAction()).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(operations.isEmpty())
            state.value = model.copy(componentControls = ComponentControls(node = setOf(ComponentOperation.UNINSTALL)))
        }
        compose.onNode(hasText("运行组件") and hasClickAction()).performClick()
        compose.onNodeWithText("系统组件").assertDoesNotExist()
        compose.onNodeWithText("重新安装").assertDoesNotExist()
        compose.onNodeWithText("运行组件版本").assertDoesNotExist()
        compose.onNodeWithText("卸载").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("NODE_UNINSTALL"), operations) }
    }

    @Test fun guidedUnsupportedComponentDoesNotMeasureSourcesOrOfferInstallation() {
        compose.setContent { TanukiDesignTheme { EnvironmentSection(model, callbacks, guideStep = 0) } }
        compose.onNodeWithText("当前运行方式不提供此组件的单独维护", substring = true).assertExists()
        compose.onNodeWithText("安装组件").assertDoesNotExist()
        compose.runOnIdle { assertTrue(operations.isEmpty()) }
    }
}
