package com.tanuki

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.tanuki.ui.ApplicationUpdateCard
import com.tanuki.ui.design.TanukiDesignTheme
import com.tanuki.update.AppUpdateAsset
import com.tanuki.update.AppUpdatePhase
import com.tanuki.update.AppUpdateState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 只检查授权入口和显式点击。使用合成安装包状态，不启动安装器或修改系统权限。 */
class UpdateInstallDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun permissionReturnDoesNotLaunchInstallerOrLoseTheReadyFile() {
        val asset = AppUpdateAsset("com.example.synthetic", "1.2.3", 7, 26, "test.apk", "a".repeat(64),
            35000000, "b".repeat(64), "https://updates.example/test.apk")
        val ready = AppUpdateState(AppUpdatePhase.READY, "已校验", asset, asset.bytes, asset.bytes)
        var permission by mutableStateOf(false)
        var idle by mutableStateOf(true)
        var opened = 0
        var installed = 0
        compose.setContent {
            TanukiDesignTheme {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    ApplicationUpdateCard(
                        ready, "1.2.2", idle, { error("不重复检查") }, { error("不重复下载") },
                        { installed++ }, { error("不取消已完成的下载") },
                        permissionGranted = permission, onPermission = { opened++ }
                    )
                }
            }
        }
        fun action(text: String) = compose.onNodeWithText(text).performScrollTo()
        action("允许安装更新").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, opened); assertEquals(0, installed) }
        action("允许安装更新").assertIsEnabled()
        compose.runOnIdle { idle = false; permission = true }
        action("安装更新").assertIsNotEnabled()
        compose.onNodeWithText("允许安装更新").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, installed); idle = true }
        action("安装更新").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, installed); permission = false }
        action("允许安装更新").assertIsEnabled()
        compose.runOnIdle { assertEquals(1, opened); assertEquals(1, installed) }
    }
}
