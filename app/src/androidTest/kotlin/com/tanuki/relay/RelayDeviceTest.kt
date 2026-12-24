package com.tanuki.relay

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** 仅使用隔离的合成目录和测试二维码，不读取或覆盖设备上已配对的电脑。 */
class RelayDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun isolated() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
    }

    @Test fun keystoreAndAtomicSnapshots() {
        isolated()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "pairing-test").toFile()
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = directory
        }
        try {
            val mock = """{"name":"配对测试样本"}"""
            val disk = PairKeyStore(isolated)
            assertNull(disk.read())
            disk.write(mock)
            assertTrue(PairKeyStore(isolated).read() == mock)
            val data = directory.listFiles()!!.single()
            assertFalse(data.readText().contains("配对测试样本"))
            disk.write("{}")
            assertTrue(PairKeyStore(isolated).read() == "{}")
            data.writeText("意外截断的模拟数据")
            assertTrue(runCatching { PairKeyStore(isolated).read() }.isFailure)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun syntheticQrOnlyAndNoNetwork() {
        isolated()
        fun code(text: String, invert: Boolean): PairCode {
            val qr = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 440, 440)
            val bitmap = Bitmap.createBitmap(440, 440, Bitmap.Config.ARGB_8888)
            try {
                val colors = IntArray(440 * 440) {
                    if (qr[it % 440, it / 440] xor invert) Color.BLACK else Color.WHITE
                }
                bitmap.setPixels(colors, 0, 440, 0, 0, 440, 440)
                val out = ByteArrayOutputStream()
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                return pairCodeImage(out.toByteArray().inputStream())
            } finally {
                bitmap.recycle()
            }
        }
        val ticket = ByteArray(32) { it.toByte() }.encoded()
        for (invert in listOf(false, true)) {
            val qr = code("https://synthetic.invalid/pair#v1.$ticket", invert)
            assertEquals("https://synthetic.invalid", qr.origin)
            assertTrue(qr.ticket == ticket)
        }
        assertTrue(runCatching { code("https://synthetic.invalid/hello", false) }.isFailure)
        assertTrue(runCatching { pairCodeImage("损坏的数据".byteInputStream()) }.isFailure)
    }
}
