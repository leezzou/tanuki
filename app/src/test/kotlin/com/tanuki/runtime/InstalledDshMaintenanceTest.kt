package com.tanuki.runtime

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InstalledDshMaintenanceTest {
    private val old = "0.2.1-rc.5"

    @Test fun bareNodeAndStaleMetadataDoNotStartDshChecksOrPluginDownloads() {
        val engines = Files.createTempDirectory("engines-").toFile()
        try {
            assertNull(installedDshForMaintenance(engines, JSONObject()))
            val meta = JSONObject().put("ready", true).put("dsh", old)
            assertNull(installedDshForMaintenance(engines, meta))
            val root = File(engines, old).apply { check(mkdir()) }
            val binary = File(root, "node_modules/@deepseek-ai/dsh/lib/bin.js")
            check(binary.parentFile!!.mkdirs())
            binary.writeText("synthetic")
            assertNull(installedDshForMaintenance(engines, meta))
            File(root, ".installed").writeText("installed")
            assertEquals(old, installedDshForMaintenance(engines, meta))
            assertNull(installedDshForMaintenance(engines, JSONObject().put("dsh", old)))
            assertNull(installedDshForMaintenance(engines, JSONObject().put("ready", true).put("dsh", "../$old")))
            check(binary.delete())
            val link = Files.createSymbolicLink(binary.toPath(), File(root, ".installed").toPath())
            try { assertNull(installedDshForMaintenance(engines, meta)) } finally { Files.delete(link) }
        } finally { engines.deleteRecursively() }
    }
}
