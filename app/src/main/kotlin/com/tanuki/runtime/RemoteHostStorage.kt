package com.tanuki.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 简单键值存储抽象，便于 JVM 测试；生产实现落在应用私有 SharedPreferences。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
    fun clear()
}

/** 一次落盘两个可见指针，不能退回两个依次执行的单键写入。 */
interface SelectionStore : KeyValueStore {
    fun putSelections(key: String, value: String, other: String, selected: String)
}

// commit() 的返回值必须检查，不能只用 apply；因此保留同步写入并豁免 UseKtx 风格告警。
@SuppressLint("UseKtx")
class SharedPreferencesKeyValueStore(private val preferences: SharedPreferences) : SelectionStore {
    override fun putSelections(key: String, value: String, other: String, selected: String) {
        check(preferences.edit().putString(key, value).putString(other, selected).commit()) {
            "电脑连接未能同时保存"
        }
    }

    override fun getString(key: String): String? = preferences.getString(key, null)

    override fun putString(key: String, value: String) {
        check(preferences.edit().putString(key, value).commit()) { "远程主机设置保存失败" }
    }

    override fun remove(key: String) {
        check(preferences.edit().remove(key).commit()) { "远程主机设置删除失败" }
    }

    /** 一次提交仅删除列出的键，不能清空同一文件里的活动槽或其他设置。 */
    internal fun removeKeys(keys: List<String>) {
        val editor = preferences.edit()
        keys.forEach { editor.remove(it) }
        check(editor.commit()) { "远程主机设置删除失败" }
    }

    override fun clear() {
        check(preferences.edit().clear().commit()) { "远程主机设置清理失败" }
    }
}

/** 凭据存储抽象；get 返回 null 表示不存在或无法解密，不能回退明文。 */
interface SecretVault {
    fun put(name: String, value: String)
    fun get(name: String): String?
    // 用量和设置需要区分“未保存”与“无法解密”，不能把损坏的记录当成空值覆盖。
    fun getStrict(name: String): String? = get(name)
    fun remove(name: String)
}

internal object SecretCipher {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun encrypt(key: SecretKey, plaintext: String): String {
        // Android Keystore 的 setRandomizedEncryptionRequired(true) 要求由 provider 生成 IV；
        // 调用方显式传 GCMParameterSpec 会抛异常，因此加密后读取 cipher.iv 一并保存。
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        if (iv.size != IV_BYTES) throw IllegalStateException("AES-GCM IV 长度异常")
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder().withoutPadding()
        return encoder.encodeToString(iv) + "." + encoder.encodeToString(ciphertext)
    }

    fun decrypt(key: SecretKey, stored: String): String? = runCatching {
        val separator = stored.indexOf('.')
        if (separator <= 0 || separator == stored.lastIndex) return null
        val decoder = Base64.getDecoder()
        val iv = decoder.decode(stored.substring(0, separator))
        val ciphertext = decoder.decode(stored.substring(separator + 1))
        if (iv.size != IV_BYTES || ciphertext.isEmpty()) return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }.getOrNull()
}

/** 测试可用的 AES-GCM 凭据存储；生产密钥来自 Android Keystore。 */
class AesGcmSecretVault(private val key: SecretKey, private val backing: KeyValueStore) : SecretVault {
    override fun put(name: String, value: String) = backing.putString(name, SecretCipher.encrypt(key, value))

    override fun get(name: String): String? = backing.getString(name)?.let { SecretCipher.decrypt(key, it) }
    override fun getStrict(name: String): String? = backing.getString(name)?.let {
        checkNotNull(SecretCipher.decrypt(key, it)) { "本机记录无法解密" }
    }

    override fun remove(name: String) {
        backing.remove(name)
    }
}

/**
 * 凭据只以 Android Keystore 中的 AES-256-GCM 密钥加密后落盘。
 * Keystore 不可用时直接失败，绝不降级为明文或普通 SharedPreferences。
 */
class AndroidKeystoreVault(private val backing: KeyValueStore, private val alias: String = KEY_ALIAS) : SecretVault {
    private val key: SecretKey by lazy { loadOrCreateKey() }

    override fun put(name: String, value: String) = backing.putString(name, SecretCipher.encrypt(key, value))

    override fun get(name: String): String? = backing.getString(name)?.let { SecretCipher.decrypt(key, it) }
    override fun getStrict(name: String): String? = backing.getString(name)?.let {
        checkNotNull(SecretCipher.decrypt(key, it)) { "本机记录无法解密" }
    }

    override fun remove(name: String) {
        backing.remove(name)
    }

    /** 只删指定旧槽的密文，清理时不依赖密钥库可用，也不删除共享密钥。 */
    internal fun removeKeys(keys: List<String>) {
        if (backing is SharedPreferencesKeyValueStore) backing.removeKeys(keys)
        else keys.forEach { runCatching { backing.remove(it) } }
    }

    @Synchronized
    private fun loadOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "tanuki.remote-host.credentials.v1"
    }
}

/**
 * 远程主机配置持久化：主机/端口/用户名等非敏感字段放私有 SharedPreferences，
 * 密码、私钥、口令和 token 只经 [SecretVault] 加密保存；主机公钥指纹单独保存。
 */
class RemoteHostStorage @JvmOverloads constructor(
    private val config: KeyValueStore,
    private val knownHosts: KeyValueStore,
    private val vault: SecretVault,
    private val profiles: RemoteHostProfileStore? = null
) {
    // 旧版本没有槽标记，只有原始主机字段存在时才使用无前缀记录。
    // 不根据解密结果或其他槽是否可读猜测当前主机，避免把凭据发给错误目标。
    private fun activePrefix(): String? = when (profiles?.connectionSlot() ?: config.getString(KEY_SLOT)) {
        null -> config.getString(KEY_HOST)?.let { PRIMARY }
        EMPTY -> null
        "0" -> PRIMARY
        "1" -> ALTERNATE
        else -> error("远程主机设置版本无法识别，请重新配置")
    }

    private fun select(prefix: String?, change: ProfileSelection? = null, restoring: Boolean = false) {
        val code = when (prefix) {
            PRIMARY -> "0"
            ALTERNATE -> "1"
            null -> EMPTY
            else -> error("远程主机设置版本无法识别，请重新配置")
        }
        if (profiles != null) {
            profiles.selectConnection(code, change, restoring)
        } else {
            check(change == null)
            config.putString(KEY_SLOT, code)
            check(config.getString(KEY_SLOT) == code) { "远程主机设置保存失败" }
        }
    }

    fun load(): RemoteHostConfig? = synchronized(recordLock) { activePrefix()?.let { read(it) } }

    private fun read(prefix: String, verify: Boolean = false): RemoteHostConfig? {
        fun field(key: String) = config.getString(prefix + key)
        fun secret(key: String, expected: Boolean): String {
            if (!verify) return runCatching { vault.get(prefix + key) }.getOrNull().orEmpty()
            val value = vault.get(prefix + key)
            check((value != null) == expected) { "远程主机设置保存失败" }
            return value.orEmpty()
        }
        val host = field(KEY_HOST) ?: return null
        val user = field(KEY_USER) ?: return null
        val auth = runCatching { RemoteAuthType.valueOf(field(KEY_AUTH).orEmpty()) }
            .getOrDefault(RemoteAuthType.PRIVATE_KEY)
        val mode = field(KEY_MODE) ?: MODE_DIRECT
        val relay = if (mode == MODE_RELAY) {
            val relayHost = field(KEY_RELAY_HOST)
                ?: throw IllegalStateException("中继配对信息不完整；请清除远程主机配置后重新配对")
            val relayPort = field(KEY_RELAY_PORT)?.toIntOrNull()
                ?: throw IllegalStateException("中继配对信息不完整；请清除远程主机配置后重新配对")
            val room = field(KEY_RELAY_ROOM)
                ?: throw IllegalStateException("中继配对信息不完整；请清除远程主机配置后重新配对")
            val hostId = field(KEY_RELAY_HOST_ID)
                ?: throw IllegalStateException("中继配对信息不完整；请清除远程主机配置后重新配对")
            val relayToken = runCatching { vault.get(prefix + SECRET_RELAY_TOKEN) }.getOrNull()
                ?: throw IllegalStateException("中继配对密钥无法解密；请重新配对")
            RemoteRelayPairing(
                relayHost = relayHost,
                relayPort = relayPort,
                roomId = room,
                token = relayToken,
                hostId = hostId,
                certPin = field(KEY_RELAY_PIN).orEmpty()
            ).also { pairing ->
                pairing.validationError()?.let { throw IllegalStateException("中继配对信息无效：$it") }
            }
        } else {
            null
        }
        return RemoteHostConfig(
            host = host,
            sshPort = field(KEY_SSH_PORT)?.toIntOrNull() ?: 22,
            user = user,
            auth = auth,
            password = secret(SECRET_PASSWORD, auth == RemoteAuthType.PASSWORD),
            privateKey = secret(SECRET_PRIVATE_KEY, auth == RemoteAuthType.PRIVATE_KEY),
            passphrase = secret(SECRET_PASSPHRASE, auth == RemoteAuthType.PRIVATE_KEY),
            managed = field(KEY_MANAGED) == "true",
            installLatest = field(KEY_INSTALL_LATEST) == "true",
            sshOnly = field(KEY_SSH_ONLY) == "true",
            remoteDshPort = field(KEY_REMOTE_DSH_PORT)?.toIntOrNull() ?: 3080,
            token = secret(SECRET_TOKEN, true),
            relay = relay
        )
    }

    fun save(value: RemoteHostConfig, sourceProfileId: String? = null) =
        saveAndAccept(value, sourceProfileId) {}

    /** 先完整暂存另一槽，发布后立刻复核连接。回调拒绝时不依赖密钥库重新加密原件。 */
    internal fun saveAndAccept(
        value: RemoteHostConfig, sourceProfileId: String?, change: ProfileSelection? = null, accept: () -> Unit
    ) {
        synchronized(recordLock) {
            if (change != null) check(profiles === change.owner && sourceProfileId == change.id)
            val prior = activePrefix()
            val next = if (prior == PRIMARY) ALTERNATE else PRIMARY
            val source = sourceProfileId?.takeUnless { it.isBlank() }
            val clean = storedConfig(value)
            // 第一次保存用原有字段名；先显式标空，防止暂存内容被当作旧版记录。
            if (prior == null) select(null)
            try {
                write(next, clean, source)
                check(read(next, verify = true) == clean && config.getString(next + KEY_SOURCE_PROFILE) == source) {
                    "远程主机设置保存失败"
                }
            } catch (failure: Exception) {
                discard(next)
                throw failure
            }
            try {
                select(next, change)
                accept()
                trustVersion = Any()
            } catch (failure: Exception) {
                // SharedPreferences 的 commit 失败时，内存值仍可能已变。标记恢复不确定时保留两套完整记录。
                if (runCatching { select(prior, change, restoring = true) }.isSuccess) discard(next)
                throw failure
            }
            // 此时控制器已经接替原连接，清理失败不能再触发连接回滚。
            if (prior != null) discard(prior)
        }
    }

    private fun write(prefix: String, value: RemoteHostConfig, sourceProfileId: String?) {
        config.remove(prefix + KEY_HOST)
        vault.put(prefix + SECRET_TOKEN, value.token)
        when (value.auth) {
            RemoteAuthType.PASSWORD -> {
                vault.put(prefix + SECRET_PASSWORD, value.password)
                vault.remove(prefix + SECRET_PRIVATE_KEY)
                vault.remove(prefix + SECRET_PASSPHRASE)
            }
            RemoteAuthType.PRIVATE_KEY -> {
                vault.put(prefix + SECRET_PRIVATE_KEY, value.privateKey)
                vault.put(prefix + SECRET_PASSPHRASE, value.passphrase)
                vault.remove(prefix + SECRET_PASSWORD)
            }
        }
        // 中途保存失败时也不能让新主机沿用旧主机的安装选择。
        config.remove(prefix + KEY_INSTALL_LATEST)
        config.putString(prefix + KEY_SSH_PORT, value.sshPort.toString())
        config.putString(prefix + KEY_USER, value.user)
        config.putString(prefix + KEY_AUTH, value.auth.name)
        config.putString(prefix + KEY_REMOTE_DSH_PORT, value.remoteDshPort.toString())
        config.putString(prefix + KEY_MANAGED, value.managed.toString())
        config.putString(prefix + KEY_SSH_ONLY, value.sshOnly.toString())
        val relay = value.relay
        if (relay == null) {
            config.putString(prefix + KEY_MODE, MODE_DIRECT)
            vault.remove(prefix + SECRET_RELAY_TOKEN)
            listOf(KEY_RELAY_HOST, KEY_RELAY_PORT, KEY_RELAY_ROOM, KEY_RELAY_HOST_ID, KEY_RELAY_PIN).forEach {
                config.remove(prefix + it)
            }
        } else {
            vault.put(prefix + SECRET_RELAY_TOKEN, relay.token)
            config.putString(prefix + KEY_RELAY_HOST, relay.relayHost)
            config.putString(prefix + KEY_RELAY_PORT, relay.relayPort.toString())
            config.putString(prefix + KEY_RELAY_ROOM, relay.roomId)
            config.putString(prefix + KEY_RELAY_HOST_ID, relay.hostId)
            config.putString(prefix + KEY_RELAY_PIN, relay.certPin)
            config.putString(prefix + KEY_MODE, MODE_RELAY)
        }
        if (value.installLatest) config.putString(prefix + KEY_INSTALL_LATEST, "true")
        // 记录生成这份活动副本的稳定 profile ID；编辑连接目标后仍能按来源清理，
        // 避免用可变的 host/user/端口误判或误删另一条同服务连接。
        if (sourceProfileId.isNullOrBlank()) {
            config.remove(prefix + KEY_SOURCE_PROFILE)
        } else {
            config.putString(prefix + KEY_SOURCE_PROFILE, sourceProfileId)
        }
        config.putString(prefix + KEY_HOST, value.host)
    }

    private fun discard(prefix: String) {
        val keys = PUBLIC_FIELDS.map { prefix + it }
        val preferences = config as? SharedPreferencesKeyValueStore
        if (preferences != null) runCatching { preferences.removeKeys(keys) }
        else keys.forEach { key -> runCatching { config.remove(key) } }
        discardSecrets(prefix)
    }

    private fun discardSecrets(prefix: String) {
        val keys = SECRET_FIELDS.map { prefix + it }
        val keystore = vault as? AndroidKeystoreVault
        if (keystore != null) runCatching { keystore.removeKeys(keys) }
        else keys.forEach { key -> runCatching { vault.remove(key) } }
    }

    /** 来源与活动主机共用同一个发布标记，手动连接没有来源 ID。 */
    fun sourceProfileId(): String? = synchronized(recordLock) {
        activePrefix()?.let { prefix ->
            if (config.getString(prefix + KEY_HOST) == null || config.getString(prefix + KEY_USER) == null) null
            else config.getString(prefix + KEY_SOURCE_PROFILE)
        }
    }

    private fun storedConfig(value: RemoteHostConfig) = when (value.auth) {
        RemoteAuthType.PASSWORD -> value.copy(host = value.host.trim(), privateKey = "", passphrase = "")
        RemoteAuthType.PRIVATE_KEY -> value.copy(host = value.host.trim(), password = "")
    }

    fun clear() = synchronized(recordLock) {
        clearConfig()
        trustVersion = Any()
        knownHosts.clear()
    }

    /** 清除当前配置只涉及该身份，不能因另一台电脑的密钥变化而清空整个信任库。 */
    internal fun clearActive(expected: RemoteHostConfig, version: Any) = synchronized(recordLock) {
        check(version === trustVersion && load() == storedConfig(expected)) { "当前配置已变化" }
        val saved = expected.hostIdentity()?.let(::readTrust)
        if (saved != null) check(forgetIfCurrent(saved)) { "旧指纹未清除" }
        try {
            clearConfig()
        } catch (e: Exception) {
            if (saved != null) runCatching { trustFingerprint(saved.identity, saved.value) }
            throw e
        }
    }

    /** 清理两槽的活动配置与加密凭据，保留其他连接的信任。 */
    fun clearConfig() {
        synchronized(recordLock) {
            // 当前连接的指针与命名电脑共用索引，只能清理当前指针。
            if (profiles != null) select(null)
            config.clear()
            trustVersion = Any()
            discardSecrets(PRIMARY)
            discardSecrets(ALTERNATE)
        }
    }

    /** 连接身份由 [RemoteHostConfig.hostIdentity] 提供；直连为 host:port，中继为 relay:hostId。 */
    fun knownFingerprint(identity: String): String? = synchronized(recordLock) { knownHosts.getString(identity) }

    // 创建确认按钮只读取内存中的瞬时版本，避免主线程读盘或等待密钥库。
    internal val trustRevision: Any get() = trustVersion

    internal class StoredFingerprint(val identity: String, val value: String, val version: Any)

    internal fun readTrust(identity: String): StoredFingerprint? = synchronized(recordLock) {
        knownHosts.getString(identity)?.let { StoredFingerprint(identity, it, trustVersion) }
    }

    fun trustFingerprint(identity: String, fingerprint: String) = synchronized(recordLock) {
        trustVersion = Any()
        knownHosts.putString(identity, fingerprint)
    }

    fun forgetFingerprint(identity: String) = synchronized(recordLock) {
        trustVersion = Any()
        knownHosts.remove(identity)
    }

    /** 同一把锁内核对版本、地址与值，拒绝已被改写后又改回的旧确认。 */
    internal fun forgetIfCurrent(saved: StoredFingerprint): Boolean = synchronized(recordLock) {
        if (saved.version !== trustVersion || knownHosts.getString(saved.identity) != saved.value) return false
        try {
            forgetFingerprint(saved.identity)
            check(knownHosts.getString(saved.identity) == null)
            true
        } catch (_: Exception) {
            // SharedPreferences 提交失败时可能已变更内存；不能将失败当作首次连接。
            runCatching {
                if (knownHosts.getString(saved.identity) == null) trustFingerprint(saved.identity, saved.value)
            }
            false
        }
    }

    fun knownFingerprint(host: String, sshPort: Int): String? = knownFingerprint("$host:$sshPort")

    fun trustFingerprint(host: String, sshPort: Int, fingerprint: String) =
        trustFingerprint("$host:$sshPort", fingerprint)

    fun forgetFingerprint(host: String, sshPort: Int) = forgetFingerprint("$host:$sshPort")

    companion object {
        // 可能有多个实例共享同一个应用私有存储。读取过程中不可让另一个实例回收刚选中的槽。
        private val recordLock = Any()
        // 核对弹窗仅在当前进程有效。任何实例更新信任库都会使在途的旧确认失效。
        @Volatile private var trustVersion = Any()
        private const val KEY_SLOT = "activeSlot"
        private const val PRIMARY = ""
        private const val ALTERNATE = "alternate."
        private const val EMPTY = "none"
        private const val KEY_HOST = "host"
        private const val KEY_SSH_PORT = "sshPort"
        private const val KEY_USER = "user"
        private const val KEY_AUTH = "auth"
        private const val KEY_MANAGED = "managed"
        private const val KEY_INSTALL_LATEST = "installLatest"
        private const val KEY_SSH_ONLY = "sshOnly"
        private const val KEY_REMOTE_DSH_PORT = "remoteDshPort"
        private const val KEY_MODE = "mode"
        private const val KEY_SOURCE_PROFILE = "sourceProfileId"
        private const val KEY_RELAY_HOST = "relayHost"
        private const val KEY_RELAY_PORT = "relayPort"
        private const val KEY_RELAY_ROOM = "relayRoom"
        private const val KEY_RELAY_HOST_ID = "relayHostId"
        private const val KEY_RELAY_PIN = "relayPin"
        private const val MODE_DIRECT = "direct"
        private const val MODE_RELAY = "relay"
        private const val SECRET_PASSWORD = "password"
        private const val SECRET_PRIVATE_KEY = "privateKey"
        private const val SECRET_PASSPHRASE = "passphrase"
        private const val SECRET_TOKEN = "token"
        private const val SECRET_RELAY_TOKEN = "relayToken"
        private val PUBLIC_FIELDS = listOf(
            KEY_HOST, KEY_SSH_PORT, KEY_USER, KEY_AUTH, KEY_MANAGED, KEY_INSTALL_LATEST, KEY_SSH_ONLY,
            KEY_REMOTE_DSH_PORT, KEY_MODE, KEY_SOURCE_PROFILE, KEY_RELAY_HOST, KEY_RELAY_PORT,
            KEY_RELAY_ROOM, KEY_RELAY_HOST_ID, KEY_RELAY_PIN
        )
        private val SECRET_FIELDS = listOf(
            SECRET_PASSWORD, SECRET_PRIVATE_KEY, SECRET_PASSPHRASE, SECRET_TOKEN, SECRET_RELAY_TOKEN
        )
    }
}

fun androidRemoteHostStorage(
    context: Context, profiles: RemoteHostProfileStore = androidRemoteHostProfileStore(context)
): RemoteHostStorage = RemoteHostStorage(
    SharedPreferencesKeyValueStore(context.getSharedPreferences("remote-host", Context.MODE_PRIVATE)),
    SharedPreferencesKeyValueStore(context.getSharedPreferences("remote-host-known-hosts", Context.MODE_PRIVATE)),
    AndroidKeystoreVault(
        SharedPreferencesKeyValueStore(context.getSharedPreferences("remote-host-credentials", Context.MODE_PRIVATE))
    ),
    profiles
)
