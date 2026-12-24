package com.tanuki

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tanuki.ui.DshQuestionCard
import com.tanuki.ui.design.TanukiDesignTheme
import com.tanuki.web.DshQuestionParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 确认选中和提交状态使用同一帧，不借助系统动画耗时或无障碍服务刷新速度。 */
@RunWith(AndroidJUnit4::class)
class DshQuestionFrameTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectionAndSubmissionTakeEffectOnTheNextFrame() {
        val request = requireNotNull(DshQuestionParser.parse("event", "session", JSONObject(
            """{"questions":[{"id":"q","question":"选择验证项","options":["构建"]}]}"""
        )))
        val busy = mutableStateOf(false)
        var submits = 0
        compose.setContent {
            TanukiDesignTheme(dark = false, reducedMotion = false) {
                DshQuestionCard(request, submitting = busy.value, onSubmit = {
                    submits++
                    busy.value = true
                })
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("提交").assertIsNotEnabled()
        compose.onNodeWithText("构建").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("构建").assertIsSelected()
        compose.onNodeWithText("提交").assertIsEnabled().performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("提交中…").assertIsNotEnabled()
        compose.onNodeWithText("构建").assertIsNotEnabled()
        assertEquals(1, submits)
    }
}
