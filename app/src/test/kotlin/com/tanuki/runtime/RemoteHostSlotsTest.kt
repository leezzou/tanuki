package com.tanuki.runtime

import java.io.IOException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

/** 只使用临时 AES 密钥和内存中的合成主机，不联网、不访问系统密钥库。 */
class RemoteHostSlotsTest {
    private class Memory : KeyValueStore {
        val data = mutableMapOf<String,String>()
        var before: (String) -> Unit = {}
        var after: (String) -> Unit = {}
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) {
            before(key)
            data[key] = value
            after(key)
        }
        override fun remove(key: String) {
            before(key)
            data.remove(key)
            after(key)
        }
        override fun clear() { data.clear() }
    }

    private class Fixture {
        val config = Memory()
        val known = Memory()
        val encrypted = Memory()
        val vault = AesGcmSecretVault(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(),encrypted)
        fun reopen(secrets: SecretVault = vault) = RemoteHostStorage(config,known,secrets)
        fun visible(): Pair<RemoteHostConfig?,String?> = reopen().let { it.load() to it.sourceProfileId() }
    }

    private val a = RemoteHostConfig("alpha.example.test",user = "alice",auth = RemoteAuthType.PASSWORD,
        password = "synthetic-a",sshOnly = true)
    private val relay = RemoteRelayPairing("relay.example.test",8443,"ICEiIyQlJicoKSorLC0uLw",
        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","303132333435363738393a3b3c3d3e3f")
    private val b = RemoteHostConfig("fixture-relay",sshPort = 2222,user = "bob",auth = RemoteAuthType.PRIVATE_KEY,
        privateKey = "-----BEGIN " + "PRIVATE KEY-----\nfixture\n-----END " + "PRIVATE KEY-----",
        passphrase = "synthetic-b",remoteDshPort = 4131,token = "fixture-token",relay = relay)

    @Test fun continuousVaultFailureDoesNotRequireWritingTheOldPasswordAgain() {
        val f = Fixture()
        f.reopen().save(a,"A")
        val unavailable = object : SecretVault by f.vault {
            override fun put(name: String,value: String): Unit = throw IOException("fixture")
            override fun remove(name: String): Unit = throw IOException("fixture")
        }
        var accepts = 0
        assertThrows(IOException::class.java) { f.reopen(unavailable).saveAndAccept(b,"B") { accepts++ } }
        assertEquals(0,accepts)
        assertEquals(a to "A",f.visible())
    }

    @Test fun callbackSeesWholeCandidateAndCanRejectWhileVaultIsUnavailable() {
        val f = Fixture()
        f.reopen().save(a,"A")
        val store = f.reopen()
        var calls = 0
        assertThrows(IOException::class.java) {
            store.saveAndAccept(b,"B") {
                calls++
                check(store.load() == b && store.sourceProfileId() == "B")
                f.encrypted.before = { throw IOException("fixture") }
                throw IOException("connection closed")
            }
        }
        assertEquals(1,calls)
        f.encrypted.before = {}
        assertEquals(a to "A",f.visible())
        assertTrue(f.encrypted.data.size > 2)
        store.trustFingerprint("other","fixture")
        store.clearConfig()
        assertTrue(f.encrypted.data.isEmpty() && f.config.data.isEmpty())
        assertEquals("fixture",store.knownFingerprint("other"))
        store.clear()
        assertTrue(f.known.data.isEmpty())
    }

    @Test fun everyPersistedIntermediateStateIsEitherTheWholePreviousOrTheWholeNextRecord() {
        val f = Fixture()
        val store = f.reopen()
        for ((next,source) in listOf(a to "A",b to "B",a.copy(user = "manual") to null,
            b.copy(relay = null,managed = true,installLatest = true,token = "") to "D")) {
            val previous = f.visible()
            var count = 0
            val snapshots = mutableListOf<Pair<RemoteHostConfig?,String?>>()
            val observe: (String) -> Unit = { count++; snapshots += f.visible() }
            f.config.after = observe
            f.encrypted.after = observe
            store.save(next,source)
            assertTrue(count > 4)
            assertTrue(snapshots.all { it == previous || it == (next to source) })
            assertEquals(next to source,f.visible())
        }
    }

    @Test fun faultsBeforeAndAfterEveryWriteKeepThePublishedIdentityAndCredentialsTogether() {
        for (after in listOf(false,true)) {
            var reached = 0
            for (at in 1..96) {
                val f = Fixture()
                f.reopen().save(a,"A")
                var calls = 0
                val fail: (String) -> Unit = { if (++calls == at) throw IOException("fixture") }
                if (after) { f.config.after = fail; f.encrypted.after = fail }
                else { f.config.before = fail; f.encrypted.before = fail }
                var accepted = false
                val saved = runCatching { f.reopen().saveAndAccept(b,"B") { accepted = true } }
                assertEquals(saved.isSuccess,accepted)
                assertEquals(if (accepted) b to "B" else a to "A",f.visible())
                if (calls < at) break
                reached++
            }
            assertTrue(reached > 12)
        }
    }

    @Test fun silentSecretOrSourceWriteFailureCannotPublishTheNewRecord() {
        for (source in listOf(false,true)) {
            val f = Fixture()
            f.reopen().save(a,"A")
            val vault = object : SecretVault by f.vault {
                override fun put(name: String,value: String) {
                    if (source || value != b.passphrase) f.vault.put(name,value)
                }
            }
            if (source) f.config.after = { if (f.config.data[it] == "B") f.config.data.remove(it) }
            assertTrue(runCatching { f.reopen(vault).save(b,"B") }.isFailure)
            assertEquals(a to "A",f.visible())
        }
    }

    @Test fun ambiguousCommitNeverDestroysEitherCompleteSlot() {
        val f = Fixture()
        f.reopen().save(a,"A")
        f.config.after = { key ->
            if (key == "activeSlot") {
                // 模拟内存指针已变但磁盘提交结果未知，甚至无法写回旧指针。
                f.config.before = { throw IOException("disk") }
                throw IOException("commit")
            }
        }
        assertThrows(IOException::class.java) { f.reopen().save(b,"B") }
        assertEquals(b to "B",f.visible())
        f.config.data["activeSlot"] = "0"
        assertEquals(a to "A",f.visible())
        f.config.data["activeSlot"] = "damaged"
        assertThrows(IllegalStateException::class.java) { f.reopen().load() }
        assertThrows(IllegalStateException::class.java) { f.reopen().sourceProfileId() }
        f.reopen().clearConfig()
        assertTrue(f.encrypted.data.isEmpty() && f.config.data.isEmpty())
    }

    @Test fun legacyUnmarkedCredentialsRemainReadableAndSuccessfulSwitchRetiresThem() {
        val f = Fixture()
        f.config.data.putAll(mapOf("host" to a.host,"user" to a.user,"auth" to "PASSWORD",
            "sshOnly" to "true","sourceProfileId" to "legacy"))
        f.vault.put("password",a.password)
        assertEquals(a to "legacy",f.visible())
        f.reopen().save(b.copy(password = "not-used"),"B")
        assertEquals(b to "B",f.visible())
        assertNull(f.vault.get("password"))
        f.reopen().save(a.copy(privateKey = b.privateKey,passphrase = b.passphrase)," ")
        assertEquals(a to null,f.visible())
        assertTrue(f.encrypted.data.keys.none { f.vault.get(it) in listOf(b.privateKey,b.passphrase,b.token,relay.token) })
        assertTrue(f.config.data.values.none { it == a.password || it == b.passphrase || it == relay.token })
    }
}
