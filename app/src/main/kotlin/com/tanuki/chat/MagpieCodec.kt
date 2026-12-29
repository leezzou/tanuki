package com.tanuki.chat

import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** 只允许运行随 APK 签名安装的转换器。一个进程只处理一次请求，退出即释放所有上下文。 */
internal object MagpieCodec {
    const val MAX = 12 * 1024 * 1024
    val protocols = setOf("messages", "responses", "chat", "gemini")
    data class Wire(val protocol: String, val stream: Boolean, val bytes: ByteArray)
    private val slots = Semaphore(2)
    @Volatile private var executable: File? = null

    fun attach(nativeLibDir: String) {
        executable = File(nativeLibDir, "libdouya-magpie.so")
    }

    suspend fun prepare(
        mode: String, model: String, from: String, stream: Boolean, bytes: ByteArray,
    ): Wire = withContext(Dispatchers.IO) {
        require(from in protocols && ChannelAccess.valid(model) && bytes.size in 1..MAX)
        val file = checkNotNull(executable)
        check(file.isFile && file.canExecute())
        val header = JSONObject().put("version", 1).put("mode", mode).put("model", model)
            .put("from", from).put("stream", stream).toString() + "\n"
        withTimeout(15_000) {
            slots.withPermit {
                val process = ProcessBuilder(file.absolutePath).apply {
                    // 不继承 Android、CLI 或桌面测试环境变量，不打开 Magpie 配置和账号。
                    environment().apply {
                        clear()
                        put("HOME", "/dev/null")
                        put("MAGPIE_NO_ACCOUNTS", "1")
                        put("MAGPIE_NO_KEYCHAIN", "1")
                        put("GOMAXPROCS", "2")
                        put("GOMEMLIMIT", "96MiB")
                    }
                    redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                }.start()
                val watcher = streamTransport { process.destroyForcibly() }
                try {
                    ensureActive()
                    process.outputStream.use { it.write(header.toByteArray()); it.write(bytes) }
                    val wire = process.inputStream.buffered().use { readWire(it) }
                    check(process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0)
                    wire
                } finally {
                    watcher.close()
                    runCatching { process.inputStream.close() }
                    runCatching { process.outputStream.close() }
                }
            }
        }
    }

    internal fun readWire(input: InputStream): Wire {
        val header = buildString {
            while (true) {
                val c = input.read()
                if (c == 10) break
                require(length < 48 && c in 32..126)
                append(c.toChar())
            }
        }.split(' ')
        require(header.size == 3 && header[0] in protocols)
        val stream = header[1].toBooleanStrict()
        val size = header[2].toInt()
        require(size in 1..MAX)
        val data = ByteArray(size)
        var pos = 0
        while (pos < size) {
            val n = input.read(data, pos, size - pos)
            check(n > 0)
            pos += n
        }
        require(input.read() == -1)
        return Wire(header[0], stream, data)
    }
}
