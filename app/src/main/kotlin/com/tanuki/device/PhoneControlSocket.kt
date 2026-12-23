package com.tanuki.device

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.util.AtomicFile
import com.tanuki.runtime.Paths
import com.tanuki.storage.PhoneFileIntegration
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID

/** Android 抽象本机套接字，无 TCP 监听、端口转发或外网入口。仅接收当前授权来源的 UID。 */
internal class PhoneControlSocket(
    private val shell: Boolean,
    private val action: suspend (String?) -> JSONObject,
) {
    val address = "tanuki-control-" + UUID.randomUUID()
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var current: LocalSocket? = null

    fun start() {
        val listener = LocalServerSocket(address)
        server = listener
        Thread({
            while (server === listener) {
                val next = try { listener.accept() } catch (_: Exception) { break }
                next.use { connection ->
                    current = connection
                    try {
                        if (server !== listener) return@use
                        connection.soTimeout = 4000
                        if (connection.peerCredentials.uid != (if (shell) 2000 else Process.myUid())) return@use
                        val ref = PhoneControlPolicy.parse(request(connection.inputStream))
                        if (server !== listener) return@use
                        val response = runBlocking { action(ref) }
                        if (server === listener) connection.outputStream.write((response.toString() + "\n").toByteArray())
                    } catch (_: Exception) {
                        runCatching { connection.outputStream.write("{\"error\":\"request_refused\"}\n".toByteArray()) }
                    } finally { current = null }
                }
            }
        }, "tanuki-control").apply { isDaemon = true; start() }
    }

    private fun request(input: InputStream): String = buildString {
        while (length < 24) {
            val value = input.read()
            if (value == 10) return@buildString
            require(value in 32..126)
            append(value.toChar())
        }
        error("invalid_request")
    }

    fun close() {
        val listener = server
        server = null
        runCatching { current?.close() }
        runCatching { listener?.close() }
    }
}

/** 只写入已绑定的本机工具目录，不向用户项目、远程主机或终端日志写入连接信息。 */
internal object PhoneControlAssets {
    private var published: String? = null

    @Synchronized fun publish(context: Context, paths: Paths, address: String) {
        val dir = PhoneFileIntegration.directory(paths)
        check(dir.isDirectory && !Files.isSymbolicLink(dir.toPath()))
        val client = context.assets.open("device/phone-control.mjs").use { it.readBytes() }
        atomic(File(dir, "phone-control.mjs"), client)
        atomic(File(dir, "control-address"), address.toByteArray())
        published = address
    }

    /** 迟到的撤销不能清理下一次用户授权。即使进程异常退出，旧地址也没有监听者。 */
    @Synchronized fun clear(paths: Paths, address: String) {
        if (address != published) return
        published = null
        val dir = PhoneFileIntegration.directory(paths)
        if (!Files.isSymbolicLink(dir.toPath())) runCatching {
            Files.deleteIfExists(File(dir, "control-address").toPath())
        }
    }

    private fun atomic(file: File, content: ByteArray) {
        check(listOf(file, File(file.path + ".bak"), File(file.path + ".new")).none { Files.isSymbolicLink(it.toPath()) })
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            Os.fchmod(output.fd, 384)
            output.write(content)
            atomic.finishWrite(output)
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
    }
}

/** 供用户在已授权的 ADB shell 或 Shizuku rish 内运行。不可传入任意命令或目标应用。 */
object PhoneControlCli {
    @JvmStatic fun main(args: Array<String>) {
        try {
            require(args.size in 2..3 && args[0].matches(Regex("tanuki-control-[a-f0-9-]{36}")))
            val command = args.drop(1).joinToString(" ")
            PhoneControlPolicy.parse(command)
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(args[0], LocalSocketAddress.Namespace.ABSTRACT))
                socket.soTimeout = 25000
                socket.outputStream.write((command + "\n").toByteArray())
                val reply = socket.inputStream.bufferedReader().readLine() ?: error("closed")
                println(JSONObject(reply).toString())
            }
        } catch (_: Exception) {
            println("{\"error\":\"control_unavailable\"}")
        }
    }
}
