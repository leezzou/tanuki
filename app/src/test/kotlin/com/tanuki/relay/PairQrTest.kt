package com.tanuki.relay

import com.google.zxing.BarcodeFormat
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test

class PairQrTest {
    // 在固定版本的识别库上，部分密集图案会被当成对齐标记，普通检测会遗漏整张清晰原图。
    private fun sample(seed: Int) = buildString {
        append("douya-qr-fixture-")
        repeat(290 + seed % 21 * 23) { j ->
            append((33 + Math.floorMod(101*seed*seed + 67*j + 11*seed*j + j*j*j,93)).toChar())
        }
    }

    @Test fun denseCodesSurviveBothBackgrounds() {
        for (seed in listOf(108,125,132,272,300,347,372,374,378,397,417,447)) {
            val text = sample(seed)
            val side = 640
            val bits = QRCodeWriter().encode(text,BarcodeFormat.QR_CODE,side,side)
            val pixels = IntArray(side*side) { if (bits[it % side,it / side]) -16777216 else -1 }
            val source = RGBLuminanceSource(side,side,pixels)
            assertEquals(text,pairCodePixels(source))
            assertEquals(text,pairCodePixels(source.invert()))
        }
    }

    @Test fun blankAndClippedImagesCannotInventAPairing() {
        val white = RGBLuminanceSource(96,96,IntArray(96*96) { -1 })
        assertNull(pairCodePixels(white))
        assertNull(pairCodePixels(white.invert()))
        val bits = QRCodeWriter().encode(sample(108),BarcodeFormat.QR_CODE,640,640)
        val cut = RGBLuminanceSource(320,640,IntArray(320*640) { if (bits[it%320,it/320]) -16777216 else -1 })
        assertNull(pairCodePixels(cut))
    }
}
