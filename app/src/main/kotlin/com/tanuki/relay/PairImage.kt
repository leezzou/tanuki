package com.tanuki.relay

import android.graphics.BitmapFactory
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 用户选中的图片只在本次识别期间留在内存。不请求图库权限，不写入缓存或配对记录。 */
internal fun pairCodeImage(stream: InputStream): PairCode = PairCode.read(pairImageText(stream), System.currentTimeMillis())

internal fun pairImageText(stream: InputStream): String {
    val out = ByteArrayOutputStream()
    val bytes = ByteArray(8192)
    while (true) {
        val count = stream.read(bytes)
        if (count < 0) break
        pairRequire(out.size() + count <= 8 * 1024 * 1024, "图片大于 8 MB，请先裁剪配对码")
        out.write(bytes, 0, count)
    }
    val image = out.toByteArray()
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        pairRequire(bounds.outWidth in 32..12000 && bounds.outHeight in 32..12000, "请选一张清晰的配对码图片")
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size, options)
            ?: throw PairProblem("无法读取这张图片，请换一张")
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        try {
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        } finally {
            bitmap.recycle()
        }
        val source = RGBLuminanceSource(width, height, pixels)
        pixels.fill(0)
        return pairCodePixels(source) ?: throw PairProblem("没找到配对码，请先裁剪图片或改用扫码")
    } finally {
        image.fill(0)
    }
}

/** 先检测普通照片。规整的高密度截图还可以按完整方格读取，避免把正文中的图案误认作定位点。 */
internal fun pairCodePixels(source: LuminanceSource): String? {
    val attempts = listOf(DecodeHintType.TRY_HARDER,DecodeHintType.PURE_BARCODE)
    for (input in listOf(source,source.invert())) {
        val bitmap = BinaryBitmap(HybridBinarizer(input))
        for (hint in attempts) {
            try {
                return QRCodeReader().decode(bitmap,mapOf(hint to true)).text
            } catch (_: com.google.zxing.ReaderException) {
                // 未读到有效的二维码，换一种取样方式。后续仍需核对协议、地址和主机身份。
            }
        }
    }
    return null
}
