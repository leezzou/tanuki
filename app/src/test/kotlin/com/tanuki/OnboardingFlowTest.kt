package com.tanuki

import com.tanuki.onboarding.*
import org.junit.Assert.*
import org.junit.Test

class OnboardingFlowTest {
    private val first = OnboardingUiState(OnboardingRecord())

    @Test fun firstLaunchOffersOnlyLocationAndLocalPreparation() {
        assertTrue(first.open)
        assertEquals(OnboardingStep.WELCOME, first.step)
        assertEquals(listOf(OnboardingStep.WELCOME, OnboardingStep.ENVIRONMENT), OnboardingStep.entries)
        assertNull(first.banner)
    }

    @Test fun interruptionResumesTheCurrentStepIncludingAfterBack() {
        val preparing = OnboardingMachine.advance(first)
        val resumed = OnboardingUiState(preparing.record)
        assertTrue(resumed.open)
        assertEquals(OnboardingStep.ENVIRONMENT, resumed.step)
        assertEquals(first, OnboardingUiState(OnboardingMachine.back(resumed).record))
    }

    @Test fun skippingEitherStepKeepsAnExplicitResumeAction() {
        for (start in listOf(first, OnboardingMachine.advance(first))) {
            val skipped = OnboardingUiState(OnboardingMachine.skip(start).record)
            assertFalse(skipped.open)
            assertEquals(start.step, skipped.banner)
            assertEquals(start, OnboardingMachine.start(skipped.record))
            val dismissed = OnboardingUiState(OnboardingMachine.dismissBanner(skipped).record)
            assertFalse(dismissed.open)
            assertNull(dismissed.banner)
            assertEquals(start, OnboardingMachine.start(dismissed.record))
        }
    }

    @Test fun completingFromEitherChoiceClosesTheGuideAndReviewNeverResetsCompletion() {
        val completed = OnboardingMachine.complete()
        assertFalse(completed.open)
        assertNull(completed.banner)
        assertEquals(OnboardingStatus.FINISHED, completed.record.status)
        val review = OnboardingMachine.start(completed.record)
        assertTrue(review.open)
        assertEquals(OnboardingStep.WELCOME, review.step)
        val exited = OnboardingMachine.skip(OnboardingMachine.advance(review))
        assertEquals(OnboardingStatus.FINISHED, exited.record.status)
        assertFalse(OnboardingUiState(exited.record).open)
        assertNull(exited.banner)
    }
}
