package com.tanuki.agents

import com.tanuki.runtime.AesGcmSecretVault
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

/** 仅用内存随机测试密钥；不会打开应用的任何凭据库。 */
class RecoveryJournalTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
    private fun journal() = RecoveryJournal { AesGcmSecretVault(key,it) }
    private val name = "douya-project-" + "a".repeat(32)
    private val root = listOf(1L,2L,1L,3L)
    private val original = listOf(1L,6L)
    private val staged = listOf(1L,7L)
    private val before = "旧文本 🌱\n".toByteArray()
    private val after = "新文本 🌱\n".toByteArray()

    private fun record(path: String = "src/example.kt") = journal().seal(
        name,ProjectRevision("示例项目",path,before.toString(Charsets.UTF_8),emptyList(),
            root.chunked(2) + listOf(listOf(1L,4L),listOf(1L,5L),original)),staged,after
    )

    @Test fun encryptedEvidenceSurvivesRestartButNeitherTextNorLocationIsStoredInClear() {
        val encrypted = record()
        val stored = encrypted.toString(Charsets.UTF_8)
        for (value in listOf("示例项目","src/example.kt","旧文本","新文本",name))
            assertFalse(stored.contains(value))
        val restarted = journal()
        val item = checkNotNull(restarted.classify(name,root,original,before,encrypted))
        assertEquals("original",item.kind)
        assertEquals("示例项目",item.project)
        assertEquals("src/example.kt",item.path)
        assertEquals("staged",restarted.classify(name,root,staged,after,encrypted)?.kind)
    }

    @Test fun missingKeyMissingProofChangedIdentityOrChangedBytesLoseAttribution() {
        val encrypted = record()
        val other = RecoveryJournalTest().journal()
        assertNull(other.classify(name,root,original,before,encrypted))
        val restarted = journal()
        assertNull(restarted.classify(name,root,original,before,null))
        assertNull(restarted.classify(name,root,original,before,ByteArray(16385)))
        assertNull(restarted.classify(name,root,original,before,encrypted.copyOf().apply { this[7] = 0 }))
        assertNull(restarted.classify("douya-project-" + "b".repeat(32),root,original,before,encrypted))
        assertNull(restarted.classify(name,root.reversed(),original,before,encrypted))
        assertNull(restarted.classify(name,root,staged,before,encrypted))
        assertNull(restarted.classify(name,root,original,after,encrypted))
        assertNull(restarted.classify(name,root,listOf(1L,8L),before,encrypted))
        assertEquals("original",restarted.classify(name,root,original,before,encrypted)?.kind)
    }

    @Test fun invalidPathsAndUnavailableKeystoreCannotProduceAnUnprotectedReceipt() {
        for (path in listOf("../x","/tmp/x",".config/x","src/key.pem","src/\u202ex")) {
            assertThrows(IllegalArgumentException::class.java) { record(path) }
        }
        val closed = RecoveryJournal { error("不可用") }
        assertNull(closed.classify(name,root,original,before,record()))
        val revision = ProjectRevision("demo","file.txt","test",emptyList(),
            root.chunked(2) + listOf(listOf(1L,5L),original))
        assertThrows(IllegalStateException::class.java) { closed.seal(name,revision,staged,after) }
    }
}
