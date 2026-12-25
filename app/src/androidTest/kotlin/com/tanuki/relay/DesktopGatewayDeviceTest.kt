package com.tanuki.relay

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.web.DshAdminTransportAdapter
import com.tanuki.web.DshApprovalRequest
import com.tanuki.web.DshApprovalSession
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshNativeClient
import com.tanuki.web.DshSessionAdminClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.KeyStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅由 scripts/test-desktop-device.py 显式启动。没有真实账号、模型、手机运行时或共享文件参与。 */
class DesktopGatewayDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun stage(value: String) {
        instrumentation.sendStatus(2,Bundle().apply { putString("desktopStage",value) })
    }

    private fun scan(code: String, invert: Boolean): DesktopLink {
        val side = 640
        val bits = QRCodeWriter().encode(code,BarcodeFormat.QR_CODE,side,side)
        val bitmap = Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888)
        val colors = IntArray(side * side) {
            if (bits[it % side,it / side] xor invert) Color.BLACK else Color.WHITE
        }
        try {
            bitmap.setPixels(colors,0,side,0,0,side,side)
            val stream = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream))
            val bytes = stream.toByteArray()
            try {
                val decoded = pairImageText(bytes.inputStream())
                check(decoded == code)
                return (readComputerCode(decoded) as ComputerCode.Desktop).link
            } finally {
                bytes.fill(0)
            }
        } finally {
            colors.fill(0)
            bitmap.recycle()
        }
    }

    /** 仅单测将已解析的固定虚构内网地址送入受能力限制的 adb reverse。禁止任意目的地。 */
    private class Fixture(val port: Int, val gatewayPort: Int, val capability: ByteArray) {
        init {
            require(port in 49152..65535 && gatewayPort in 1..65535 && capability.size == 32)
        }
        val address = "192.168.20.17:$gatewayPort"
        private fun authorize(socket: Socket, operation: Int) {
            socket.soTimeout = 12000
            socket.getOutputStream().apply { write(capability); write(operation); flush() }
            check(socket.getInputStream().read() == 1)
        }

        fun control(operation: Int) {
            require(operation == 2 || operation == 3)
            Socket(Proxy.NO_PROXY).use {
                it.connect(InetSocketAddress("127.0.0.1",port),3000)
                authorize(it,operation)
            }
        }

        fun socket(): Socket = object : Socket(Proxy.NO_PROXY) {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                require(endpoint == desktopAddress(this@Fixture.address))
                super.connect(InetSocketAddress("127.0.0.1",this@Fixture.port),timeout)
                authorize(this,1)
            }
        }
    }

    @Test fun imagePairRealDesktopAndNativeChat(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        val run = args.getString("desktopRun").orEmpty()
        assumeTrue(args.getString("douyaFixture") == "isolated" && run.isNotEmpty())
        check(run.matches(Regex("[0-9a-f]{32}")))
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val path = File(context.cacheDir,"douya-desktop-$run.json")
        check(Files.isRegularFile(path.toPath(),NOFOLLOW_LINKS) && path.length() in 1..8192)
        val input = PairJson.parse(path.readText(),8192)
        check(input.text("run") == run && input.number("v") == 1L)
        check(path.delete())
        val fixture = Fixture(input.getInt("port"),input.getInt("gatewayPort"),decodeBytes(input.text("cap")))
        val alias = "douya.test.desktop.$run"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(!keys.containsAlias(alias))
        val directory = Files.createTempDirectory(context.cacheDir.toPath(),"desktop-qa-").toFile()
        fun hosts() = DesktopHosts(
            DesktopDisk({ directory }) { AndroidKeystoreVault(it,alias) },fixture::socket
        )
        try {
            val original = input.text("link")
            val local = "&a=127.0.0.1:${fixture.gatewayPort}"
            check(original.endsWith(local) && runCatching { readComputerCode(original) }.exceptionOrNull() is PairProblem)
            val code = original.removeSuffix(local) + "&a=" + fixture.address
            scan(code,true).use { check(it.name == "DouyaFixture") }
            val entry = scan(code,false).use { link ->
                check(link.name == "DouyaFixture" && link.fingerprint.length == 64 &&
                    link.addresses == listOf(fixture.address) && !link.hasRelay)
                stage("qr")
                check(hosts().list().isEmpty())
                hosts().pair(link).also { check(it.fingerprint == link.fingerprint) }
            }
            check(keys.containsAlias(alias))
            val record = directory.listFiles()!!.single().readText()
            check(!record.contains("DouyaFixture") && !record.contains(entry.key) &&
                !record.contains(code.substringAfter("&s=").substringBefore('&')))
            val service = hosts()
            check(service.list().single().id == entry.id)
            stage("keystore")
            val session = withTimeout(100000) {
                service.connect(entry.id).use { connection ->
                    stage("paired")
                    val gateway = connection.openChat()
                    val client = DshNativeClient(gateway)
                    check(client.sessions().getOrThrow().isEmpty())
                    val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call))
                    val id = admin.createSession().getOrThrow()
                    check(id.isNotBlank())
                    stage("created")
                    val ready = CompletableDeferred<Unit>()
                    val approvals = gateway.approvals(object : DshApprovalSession.Listener {
                        override fun onReady() { ready.complete(Unit) }
                        override fun onApproval(request: DshApprovalRequest) = Unit
                        override fun onCancel(eventId: String) = Unit
                        override fun onUnsupportedWaterfall(eventId: String) = Unit
                        override fun onDisconnected(message: String) = Unit
                    })
                    try {
                        approvals.connect()
                        withTimeout(3000) { ready.await() }
                        val first = withTimeout(10000) {
                            client.live(id).first { it !is DshLiveEvent.Connected }
                        }
                        check(first is DshLiveEvent.Snapshot)
                        stage("live")
                        check(admin.renameSession(id,"fixture-only").getOrThrow() == "fixture-only")
                        check(client.sessions().getOrThrow().any { it.id == id && it.title == "fixture-only" })
                    } finally {
                        approvals.close()
                    }
                    id
                }
            }
            hosts().connect(entry.id).use { connection ->
                val client = DshNativeClient(connection.openChat())
                check(client.sessions().getOrThrow().any { it.id == session && it.title == "fixture-only" })
                stage("reconnect")
                fixture.control(2)
                withTimeout(10000) { connection.disconnected() }
            }
            val denied = runCatching { service.connect(entry.id).use { } }.exceptionOrNull()
            check(denied is PairProblem && denied.message.orEmpty().contains("不再授权"))
            fixture.control(3)
            stage("revoked")
            service.forget(entry.id)
            check(hosts().list().isEmpty())
            check(runCatching { hosts().connect(entry.id).use { } }.isFailure)
            stage("forgotten")
        } finally {
            fixture.capability.fill(0)
            // 此目录和密钥从本次空白夹具创建，绝不清理应用原有记录或实际配对密钥。
            if (keys.containsAlias(alias)) keys.deleteEntry(alias)
            check(!keys.containsAlias(alias))
            for (item in directory.listFiles().orEmpty()) {
                check(item.name == "desktop-pairs.v1" ||
                    (item.name.startsWith("desktop-") && item.name.endsWith(".tmp")))
                check(item.delete())
            }
            check(directory.delete())
            stage("clean")
        }
    }
}
