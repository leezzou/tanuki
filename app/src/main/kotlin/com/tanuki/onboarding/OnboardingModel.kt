package com.tanuki.onboarding

/** 选择运行位置后，本机继续准备环境，远程直接进入主机连接。 */
enum class OnboardingStep { WELCOME, ENVIRONMENT }
enum class OnboardingFinish { FIRST_MESSAGE, REMOTE, HOME }
enum class OnboardingStatus { ACTIVE, SKIPPED, DISMISSED, FINISHED }

/** 只记引导进度。实际组件和服务是否就绪由运行时判断。 */
data class OnboardingRecord(
    val step: OnboardingStep = OnboardingStep.WELCOME,
    val status: OnboardingStatus = OnboardingStatus.ACTIVE
)

data class OnboardingUiState(
    val record: OnboardingRecord,
    val open: Boolean = record.status == OnboardingStatus.ACTIVE
) {
    val step get() = record.step
    val banner get() = step.takeIf { !open && record.status == OnboardingStatus.SKIPPED }
}

object OnboardingMachine {
    fun start(record: OnboardingRecord): OnboardingUiState {
        val next = if (record.status == OnboardingStatus.FINISHED) record.copy(step = OnboardingStep.WELCOME)
            else record.copy(status = OnboardingStatus.ACTIVE)
        return OnboardingUiState(next, open = true)
    }

    fun advance(state: OnboardingUiState) = state.copy(record = state.record.copy(step = OnboardingStep.ENVIRONMENT))
    fun back(state: OnboardingUiState) = state.copy(record = state.record.copy(step = OnboardingStep.WELCOME))

    fun skip(state: OnboardingUiState): OnboardingUiState {
        val record = if (state.record.status == OnboardingStatus.FINISHED) state.record
            else state.record.copy(status = OnboardingStatus.SKIPPED)
        return OnboardingUiState(record)
    }

    fun complete() = OnboardingUiState(OnboardingRecord(status = OnboardingStatus.FINISHED))

    fun dismissBanner(state: OnboardingUiState) = if (state.banner == null) state
        else OnboardingUiState(state.record.copy(status = OnboardingStatus.DISMISSED))
}
