package com.tanuki

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.UpdateState
import com.tanuki.runtime.cancelBatch
import com.tanuki.runtime.operationActive
import com.tanuki.update.UpdateManager
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 只使用临时目录、独立偏好和合成发行列表，阻塞读取不访问网络。 */
class VersionQueryCancellationTest {
    private fun isolated(block: suspend (RuntimeManager) -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val host = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(host.cacheDir.toPath(), "version-query-").toFile()
        val preferences = ConcurrentHashMap.newKeySet<String>()
        val fixture = object : ContextWrapper(host) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = dir
            override fun getCacheDir() = File(dir, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(dir, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(("${dir.name}-$name").also { preferences.add(it) }, mode)
            override fun startForegroundService(service: Intent) = ComponentName(packageName, "SyntheticService")
        }
        try {
            val manager = RuntimeManager(fixture)
            try {
                withTimeout(20_000) {
                    assertTrue(manager.awaitInitialized())
                    block(manager)
                }
            } finally {
                manager.scope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            preferences.forEach { host.deleteSharedPreferences(it) }
            RuntimeManager.deleteTree(dir)
        }
    }

    private fun metadata(version: String) = JSONObject()
        .put("dist-tags", JSONObject().put("latest", version))
        .put("versions", JSONObject().put(version, JSONObject().put("dist", JSONObject()
            .put("tarball", "https://registry.npmjs.org/dsh")
            .put("integrity", "sha512-synthetic"))))

    @Test fun cancelledBlockingResponseCannotReplaceACompletedList() = cancelledRead(fail = false)

    @Test fun lateIoErrorDoesNotTurnAnAcceptedCancellationIntoFailure() = cancelledRead(fail = true)

    private fun cancelledRead(fail: Boolean) = isolated { manager ->
        val published = mutableListOf<String>()
        val updates = UpdateManager(manager) { version, _ -> published += version }
        updates.checkVersions { metadata("1.0.0") }
        updates.awaitIdle()
        val saved = requireNotNull(manager.paths.read("releases.json"))
        val started = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        updates.checkVersions {
            started.complete(Unit)
            // 模拟已取消协程仍会读完的同步 HTTP 调用，不能换成可取消的挂起等待。
            check(finish.await(10, TimeUnit.SECONDS))
            if (fail) throw IOException("合成读取失败")
            metadata("2.0.0")
        }
        try {
            started.await()
            assertTrue(manager.cancelOperation(manager.state.value.cancelBatch))
        } finally {
            finish.countDown()
        }
        updates.awaitIdle()
        val state = manager.state.value
        assertEquals(UpdateState.UNCHECKED, state.update)
        assertEquals(true, state.failedOperation?.cancelled)
        assertFalse(state.operationActive)
        assertEquals("1.0.0", state.candidate)
        assertEquals("1.0.0", updates.releases.value.single().version)
        assertEquals(listOf("1.0.0"), published)
        assertEquals(saved, manager.paths.read("releases.json"))

        updates.checkVersions { metadata("3.0.0") }
        updates.awaitIdle()
        assertEquals(listOf("1.0.0", "3.0.0"), published)
        assertEquals("3.0.0", manager.state.value.candidate)
    }

    @Test fun publishingFirstClosesCancellationForThatBatch() = isolated { manager ->
        val publishing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val updates = UpdateManager(manager) { _, _ ->
            publishing.complete(Unit)
            finish.await()
        }
        updates.checkVersions { metadata("1.0.0") }
        try {
            publishing.await()
            val batch = manager.state.value.updateBatch
            assertTrue(batch > 0)
            assertFalse(manager.cancelOperation(batch))
        } finally {
            finish.complete(Unit)
        }
        updates.awaitIdle()
        assertEquals("1.0.0", manager.state.value.candidate)
        assertNotNull(manager.paths.read("releases.json"))
    }
}
