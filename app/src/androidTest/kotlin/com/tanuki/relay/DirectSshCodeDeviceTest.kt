package com.tanuki.relay

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.tanuki.runtime.ComputerTarget
import org.junit.Test
import java.io.ByteArrayOutputStream

/** 使用桌面脚本的合成输出，不创建连接，不访问相机、相册、剪贴板或真实账号。 */
class DirectSshCodeDeviceTest {
    @Test fun highDensityScreenshotUsesBothPolaritiesWithoutChangingPayload() {
        val seed = 108
        val text = buildString {
            append("douya-qr-fixture-")
            repeat(359) { j ->
                append((33 + Math.floorMod(101*seed*seed + 67*j + 11*seed*j + j*j*j,93)).toChar())
            }
        }
        val side = 640
        val bits = QRCodeWriter().encode(text,BarcodeFormat.QR_CODE,side,side)
        for (inverted in listOf(false,true)) {
            val pixels = IntArray(side * side) {
                if (bits[it%side,it/side] xor inverted) Color.BLACK else Color.WHITE
            }
            val bitmap = Bitmap.createBitmap(pixels,side,side,Bitmap.Config.ARGB_8888)
            try {
                val output = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,output))
                check(pairImageText(output.toByteArray().inputStream()) == text)
            } finally {
                bitmap.recycle()
                pixels.fill(0)
            }
        }
    }

    private val address = "ssh://guest@192.168.25.8:22"

    // scripts/douya-ssh.mjs 的 terminalCode(address)，与主机端校验相同的图案。
    private val rows = listOf(
        "                                     ",
        "                                     ",
        "    █▀▀▀▀▀█ ▀ ▄▄ ▄█▄▄ ▀   █▀▀▀▀▀█    ",
        "    █ ███ █  ██▀█▀▀██ ▀▀▄ █ ███ █    ",
        "    █ ▀▀▀ █ █▀█▀▀██▀▄█▀▀█ █ ▀▀▀ █    ",
        "    ▀▀▀▀▀▀▀ ▀▄█▄▀ █▄█▄█▄▀ ▀▀▀▀▀▀▀    ",
        "     █▀██▀▀▀▄▀ ▄█▀█▄▀ ▄▄▀▄▄▀█▄  █    ",
        "    █    ▀▀▄██▀ ▀▄█ █ █▄  ███ ▀ ▄    ",
        "      ▄█▄▄▀▄ ▄▄▄█▄▀▄▀▀▀▄█▄▄ ▄▀▀▀▄    ",
        "    ▄██▀▀█▀█▄▄ █▄█▀▀█ ▀ █▄██ █▀▀     ",
        "    █ ▀▀ ▄▀▄▄▄  ▀▄▄▄▄ ▀▄▀▀▄▀▄ █▀▄    ",
        "    █ ▀▀▀█▀██ █ ▀█▄ ▄ ▀▄  ▄ ▄   ▄    ",
        "    ▀     ▀ █ ▀██    █▀▀█▀▀▀█ █▀█    ",
        "    █▀▀▀▀▀█ █▀██  █▀ █▄██ ▀ █  █▄    ",
        "    █ ███ █ █ ██▄ ▄█▀▄▄▄▀▀▀▀▀██ ▀    ",
        "    █ ▀▀▀ █ █▀██▀ ██▀ ▀█▄▄█ ▀ ▀█     ",
        "    ▀▀▀▀▀▀▀  ▀  ▀▀ ▀▀▀▀  ▀   ▀▀      ",
        "                                     ",
        "                                     "
    )

    @Test fun cliQrInBothThemesAndPastedLinkShareTheLoginForm() {
        val pasted = readComputerCode(" $address\r\n") as ComputerCode.DirectSsh
        check(pasted.link == address)
        for (dark in listOf(false, true)) {
            val scale = 12
            val width = rows.first().length * scale
            val height = rows.size * 2 * scale
            val colors = IntArray(width * height) { i ->
                val x = i % width / scale
                val y = i / width / scale
                val bits = " ▀▄█".indexOf(rows[y / 2][x])
                check(bits >= 0)
                val ink = bits and (1 shl (y % 2)) != 0
                if (ink xor dark) Color.BLACK else Color.WHITE
            }
            val bitmap = Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
            val image = try {
                val buffer = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
                buffer.toByteArray()
            } finally {
                colors.fill(0)
                bitmap.recycle()
            }
            try {
                val decoded = readComputerCode(pairImageText(image.inputStream())) as ComputerCode.DirectSsh
                check(decoded.link == pasted.link)
                val parsed = checkNotNull(ComputerTarget.parse(decoded.link))
                check(parsed.host == "192.168.25.8" && parsed.user == "guest" && parsed.port == 22)
            } finally {
                image.fill(0)
            }
        }
    }
}
