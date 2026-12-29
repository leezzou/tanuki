// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32

/**
 * 只接收上游已结算的结构化数据。渠道和连接版本由调用方在本机账号队列中核对，
 * 账本不查阅账号。单进程内所有实例共用同一读改写锁，每个渠道只提交一份密文。
 */
internal class ChannelUsageLedger(
    private val vault: SecretVault, private val now: () -> Long = System::currentTimeMillis
) {
    private companion object { val lock = Any() }

    fun record(id: String, revision: String, model: String, client: String, usage: ChannelUsage): Unit = synchronized(lock) {
        val key = storageKey(id)
        val version = digest(revision)
        val group = UsageGroup(model,client,usage.test || client == PROBE)
        val at = now().also { require(it >= 0) }
        val day = at / DAY
        val delta = Totals().apply { accept(at,usage,group.test) }
        val book = read(key)
        book.expire(day)
        val row = book.rows.getOrPut(DayKey(version,day)) { UsageDay() }
        row.total.add(delta)
        row.groups.getOrPut(group) { Totals() }.add(delta)
        book.limit()
        write(key,book)
    }

    fun summary(id: String, revision: String, days: Int): Map<String,Any?> = synchronized(lock) {
        require(days == 1 || days == 7 || days == 30)
        val key = storageKey(id)
        val version = digest(revision)
        val today = now().also { require(it >= 0) } / DAY
        val range = (today - days + 1)..today
        val book = try { read(key) } catch (_: IllegalStateException) { null }
        var damaged = book == null
        if (book != null && book.expire(today)) {
            try { write(key,book) } catch (_: IllegalStateException) { damaged = true }
        }
        val total = Totals()
        val groups = mutableMapOf<UsageGroup,Totals>()
        var partial = book?.lost?.get(version)?.let { it in range } == true
        for ((entry,row) in book?.rows.orEmpty()) {
            if (entry.revision != version || entry.day !in range) continue
            total.add(row.total)
            partial = partial || row.partial
            for ((group,counts) in row.groups) groups.getOrPut(group) { Totals() }.add(counts)
        }
        // 若连旧版本的截断标记都曾超限，未知空版本不能被误解为确知零次请求。
        if (total.requests == 0L && book != null && book.untracked >= 0 && book.untracked in range) partial = true
        val shown = groups.entries.sortedByDescending { it.value.last?.at }.take(MAX_VISIBLE)
        total.view() + mapOf(
            "days" to days, "damaged" to damaged,
            "truncated" to (partial || groups.size > MAX_VISIBLE),
            "groups" to shown.map { (group,counts) ->
                counts.view() + mapOf("model" to group.model,"client" to group.client,"test" to group.test)
            }
        )
    }

    fun clear(id: String, revision: String): Unit = synchronized(lock) {
        val key = storageKey(id)
        val version = digest(revision)
        val book = read(key)
        val removed = book.rows.keys.removeAll { it.revision == version }
        val trimmed = book.lost.remove(version) != null
        if (book.expire(now().also { require(it >= 0) } / DAY) || removed || trimmed) write(key,book)
    }

    fun forget(id: String): Unit = synchronized(lock) {
        val key = storageKey(id)
        storage { vault.remove(key) }
    }

    private fun read(key: String): UsageBook = storage {
        vault.getStrict(key)?.let { decode(key,it) } ?: UsageBook()
    }

    private fun write(key: String, book: UsageBook): Unit = storage {
        if (book.rows.isEmpty() && book.lost.isEmpty() && book.untracked < 0) vault.remove(key)
        else vault.put(key,encode(key,book))
    }

    // 存储或解析异常可能带路径和原文，不能经调用栈暴露给界面、桥或日志。
    private inline fun <T> storage(action: () -> T): T = try { action() }
        catch (_: Exception) { throw IllegalStateException("本机用量记录不可用") }
}

private const val DAY = 86_400_000L
private const val PROBE = "PROBE"
private const val MAX_VISIBLE = 64
private const val MAX_DAYS = 128
private const val MAX_GROUPS = 256
private const val MAX_SIZE = 160 * 1024
private val digestPattern = Regex("[a-f0-9]{64}")
// 模型目录也可能收到误填的密钥。即使恰好符合模型字符集，也拒绝明显的凭据或地址。
private val sensitiveModel = Regex("(?i)(^|/)(sk-[a-z0-9_-]{8,}|AIza[a-z0-9_-]{20,}|(https?|api[_-]?key|password|secret|token):)")

private fun storageKey(id: String) = "channel_usage_v1_" + digest(id)
private fun digest(value: String): String {
    require(value.length in 1..180 && value.all { it.code in 33..126 })
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    return buildString(64) {
        for (b in bytes) {
            append("0123456789abcdef"[(b.toInt() ushr 4) and 15])
            append("0123456789abcdef"[b.toInt() and 15])
        }
    }
}

private data class DayKey(val revision: String,val day: Long)
private data class UsageGroup(val model: String,val client: String,val test: Boolean) {
    init {
        require(ChannelAccess.valid(model) && !sensitiveModel.containsMatchIn(model))
        require(client in ChannelAccess.all || client == PROBE && test)
    }
}

private class UsageDay(val total: Totals = Totals(), var partial: Boolean = false) {
    val groups = linkedMapOf<UsageGroup,Totals>()
}

private class UsageBook {
    val rows = linkedMapOf<DayKey,UsageDay>()
    val lost = linkedMapOf<String,Long>()
    var untracked = -1L

    fun expire(today: Long): Boolean {
        val oldest = today - 29
        val removed = rows.keys.removeAll { it.day < oldest }
        val trimmed = lost.values.removeAll { it < oldest }
        if (untracked >= 0 && untracked < oldest) {
            untracked = -1L
            return true
        }
        return removed || trimmed
    }

    fun limit() {
        // 版本高频轮换时限制历史日数。普通使用中每版至多 30 天，跨版绝不合并。
        if (rows.size > MAX_DAYS) {
            val oldest = rows.minBy { it.value.total.last!!.at }.key
            rows.remove(oldest)
            lost[oldest.revision] = oldest.day
            if (lost.size > MAX_DAYS) {
                val expired = lost.minBy { it.value }
                untracked = maxOf(untracked,expired.value)
                lost.remove(expired.key)
            }
        }
        if (rows.values.sumOf { it.groups.size } > MAX_GROUPS) {
            val row = rows.values.filter { it.groups.isNotEmpty() }
                .minBy { day -> day.groups.values.minOf { it.last!!.at } }
            row.groups.remove(row.groups.minBy { it.value.last!!.at }.key)
            row.partial = true
        }
    }
}

/** 单项溢出保留“未知”，不回绕、不封顶为貌似准确的数字。已知的零与未上报分开。 */
private class TokenSum(var sum: Long = 0, var missing: Long = 0) {
    fun accept(amount: Long?) {
        if (amount == null) missing = 1 else sum = amount.also { require(it >= 0) }
    }
    fun add(other: TokenSum) {
        missing += other.missing
        sum = if (sum < 0 || other.sum < 0 || other.sum > Long.MAX_VALUE - sum) -1 else sum + other.sum
    }
    fun known(requests: Long) = sum.takeIf { it >= 0 && missing < requests }
}

private data class ResultStamp(val at: Long,val outcome: UsageOutcome,val status: Int?,val test: Boolean) {
    init { require(at >= 0 && (status == null || status in 100..599)) }
}

private class Totals {
    var success = 0L
    var failed = 0L
    var cancelled = 0L
    var tests = 0L
    val requests get() = success + failed + cancelled
    val input = TokenSum()
    val output = TokenSum()
    val total = TokenSum()
    var last: ResultStamp? = null
    var health: ResultStamp? = null

    fun accept(at: Long, usage: ChannelUsage, test: Boolean) {
        val stamp = ResultStamp(at,usage.outcome,usage.httpStatus,test)
        when (usage.outcome) {
            UsageOutcome.SUCCESS -> success = 1
            UsageOutcome.CANCELLED -> cancelled = 1
            else -> failed = 1
        }
        if (test) tests = 1
        last = stamp
        if (cancelled == 0L) health = stamp
        input.accept(usage.inputTokens)
        output.accept(usage.outputTokens)
        total.accept(usage.totalTokens)
    }

    fun add(other: Totals) {
        success += other.success
        failed += other.failed
        cancelled += other.cancelled
        tests += other.tests
        input.add(other.input)
        output.add(other.output)
        total.add(other.total)
        other.last?.let { if (it.at >= (last?.at ?: 0)) last = it }
        other.health?.let { if (it.at >= (health?.at ?: 0)) health = it }
    }

    fun view(): Map<String,Any?> = mapOf(
        "requests" to requests, "success" to success, "failed" to failed,
        "cancelled" to cancelled, "tests" to tests,
        "inputTokens" to input.known(requests), "outputTokens" to output.known(requests),
        "totalTokens" to total.known(requests), "inputMissing" to input.missing,
        "outputMissing" to output.missing, "totalMissing" to total.missing,
        "overflow" to (input.sum < 0 || output.sum < 0 || total.sum < 0),
        "lastAt" to last?.at, "lastOutcome" to last?.outcome?.name, "lastStatus" to last?.status,
        "lastTest" to last?.test, "health" to health?.outcome?.name, "healthAt" to health?.at,
        "healthStatus" to health?.status, "healthTest" to health?.test
    )
}

// 固定层数、限长、限行的密文载荷。CRC 只检查格式损坏，机密性和认证由 SecretVault 负责。
// 每日次数先校验上限，最多合并 30 行，次数及缺失数相加始终在 Long 范围内。
private const val MAX_REQUESTS = Long.MAX_VALUE / 32
private fun encode(key: String, book: UsageBook): String {
    val bytes = ByteArrayOutputStream()
    val out = DataOutputStream(bytes)
    out.writeUTF(key)
    out.writeLong(book.untracked)
    out.writeShort(book.lost.size)
    for ((revision,day) in book.lost) {
        out.writeUTF(revision)
        out.writeLong(day)
    }
    out.writeShort(book.rows.size)
    for ((entry,row) in book.rows) {
        out.writeUTF(entry.revision)
        out.writeLong(entry.day)
        out.writeBoolean(row.partial)
        out.writeTotals(row.total)
        out.writeShort(row.groups.size)
        for ((group,counts) in row.groups) {
            out.writeUTF(group.model)
            out.writeUTF(group.client)
            out.writeBoolean(group.test)
            out.writeTotals(counts)
        }
    }
    out.writeInt(CRC32().apply { update(bytes.toByteArray()) }.value.toInt())
    return Base64.getEncoder().encodeToString(bytes.toByteArray()).also { check(it.length <= MAX_SIZE) }
}

private fun DataOutputStream.writeTotals(value: Totals) {
    fun stamp(result: ResultStamp) {
        writeLong(result.at)
        writeUTF(result.outcome.name)
        writeShort(result.status ?: 0)
        writeBoolean(result.test)
    }
    check(value.requests in 1..MAX_REQUESTS)
    writeLong(value.success)
    writeLong(value.failed)
    writeLong(value.cancelled)
    writeLong(value.tests)
    for (count in listOf(value.input,value.output,value.total)) {
        writeLong(count.sum)
        writeLong(count.missing)
    }
    stamp(checkNotNull(value.last))
    writeBoolean(value.health != null)
    value.health?.let(::stamp)
}

private fun decode(key: String, text: String): UsageBook {
    require(text.length in 8..MAX_SIZE && text.length % 4 == 0)
    val bytes = Base64.getDecoder().decode(text)
    val length = bytes.size - 4
    val checksum = CRC32().apply { update(bytes,0,length) }.value.toInt()
    require(ByteBuffer.wrap(bytes,length,4).int == checksum)
    val input = DataInputStream(ByteArrayInputStream(bytes,0,length))
    require(input.readUTF() == key)
    val book = UsageBook()
    book.untracked = input.readLong().also { require(it in -1..Long.MAX_VALUE / DAY) }
    fun revision() = input.readUTF().also { require(digestPattern.matches(it)) }
    fun day() = input.readLong().also { require(it in 0..Long.MAX_VALUE / DAY) }
    repeat(input.readUnsignedShort().also { require(it <= MAX_DAYS) }) {
        require(book.lost.put(revision(),day()) == null)
    }
    var remaining = MAX_GROUPS
    repeat(input.readUnsignedShort().also { require(it <= MAX_DAYS) }) {
        val entry = DayKey(revision(),day())
        val partial = input.flag()
        val row = UsageDay(input.readTotals(entry.day),partial)
        require(book.rows.put(entry,row) == null)
        val count = input.readUnsignedShort()
        require(count <= remaining && (count > 0 || partial))
        remaining -= count
        var ungrouped = row.total.requests
        repeat(count) {
            val group = UsageGroup(input.readUTF(),input.readUTF(),input.flag())
            val stats = input.readTotals(entry.day)
            require(stats.tests == if (group.test) stats.requests else 0L)
            require(stats.requests <= ungrouped && row.groups.put(group,stats) == null)
            ungrouped -= stats.requests
        }
        require((ungrouped > 0L) == partial)
    }
    require(input.available() == 0)
    return book
}

private fun DataInputStream.flag(): Boolean = readUnsignedByte().also { require(it <= 1) } == 1

private fun DataInputStream.readTotals(day: Long): Totals = Totals().also { value ->
    fun count() = readLong().also { require(it in 0..MAX_REQUESTS) }
    fun stamp(): ResultStamp {
        val at = readLong()
        val outcome = UsageOutcome.valueOf(readUTF())
        val status = readUnsignedShort().takeIf { it != 0 }
        val test = flag()
        require(at / DAY == day && (if (test) value.tests > 0 else value.requests > value.tests))
        require(when (outcome) {
            UsageOutcome.SUCCESS -> value.success > 0
            UsageOutcome.CANCELLED -> value.cancelled > 0
            else -> value.failed > 0
        })
        return ResultStamp(at,outcome,status,test)
    }
    value.success = count()
    value.failed = count()
    value.cancelled = count()
    value.tests = count()
    require(value.requests in 1..MAX_REQUESTS && value.tests <= value.requests)
    for (tokens in listOf(value.input,value.output,value.total)) {
        tokens.sum = readLong().also { require(it >= -1L) }
        tokens.missing = count().also { require(it <= value.requests) }
        require(tokens.missing < value.requests || tokens.sum == 0L)
        require(tokens.sum >= 0 || value.requests - tokens.missing > 1L)
    }
    val last = stamp()
    value.last = last
    val health = if (flag()) stamp() else null
    require((health == null) == (value.cancelled == value.requests))
    require(health == null || health.outcome != UsageOutcome.CANCELLED && health.at <= last.at)
    require(last.outcome == UsageOutcome.CANCELLED || health == last)
    value.health = health
}
