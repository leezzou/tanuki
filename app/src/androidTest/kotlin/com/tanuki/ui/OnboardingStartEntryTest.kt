package com.tanuki.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tanuki.onboarding.*
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiDesignTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 真实引导控件与合成后端回调；不启动真实DSH，不读取账号或修改用户引导记录。 */
@RunWith(AndroidJUnit4::class)
class OnboardingStartEntryTest {
    @get:Rule val compose = createComposeRule()

    private class Fixture(initial: OnboardingStep) {
        val step = mutableStateOf(initial)
        val conversationReady = mutableStateOf(false)
        val snapshot = mutableStateOf(Snapshot(environment = EnvironmentState.READY,
            service = ServiceState.STOPPED, health = HealthState.HEALTHY))
        val components = ComponentInventory(true, true, true, ubuntuVersion = RuntimeManager.UBUNTU)
        val tools = RequiredToolsStatus(true, emptyList(), "${RuntimeManager.UBUNTU} ${RuntimeManager.UBUNTU_SHA}", 1)
        val commands = mutableListOf<String>()
        var finished: OnboardingFinish? = null
        var generation = 0L
        val owner = Any()

        fun prepare() {
            assertEquals(LocalPreparationAction.START, localPreparationAction(snapshot.value, components, tools))
            val expected = generation
            withStartAdmission(owner, expected, { generation }, { false }) {
                commands += "START"
                generation++
                snapshot.value = snapshot.value.copy(service = ServiceState.RUNNING, webHealthy = true)
            }
        }
    }

    private fun render(initial: OnboardingStep): Fixture {
        val fixture = Fixture(initial)
        compose.setContent {
            TanukiDesignTheme(dark = false) {
                OnboardingScreen(
                    presentation = OnboardingPresentation(true, fixture.step.value, OnboardingRecord(),
                        DeviceProfile(8L * 1024 * 1024 * 1024, 64L * 1024 * 1024 * 1024, listOf("arm64-v8a"), 34), null),
                    snapshot = fixture.snapshot.value,
                    components = fixture.components, tools = fixture.tools,
                    conversationReady = fixture.conversationReady.value,
                    onContinue = { fixture.step.value = OnboardingStep.ENVIRONMENT },
                    onBack = { fixture.step.value = OnboardingStep.WELCOME }, onSkip = { fixture.commands += "SKIP" },
                    onPrepare = fixture::prepare,
                    onCommand = { command ->
                        assertEquals("START", command)
                        fixture.prepare()
                    },
                    onCancelPrepare = {}, onRefreshDevice = {},
                    onComplete = { finish ->
                        assertTrue(fixture.conversationReady.value)
                        assertEquals(LocalPreparationAction.OPEN_CHAT,
                            localPreparationAction(fixture.snapshot.value, fixture.components, fixture.tools))
                        assertNull("one explicit startup completes the guide only once", fixture.finished)
                        fixture.finished = finish
                    },
                )
            }
        }
        return fixture
    }

    private fun assertStartAndConversationGate(initial: OnboardingStep) {
        val fixture = render(initial)
        compose.onNodeWithText("启动并进入对话").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("等待对话连接").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf("START"), fixture.commands)
            assertNull(fixture.finished)
            fixture.conversationReady.value = true
        }
        compose.runOnIdle {
            assertEquals(listOf("START"), fixture.commands)
            assertEquals(OnboardingFinish.FIRST_MESSAGE, fixture.finished)
        }
    }

    @Test fun remoteConnectionBlocksLocalActionUntilDisconnected() {
        val fixture = render(OnboardingStep.ENVIRONMENT)
        compose.runOnIdle {
            fixture.snapshot.value = fixture.snapshot.value.copy(remote = RemoteHostStatus(phase = RemotePhase.SSH_ONLY))
        }
        compose.onNodeWithText("管理远程主机").assertIsEnabled()
        compose.onNodeWithText("启动并进入对话").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(fixture.commands.isEmpty())
            fixture.snapshot.value = fixture.snapshot.value.copy(remote = RemoteHostStatus())
        }
        compose.onNodeWithText("启动并进入对话").assertIsEnabled()
    }

    @Test fun backReturnsToChoiceThenDismissesGuide() {
        val fixture = render(OnboardingStep.ENVIRONMENT)
        compose.waitForIdle()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.runOnIdle { assertEquals(OnboardingStep.WELCOME, fixture.step.value) }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.runOnIdle { assertEquals(listOf("SKIP"), fixture.commands) }
    }

    @Test fun readyStoppedEnvironmentPageHasAnExecutableEntryAndCanFinishTheJourney() {
        assertStartAndConversationGate(OnboardingStep.ENVIRONMENT)
    }
}
