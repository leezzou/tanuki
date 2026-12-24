package com.tanuki

import com.tanuki.ui.AppearanceMode
import com.tanuki.ui.AppearancePreferenceController
import com.tanuki.ui.AppearancePreferenceState
import com.tanuki.ui.AppearancePreferenceStorage
import com.tanuki.ui.AppearanceSaveError
import com.tanuki.ui.WorkbenchText
import com.tanuki.ui.design.TanukiColorMath
import com.tanuki.ui.design.TanukiContrastAudit
import com.tanuki.ui.design.WorkbenchAccent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class WorkbenchAppearanceTest {
    private class Storage(var value: String? = null) : AppearancePreferenceStorage {
        var fail = false
        override fun read(): String? = value
        override fun write(value: String) {
            if (fail) throw IOException("测试文件不可写")
            this.value = value
        }
    }

    @Test fun preservesEachChoiceWithinAtomicFileLimit() {
        for (mode in AppearanceMode.entries) for (accent in WorkbenchAccent.entries) for (text in WorkbenchText.entries) {
            val state = AppearancePreferenceState(mode = mode, accent = accent, text = text, loading = false)
            val raw = state.storedValue()
            assertTrue(raw.toByteArray().size <= 32)
            assertEquals(state, AppearancePreferenceState.decode(raw))
            val frame = state.frame()
            assertEquals(mode.storedValue, frame["appearanceMode"])
            assertEquals(accent.id, frame["accent"])
            assertEquals(text.percent, frame["textPercent"])
            assertEquals(false, frame["appearanceBusy"])
        }
        assertEquals(AppearanceMode.DARK, AppearancePreferenceState.decode("dark").mode)
        val unknown = AppearancePreferenceState.decode("light:unknown:999")
        assertEquals(AppearanceMode.LIGHT, unknown.mode)
        assertEquals(WorkbenchAccent.SPROUT, unknown.accent)
        assertEquals(WorkbenchText.SYSTEM, unknown.text)
    }

    @Test fun preservesOtherFieldsOnFastSelectionAndFailedWrite() = runBlocking {
        val storage = Storage("dark")
        val controller = AppearancePreferenceController(storage)
        controller.load()
        val accent = async(start = CoroutineStart.UNDISPATCHED) { controller.select(accent = WorkbenchAccent.IRIS) }
        val text = async(start = CoroutineStart.UNDISPATCHED) { controller.select(text = WorkbenchText.LARGER) }
        accent.await()
        text.await()
        assertEquals("dark:iris:120", storage.value)
        storage.fail = true
        controller.select(AppearanceMode.LIGHT)
        assertEquals(AppearanceSaveError.SAVE, controller.state.value.error)
        assertEquals("dark:iris:120", controller.state.value.storedValue())
        assertEquals("SAVE", controller.state.value.frame()["appearanceError"])
        storage.fail = false
        controller.select(AppearanceMode.LIGHT)
        val restored = AppearancePreferenceController(storage)
        restored.load()
        assertEquals("light:iris:120", restored.state.value.storedValue())
        assertNull(restored.state.value.error)
        restored.select(AppearanceMode.SYSTEM, WorkbenchAccent.SPROUT, WorkbenchText.SYSTEM)
        assertEquals("system", storage.value)
    }

    @Test fun allSchemesHaveReadableTextAndConsistentPreviews() {
        assertEquals(6, WorkbenchAccent.choices.distinctBy { it["id"] }.size)
        for (accent in WorkbenchAccent.entries) for (dark in listOf(false, true)) {
            val colors = accent.colors(dark)
            val tone = accent.tone(dark)
            val report = TanukiContrastAudit.failures(colors)
            assertTrue("$accent / dark=$dark $report", report.isEmpty())
            assertEquals(colors.primary, tone.primary)
            assertEquals(colors.primaryContainer, tone.tint)
            assertEquals(tone.frame(), WorkbenchAccent.choices[accent.ordinal][if (dark) "dark" else "light"])
            for (stop in tone.stops) {
                assertTrue("$accent / $dark", TanukiColorMath.contrastRatio(colors.primary, stop) >= 4.5)
                assertTrue("$accent / $dark", TanukiColorMath.contrastRatio(colors.textPrimary, stop) >= 4.5)
            }
        }
    }
}
