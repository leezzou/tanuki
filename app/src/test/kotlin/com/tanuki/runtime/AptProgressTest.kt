package com.tanuki.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AptProgressTest {
    private val events = mutableListOf<Pair<AptStep, Int?>>()

    private fun stream(step: AptStep = AptStep.PREPARE) =
        AptProgress(step) { phase, percent -> events.add(phase to percent) }

    @Test fun fastDownloadEndingBeforeAnyMeasuredSampleStillMovesIntoInstall() {
        val progress = stream()
        repeat(2) { progress.line("dlstatus:4:100.0000:Retrieving") }
        progress.line("Preparing to unpack package")
        progress.line("pmstatus:libfoo:arm64:12.3000:Unpacking package")
        progress.line("Setting up package")
        assertEquals(listOf(AptStep.UNPACK to null, AptStep.UNPACK to 12), events)
    }

    @Test fun completedDownloadYieldsToDpkgAndArchitectureQualifiedInstall() {
        val progress = stream()
        progress.line("dlstatus:4:92.9299:Retrieving")
        progress.line("dlstatus:4:100.0000:Retrieving")
        assertEquals(AptStep.PREPARE to null, events.last())
        progress.line("Preparing to unpack package")
        assertEquals(AptStep.UNPACK to null, events.last())
        progress.line("pmstatus:libfoo:arm64:12.3000:Unpacking package")
        assertEquals(AptStep.UNPACK to 12, events.last())
        progress.line("pmstatus:foo:13.0000:Configuring package")
        assertEquals(AptStep.SETUP to 13, events.last())
        progress.line("pmstatus:foo:all:100.0000:Installed package")
        assertEquals(AptStep.FINISH to null, events.last())
        assertTrue(events.none { it.second == 100 })
    }

    @Test fun unmeasuredDpkgOutputReplacesIncompleteDownloadWithoutInventingATotal() {
        val progress = stream()
        progress.line("dlstatus:0:55.50:Retrieving")
        progress.line("Selecting previously unselected package foo.")
        repeat(30) {
            progress.line("Selecting previously unselected package foo-$it.")
            progress.line("Unpacking foo-$it (1.0)")
        }
        progress.line("Setting up foo (1.0)")
        progress.line("Processing triggers for foo (1.0)")
        assertEquals(listOf(AptStep.DOWNLOAD to 55, AptStep.INSTALL to null,
            AptStep.UNPACK to null, AptStep.SETUP to null), events)
    }

    @Test fun delayedOutputDoesNotReplaceStatusOrPublishEveryPackage() {
        val progress = stream()
        repeat(500) {
            progress.line("dlstatus:$it:23.9000:Retrieving item $it")
        }
        progress.line("pmstatus:dpkg-exec:0.0000:Running dpkg")
        repeat(500) {
            progress.line("pmstatus:foo-$it:arm64:40.4560:Configuring item $it")
            progress.line("pmstatus:foo-$it:40.6000:Installed item $it")
            progress.line("Unpacking foo")
            progress.line("dlstatus:8:88.0:Retrieving")
        }
        assertEquals(listOf(AptStep.DOWNLOAD to 23, AptStep.INSTALL to 0, AptStep.SETUP to 40), events)
    }

    @Test fun updateAndRepairStaySeparateAndDoNotLeakTheirLastPercent() {
        val index = stream(AptStep.INDEX)
        index.line("dlstatus:4:69.000:Reading data")
        index.line("dlstatus:4:100.000:Reading data")
        val repair = stream(AptStep.REPAIR)
        repair.line("dlstatus:0:38.0:Retrieving")
        repair.line("pmstatus:package:arm64:3.25:Unpacking package")
        repair.finish()
        val install = stream()
        install.line("dlstatus:4:1.9:Retrieving")
        install.finish()
        assertEquals(listOf(AptStep.INDEX to 69, AptStep.INDEX to null,
            AptStep.REPAIR_DOWNLOAD to 38, AptStep.REPAIR to 3, AptStep.REPAIR to null,
            AptStep.DOWNLOAD to 1, AptStep.DOWNLOAD to null), events)
    }

    @Test fun onlyMeasuredStatusFieldsDriveTheCounter() {
        val progress = stream()
        listOf(
            "pmerror:foo:27.1:broken", "Get:1 download (50%)", "dlstatus:4:-3.0:x",
            "dlstatus:4:NaN:0:", "dlstatus:4:100.001:x", "pmstatus:a:arm64:125.0:text",
            "pmstatus:a:arm64:12", "pmstatus:foo:x:y:5.1:bad", "Reading database ... 97%"
        ).forEach(progress::line)
        assertTrue(events.isEmpty())
        progress.line("pmstatus:g++:arm64:30.7:本地化文本:90.0:test")
        assertEquals(listOf(AptStep.INSTALL to 30), events)
    }
}
