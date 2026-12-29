package com.tanuki.ui

import com.tanuki.update.AppUpdatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerDownloadTest {
    @Test fun eachSystemAndProcessorOpensItsOwnPinnedRelease() {
        val expected = mapOf(
            ComputerSystem.WINDOWS to listOf("windows-x64", "windows-arm64"),
            ComputerSystem.MAC to listOf("macos-arm64", "macos-x64"),
            ComputerSystem.LINUX to listOf("linux-x64", "linux-arm64")
        )
        val starters = mapOf(
            ComputerSystem.WINDOWS to "start.cmd",
            ComputerSystem.MAC to "start.command",
            ComputerSystem.LINUX to "start.sh"
        )
        val observed = mutableSetOf<String>()
        for (system in ComputerSystem.entries) {
            assertEquals(starters.getValue(system), system.launcher)
            assertEquals(2, system.processors.size)
            for ((index, cpu) in system.processors.withIndex()) {
                val download = ComputerDownload(system, cpu)
                val file = "douya-host-${expected.getValue(system)[index]}.zip"
                val url = download.link("0.1.65")
                assertEquals(file, download.file)
                assertEquals("https://github.com/leezzou/tanuki/releases/download/v0.1.65/$file", url)
                assertTrue(AppUpdatePolicy.releaseAssetUrl(url, file))
                assertTrue(observed.add(url))
                assertFalse(url.contains("/latest/"))
            }
        }
        assertEquals(6, observed.size)
    }

    @Test fun armIsAnExplicitChoiceAndMacLabelsMatchTheHardware() {
        assertEquals("Apple 芯片", ComputerSystem.MAC.labelFor(ComputerCpu.ARM64))
        assertEquals("Intel", ComputerSystem.MAC.labelFor(ComputerCpu.X64))
        assertEquals("Windows ARM64", ComputerSystem.WINDOWS.labelFor(ComputerCpu.ARM64))
        assertEquals("Intel / AMD", ComputerSystem.WINDOWS.labelFor(ComputerCpu.X64))
        assertEquals("ARM64", ComputerSystem.LINUX.labelFor(ComputerCpu.ARM64))
        assertEquals("x64", ComputerSystem.LINUX.labelFor(ComputerCpu.X64))
    }

    @Test fun linkOnlyAcceptsReleaseVersionNames() {
        val download = ComputerDownload(ComputerSystem.WINDOWS, ComputerCpu.ARM64)
        assertTrue(download.link("0.1.66-rc.2").endsWith("/v0.1.66-rc.2/douya-host-windows-arm64.zip"))
        for (bad in listOf("", "latest", "v0.1.65", "../other", "0.1.65?query", "0.1.65#wrong", "0.1.65/other")) {
            assertTrue(runCatching { download.link(bad) }.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
