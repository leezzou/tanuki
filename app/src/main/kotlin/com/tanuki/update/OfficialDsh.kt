package com.tanuki.update

import com.tanuki.runtime.BundledDshLock
import com.tanuki.runtime.DshVersions
import com.tanuki.runtime.EnvironmentState
import com.tanuki.runtime.NpmLockIdentity
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.UpdateState
import com.tanuki.runtime.operationActive
import com.tanuki.runtime.usingPhone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** npm 的 latest 由发布方选择，不能用版本排序或镜像猜测。只信任官方精确归档和完整性信息。 */
internal object OfficialDsh {
    private const val REGISTRY = "https://registry.npmjs.org"
    private const val PACKAGE = "@deepseek-ai/dsh"

    suspend fun latest(): Release = withContext(Dispatchers.IO) {
        val result = UpdateCheckHttp.fetch(
            initial = "$REGISTRY/@deepseek-ai%2Fdsh/latest",
            allowedHosts = setOf("registry.npmjs.org"),
            maxBytes = 1024 * 1024,
            followRedirects = false,
            userAgent = "Douya-DSH"
        )
        parse(JSONObject(result))
    }

    fun parse(item: JSONObject): Release {
        require(item.getString("name") == PACKAGE) { "官方 DSH 包名不一致" }
        val version = item.getString("version")
        require(version.length <= 128 && version.matches(DshVersions.VERSION) &&
            version.substringAfter('-', "release").split('.').all { it.isNotEmpty() }) { "官方 DSH 版本格式无效" }
        val dist = item.getJSONObject("dist")
        val identity = NpmLockIdentity(version, dist.getString("integrity"))
        val source = dist.getString("tarball")
        require(source == "$REGISTRY/$PACKAGE/-/dsh-$version.tgz") { "官方 DSH 归档地址与版本不一致" }
        if (version == BundledDshLock.VERSION) {
            require(identity.integrity == BundledDshLock.INTEGRITY) { "官方 DSH 发布与预置入口校验不一致" }
        }
        val node = item.optJSONObject("engines")?.optString("node").orEmpty()
        require(node.length <= 512 && node.none(Char::isISOControl)) { "官方 DSH 的 Node.js 要求无效" }
        return Release(version, identity.integrity, source, node, "官方 npm latest", false)
    }

    fun newer(release: Release, current: String): Boolean =
        current.matches(DshVersions.VERSION) && VersionOrder.compare(release.version, current) > 0

    private val checkable = setOf(UpdateState.UNCHECKED, UpdateState.CHECK_FAILED, UpdateState.AVAILABLE,
        UpdateState.CURRENT, UpdateState.SUCCESS, UpdateState.FAILED)

    /** 启动期间也要显示候选版本，否则服务启动后就找不到停止更新入口。保留正在执行的事务状态。 */
    fun publish(state: Snapshot, current: String, release: Release?): Snapshot {
        if (state.dsh != current || state.update !in checkable) return state
        val status = when {
            release == null -> UpdateState.CHECK_FAILED
            newer(release, current) -> UpdateState.AVAILABLE
            else -> UpdateState.CURRENT
        }
        val result = state.copy(candidate = release?.version.orEmpty(), update = status)
        if (state.operationActive || state.error.isNotBlank()) return result
        val message = when (status) {
            UpdateState.CHECK_FAILED -> "官方 DSH 更新检查未成功，保留当前版本"
            UpdateState.AVAILABLE -> "发现 DSH ${release?.version}，本机服务停止且环境空闲后自动更新"
            else -> "当前 DSH 无需升级"
        }
        return result.copy(stage = message)
    }

    fun canUseJournals(update: String?, restore: String?): Boolean =
        update == null && (restore == null ||
            runCatching { JSONObject(restore).optString("phase") == "verified" }.getOrDefault(false))

    /** 自动更新只处理空闲的正常本机环境，不启动已停止的服务或介入恢复流程。 */
    fun idle(state: Snapshot, live: Boolean, restarting: Boolean, transfers: Boolean): Boolean =
        state.service == ServiceState.STOPPED && state.environment == EnvironmentState.READY &&
            state.remote.usingPhone && state.recovery.mode == RecoveryMode.NORMAL &&
            state.update in checkable &&
            state.operation == null && !state.operationActive && !live && !restarting && !transfers
}
