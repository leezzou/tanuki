package com.tanuki.onboarding

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 首次启动引导的界面快照。
 */
data class OnboardingPresentation(
    val open: Boolean,
    val step: OnboardingStep,
    val record: OnboardingRecord,
    val device: DeviceProfile,
    val banner: OnboardingStep?,
)

/** 首次进入与中途恢复都直接从当前步骤开始。 */
class OnboardingController(context: Context) {
    private val appContext = context.applicationContext
    private val store = OnboardingStore(appContext)
    var state by mutableStateOf(OnboardingUiState(store.load()))
        private set
    var device by mutableStateOf(OnboardingDevice.capture(appContext))
        private set

    fun open() {
        refreshDevice()
        update(OnboardingMachine.start(state.record))
    }

    fun advance() = update(OnboardingMachine.advance(state))
    fun back() = update(OnboardingMachine.back(state))
    fun skip() = update(OnboardingMachine.skip(state))
    fun complete() = update(OnboardingMachine.complete())
    fun dismissBanner() = update(OnboardingMachine.dismissBanner(state))

    /** 重新读取可用空间；清理存储后不必重启应用即可看到新结果。 */
    fun refreshDevice() {
        device = OnboardingDevice.capture(appContext)
    }

    fun presentation(): OnboardingPresentation = OnboardingPresentation(
        open = state.open,
        step = state.step,
        record = state.record,
        device = device,
        banner = state.banner,
    )

    private fun update(next: OnboardingUiState) {
        state = next
        runCatching { store.save(next.record) }
    }
}
