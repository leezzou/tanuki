package com.tanuki.runtime

import android.content.Context

/** 一条已保存的连接。多台电脑可以同时在线，界面只选中其中一台。 */
data class RemoteHostProfile(
    val id: String,
    val name: String,
    val config: RemoteHostConfig
) {
    override fun toString(): String = "RemoteHostProfile(id=$id, name=$name, config=$config)"
}

/** 切换前后的两个槽位都已写完。不在提交记录中复制登录内容。 */
internal class ProfileSelection(
    val owner: RemoteHostProfileStore, val id: String, val marker: String,
    val previous: String, val next: String
)

/**
 * 命名连接的本地库。
 *
 * 非敏感字段存应用私有配置，密码/私钥/口令/token 只经 [SecretVault] 加密保存。
 * 每条连接使用稳定的随机 id，名称只用于展示；删除一条不会影响其他连接。
 */
class RemoteHostProfileStore(
    private val config: KeyValueStore,
    private val vault: SecretVault
) {
    // 活动记录仍在原文件。两种连接的可见指针放在一起，旧版的活动指针只在首次迁移前读取。
    internal fun connectionSlot() = config.getString(KEY_CONNECTION)
    internal fun selectConnection(code: String, change: ProfileSelection?, restoring: Boolean) {
        if (change == null) {
            config.putString(KEY_CONNECTION, code)
        } else {
            check(change.owner === this && config is SelectionStore)
            val selected = if (restoring) change.previous else change.next
            config.putSelections(KEY_CONNECTION, code, change.marker, selected)
            check(config.getString(change.marker) == selected)
        }
        check(connectionSlot() == code) { "电脑连接未能保存" }
    }

    /** 读取全部可解析连接；损坏的单条不会让整个列表不可用。 */
    @Synchronized fun list(): List<RemoteHostProfile> = ids().mapNotNull { id ->
        runCatching { read(id, selectedPrefix(id)) }.getOrNull()
    }

    @Synchronized fun load(id: String): RemoteHostProfile? {
        requireValidId(id)
        if (id !in ids()) return null
        return read(id, selectedPrefix(id))
    }

    // 旧版连接没有版本标记，继续读取原位置。指向未知位置时拒绝回退到旧凭据。
    private fun selectedPrefix(id: String): String = when (config.getString(prefix(id) + KEY_SLOT)) {
        null, "0" -> prefix(id)
        "1" -> alternate(id)
        else -> error("连接存储版本无法识别，请重新配置")
    }

    private fun read(id: String, prefix: String): RemoteHostProfile? {
        val host = config.getString(prefix + KEY_HOST) ?: return null
        val user = config.getString(prefix + KEY_USER) ?: return null
        val name = config.getString(prefix + KEY_NAME) ?: return null
        val auth = runCatching { RemoteAuthType.valueOf(config.getString(prefix + KEY_AUTH).orEmpty()) }
            .getOrDefault(RemoteAuthType.PRIVATE_KEY)
        val mode = config.getString(prefix + KEY_MODE) ?: MODE_DIRECT
        val relay = if (mode == MODE_RELAY) {
            val relayHost = config.getString(prefix + KEY_RELAY_HOST)
                ?: throw IllegalStateException("连接“$name”的配对信息不完整；请删除后重新添加")
            val relayPort = config.getString(prefix + KEY_RELAY_PORT)?.toIntOrNull()
                ?: throw IllegalStateException("连接“$name”的配对信息不完整；请删除后重新添加")
            val room = config.getString(prefix + KEY_RELAY_ROOM)
                ?: throw IllegalStateException("连接“$name”的配对信息不完整；请删除后重新添加")
            val hostId = config.getString(prefix + KEY_RELAY_HOST_ID)
                ?: throw IllegalStateException("连接“$name”的配对信息不完整；请删除后重新添加")
            val relayToken = runCatching { vault.get(prefix + SECRET_RELAY_TOKEN) }.getOrNull()
                ?: throw IllegalStateException("连接“$name”的配对密钥无法解密；请删除后重新添加")
            RemoteRelayPairing(
                relayHost = relayHost,
                relayPort = relayPort,
                roomId = room,
                token = relayToken,
                hostId = hostId,
                certPin = config.getString(prefix + KEY_RELAY_PIN).orEmpty()
            ).also { pairing ->
                pairing.validationError()?.let {
                    throw IllegalStateException("连接“$name”的配对信息无效：$it")
                }
            }
        } else {
            null
        }
        return RemoteHostProfile(
            id = id,
            name = name,
            config = RemoteHostConfig(
                host = host,
                sshPort = config.getString(prefix + KEY_SSH_PORT)?.toIntOrNull() ?: 22,
                user = user,
                auth = auth,
                password = runCatching { vault.get(prefix + SECRET_PASSWORD) }.getOrNull().orEmpty(),
                privateKey = runCatching { vault.get(prefix + SECRET_PRIVATE_KEY) }.getOrNull().orEmpty(),
                passphrase = runCatching { vault.get(prefix + SECRET_PASSPHRASE) }.getOrNull().orEmpty(),
                managed = config.getString(prefix + KEY_MANAGED) == "true",
                installLatest = config.getString(prefix + KEY_INSTALL_LATEST) == "true",
                sshOnly = config.getString(prefix + KEY_SSH_ONLY) == "true",
                remoteDshPort = config.getString(prefix + KEY_REMOTE_DSH_PORT)?.toIntOrNull() ?: 3080,
                token = runCatching { vault.get(prefix + SECRET_TOKEN) }.getOrNull().orEmpty(),
                relay = relay
            )
        )
    }

    /**
     * 新增或编辑连接。
     *
     * @param id 为空表示新增；非空表示编辑已有连接。
     * @return 写入后的连接（包含生成的 id）。
     */
    @Synchronized fun save(name: String, value: RemoteHostConfig, id: String? = null): RemoteHostProfile =
        publish(name, value, id, null) {}

    /** 简洁表单改密必须先通过主机核对和认证。接替旧连接失败时恢复原索引和原凭据。 */
    @Synchronized internal fun replaceAndAccept(
        previous: RemoteHostProfile, value: RemoteHostConfig, storage: RemoteHostStorage, accept: () -> Unit
    ) {
        require(previous.config.sshOnly && previous.config.relay == null && value.sshOnly && value.relay == null)
        check(load(previous.id) == previous) { "电脑记录已变化，请重新选择" }
        publish(previous.name, value, previous.id, storage, accept)
    }

    private fun publish(
        name: String, value: RemoteHostConfig, id: String?, storage: RemoteHostStorage?, accept: () -> Unit
    ): RemoteHostProfile {
        RemoteWizardValidation.name(name)?.let { throw IllegalArgumentException(it) }
        value.validationError()?.let { throw IllegalArgumentException("连接配置不完整：$it") }
        val trimmedName = name.trim()
        val existing = ids()
        val actualId = if (id == null) {
            if (existing.size >= MAX_PROFILES) throw IllegalArgumentException("最多保存 $MAX_PROFILES 个连接；请先删除不用的连接")
            java.util.UUID.randomUUID().toString()
        } else {
            requireValidId(id)
            if (id !in existing) throw IllegalArgumentException("要编辑的连接不存在；请刷新后重试")
            id
        }
        val clean = when (value.auth) {
            RemoteAuthType.PASSWORD -> value.copy(privateKey = "", passphrase = "")
            RemoteAuthType.PRIVATE_KEY -> value.copy(password = "")
        }
        val profile = RemoteHostProfile(actualId, trimmedName, clean)
        val prior = id?.let(::selectedPrefix)
        val next = if (prior == prefix(actualId)) alternate(actualId) else prefix(actualId)
        val marker = if (id == null) KEY_IDS else prefix(actualId) + KEY_SLOT
        val previous = config.getString(marker)
        val published = when {
            id == null -> (existing + actualId).joinToString(",")
            next == prefix(actualId) -> "0"
            else -> "1"
        }
        // 先写另一个位置，回读整套身份与加密凭据，最后只提交一个索引或版本字段。
        // 写入中途退出也不能让旧电脑看到刚为另一台电脑输入的密码。
        try {
            write(next, trimmedName, clean)
            check(read(actualId, next) == profile)
        } catch (_: Exception) {
            discard(next)
            error("连接配置未能完整保存，原连接保持不变")
        }
        if (storage != null) {
            // 登录成功后才提交。若连提交结果也无法确认，保留两个完整的加密槽，下次编辑时再覆盖备用槽。
            check(id != null && prior != null)
            val slots = ProfileSelection(this, id, marker, previous ?: "0", published)
            storage.saveAndAccept(clean, id, slots, accept)
        } else {
            try {
                config.putString(marker, published)
            } catch (_: Exception) {
                // SharedPreferences 提交失败时内存值有可能已经改变。恢复失败则保留两份完整记录。
                val restored = runCatching {
                    if (previous == null) config.remove(marker) else config.putString(marker, previous)
                }.isSuccess
                if (restored) discard(next)
                error("连接配置提交失败，请刷新后核对")
            }
        }
        if (prior != null) discard(prior)
        return profile
    }

    private fun write(prefix: String, trimmedName: String, value: RemoteHostConfig) {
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
        config.putString(prefix + KEY_NAME, trimmedName)
        // 中途保存失败时也不能让新主机沿用旧主机的安装选择。
        config.remove(prefix + KEY_INSTALL_LATEST)
        config.putString(prefix + KEY_HOST, value.host)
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
            RELAY_KEYS.forEach { config.remove(prefix + it) }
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
    }

    /** 只清理已经不对外可见的副本。失败的字段会在下一次完整覆盖或用户删除时重新清理。 */
    private fun discard(prefix: String) {
        SECRET_KEYS.forEach { runCatching { vault.remove(prefix + it) } }
        PROFILE_KEYS.forEach { runCatching { config.remove(prefix + it) } }
    }

    /** 删除一条连接及其全部加密凭据；活动标记回退到剩余第一条。 */
    @Synchronized fun delete(id: String) {
        requireValidId(id)
        val wasActive = activeId() == id
        for (location in listOf(prefix(id), alternate(id))) {
            PROFILE_KEYS.forEach { config.remove(location + it) }
            SECRET_KEYS.forEach { vault.remove(location + it) }
        }
        config.remove(prefix(id) + KEY_SLOT)
        val remaining = ids().filterNot { it == id }
        if (remaining.isEmpty()) {
            config.remove(KEY_IDS)
        } else {
            config.putString(KEY_IDS, remaining.joinToString(","))
        }
        if (wasActive) {
            if (remaining.isEmpty()) config.remove(KEY_ACTIVE) else config.putString(KEY_ACTIVE, remaining.first())
        }
    }

    @Synchronized fun activeId(): String? {
        val id = config.getString(KEY_ACTIVE) ?: return null
        return id.takeIf { it in ids() }
    }

    @Synchronized fun activate(id: String) {
        requireValidId(id)
        if (id !in ids()) throw IllegalArgumentException("要使用的连接不存在；请刷新后重试")
        config.putString(KEY_ACTIVE, id)
    }

    /** 该连接是否还有别的已保存连接使用同一 SSH 主机身份；删除时据此决定是否清理信任指纹。 */
    fun identityUsedByOthers(identity: String, excludingId: String): Boolean =
        list().any { it.id != excludingId && it.config.hostIdentity() == identity }

    private fun ids(): List<String> = config.getString(KEY_IDS)
        .orEmpty()
        .split(',')
        .mapNotNull { raw ->
            val id = raw.trim()
            id.takeIf { it.isNotEmpty() && ID_PATTERN.matches(it) }
        }
        .distinct()

    private fun requireValidId(id: String) {
        require(ID_PATTERN.matches(id)) { "连接标识无效" }
    }

    private fun prefix(id: String): String = "p.$id."
    private fun alternate(id: String): String = "p.$id.next."

    companion object {
        const val MAX_PROFILES = 50
        private val ID_PATTERN = Regex("[A-Za-z0-9-]{1,64}")
        private const val KEY_CONNECTION = "connection.slot"
        private const val KEY_SLOT = "slot"
        private const val KEY_IDS = "ids"
        private const val KEY_ACTIVE = "active"
        private const val KEY_NAME = "name"
        private const val KEY_HOST = "host"
        private const val KEY_SSH_PORT = "sshPort"
        private const val KEY_USER = "user"
        private const val KEY_AUTH = "auth"
        private const val KEY_MANAGED = "managed"
        private const val KEY_INSTALL_LATEST = "installLatest"
        private const val KEY_SSH_ONLY = "sshOnly"
        private const val KEY_REMOTE_DSH_PORT = "remoteDshPort"
        private const val KEY_MODE = "mode"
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
        private val RELAY_KEYS = listOf(
            KEY_RELAY_HOST,
            KEY_RELAY_PORT,
            KEY_RELAY_ROOM,
            KEY_RELAY_HOST_ID,
            KEY_RELAY_PIN
        )
        private val PROFILE_KEYS = listOf(
            KEY_HOST, KEY_NAME, KEY_SSH_PORT, KEY_USER, KEY_AUTH,
            KEY_REMOTE_DSH_PORT, KEY_MODE, KEY_MANAGED, KEY_INSTALL_LATEST, KEY_SSH_ONLY
        ) + RELAY_KEYS
        private val SECRET_KEYS = listOf(
            SECRET_PASSWORD,
            SECRET_PRIVATE_KEY,
            SECRET_PASSPHRASE,
            SECRET_TOKEN,
            SECRET_RELAY_TOKEN
        )
    }
}

/** 生产环境使用独立的 SharedPreferences 与同一 Android Keystore 密钥。 */
fun androidRemoteHostProfileStore(context: Context): RemoteHostProfileStore = RemoteHostProfileStore(
    SharedPreferencesKeyValueStore(context.getSharedPreferences("remote-host-profiles", Context.MODE_PRIVATE)),
    AndroidKeystoreVault(
        SharedPreferencesKeyValueStore(
            context.getSharedPreferences("remote-host-profile-credentials", Context.MODE_PRIVATE)
        )
    )
)
