package com.tanuki

import com.tanuki.runtime.*
import java.io.IOException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

/** 只向内存存储注入写入故障。每一步都用另一读取者重开连接库，检查可见记录。 */
class RemoteProfileCommitTest {
    private class Memory : KeyValueStore {
        val values = mutableMapOf<String,String>()
        var before: (String) -> Unit = {}
        var after: (String) -> Unit = {}
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) {
            before(key)
            values[key] = value
            after(key)
        }
        override fun remove(key: String) {
            before(key)
            values.remove(key)
            after(key)
        }
        override fun clear() { values.clear() }
    }

    private class Fixture {
        val config = Memory()
        val encrypted = Memory()
        val vault = AesGcmSecretVault(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(), encrypted)
        fun reopen() = RemoteHostProfileStore(config,vault)
        val profiles = reopen()
    }

    private val a = RemoteHostConfig("alpha.example.test", user="one", auth=RemoteAuthType.PASSWORD,
        password="synthetic-a", token="synthetic-service-a")
    private val b = a.copy(host="beta.example.test", sshPort=2222, user="two",
        password="synthetic-b",token="synthetic-service-b")
    private val key = "-----BEGIN " + "PRIVATE KEY-----\nfixture\n-----END " + "PRIVATE KEY-----"
    private val relay = RemoteRelayPairing("relay.example.test", 8443, "ICEiIyQlJicoKSorLC0uLw",
        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", "303132333435363738393a3b3c3d3e3f")

    @Test fun interruptedProfileEditDoesNotBindNewPasswordToOldHost() {
        val f = Fixture()
        val original = f.profiles.save("A",a)
        f.profiles.activate(original.id)
        f.config.before = { throw IOException("synthetic") }
        assertTrue(runCatching { f.profiles.save("B",b,original.id) }.isFailure)
        val reopened = f.reopen()
        assertEquals(original.id,reopened.activeId())
        assertEquals(original,reopened.load(original.id))
    }

    @Test fun eachVisibleSnapshotAlwaysContainsAnEntireOldOrNewRecord() {
        val f = Fixture()
        var previous = f.profiles.save("A",a)
        val second = f.profiles.save("other",b)
        val target = b.copy(auth=RemoteAuthType.PRIVATE_KEY, password="", privateKey=key,
            passphrase="synthetic-phrase",relay=relay)
        for ((index, config) in listOf(b,target,a.copy(sshOnly=true,token=""),target,a).withIndex()) {
            val next = RemoteHostProfile(previous.id,"step-$index",config)
            var inconsistent = false
            val reader = f.reopen()
            val inspect: (String) -> Unit = {
                val visible = runCatching { reader.load(previous.id) }.getOrNull()
                if (visible != previous && visible != next) inconsistent = true
            }
            f.config.after = inspect
            f.encrypted.after = inspect
            assertEquals(next,f.profiles.save(next.name,config,previous.id))
            assertFalse("修改中的连接不得暴露混合记录",inconsistent)
            assertEquals(next,reader.load(previous.id))
            assertEquals(second,reader.load(second.id))
            previous = next
        }
        f.config.after = {}
        f.encrypted.after = {}
        assertTrue(f.config.values.values.none { it.contains("synthetic") || it.contains("PRIVATE KEY") })
        f.profiles.delete(previous.id)
        f.profiles.delete(second.id)
        assertTrue(f.encrypted.values.isEmpty() && f.config.values.isEmpty())
    }

    @Test fun failuresBeforeAndAfterEachCommitNeverMixIdentityOrKeepPartiallyAppliedLogin() {
        for (after in listOf(false,true)) {
            var tested = 0
            for (at in 1..100) {
                val f = Fixture()
                val previous = f.profiles.save("A",a)
                val next = RemoteHostProfile(previous.id,"B",b)
                var n = 0
                val inject: (String) -> Unit = {
                    if (++n == at) throw IOException("synthetic")
                }
                if (after) { f.config.after = inject; f.encrypted.after = inject }
                else { f.config.before = inject; f.encrypted.before = inject }
                val saved = runCatching { f.profiles.save("B",b,previous.id) }
                val visible = f.reopen().load(previous.id)
                assertEquals(if (saved.isSuccess) next else previous,visible)
                if (n < at) break
                tested++
            }
            assertTrue(tested > 0)
        }
    }

    @Test fun brokenSelectionDoesNotFallBackToDifferentCredentials() {
        val f = Fixture()
        val saved = f.profiles.save("A",a)
        val other = f.profiles.save("B",b)
        f.config.putString("p.${saved.id}.slot","damaged")
        val reopened = f.reopen()
        assertNull(runCatching { reopened.load(saved.id) }.getOrNull())
        assertEquals(listOf(other),reopened.list())
    }

    @Test fun failedReadbackNeverPublishesAnUnusableRecord() {
        val f = Fixture()
        val old = f.profiles.save("A",a)
        val incomplete = object : SecretVault by f.vault {
            override fun put(name: String, value: String) {
                if (value != b.password) f.vault.put(name,value)
            }
        }
        val store = RemoteHostProfileStore(f.config,incomplete)
        assertTrue(runCatching { store.save("B",b,old.id) }.isFailure)
        assertEquals(old,f.reopen().load(old.id))
    }

    @Test fun successfulAuthenticationChangeRemovesUnusedMaterialAndPreservesActivation() {
        val f = Fixture()
        val old = f.profiles.save("A",a)
        f.profiles.activate(old.id)
        val changed = f.profiles.save("B",b.copy(privateKey=key,passphrase="unused"),old.id)
        assertEquals(b,changed.config)
        assertEquals(b,f.reopen().load(old.id)?.config)
        assertEquals(old.id,f.reopen().activeId())
        assertTrue(f.encrypted.values.keys.none { f.vault.get(it) == a.password || f.vault.get(it) == a.token })
    }
}
