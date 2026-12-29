// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32

internal fun specStorageKey(profileId: String): String {
    require(profileId.isNotBlank() && profileId.length <= 180)
    return "model_spec_v1_" + specHash(profileId)
}

internal fun specHash(value: String): String {
    val digits = "0123456789abcdef"
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    return buildString(64) {
        for (b in bytes) {
            append(digits[(b.toInt() ushr 4) and 15])
            append(digits[b.toInt() and 15])
        }
    }
}

/**
 * 渠道和模型只保存摘要。密文由 SecretVault 保护，内部的格式、长度和校验和用于识别损坏记录。
 * 单次写入同时提交设置、目录事实与编辑修订。不能读出的分片绝不默认为没有上限。
 */
internal object ModelSpecCodec {
    private const val VERSION = 1
    private const val MAX_ENTRIES = 2048
    private const val MAX_BYTES = 240 * 1024
    private val hash = Regex("[a-f0-9]{64}")

    fun encode(owner: SpecOwner, sheet: Map<String, SpecEntry>): String {
        require(sheet.size <= MAX_ENTRIES)
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeInt(VERSION)
        out.writeUTF(owner.name)
        out.writeUTF(owner.identity)
        out.writeInt(sheet.size)
        for ((key, entry) in sheet) {
            out.writeUTF(key)
            out.writeLong(entry.stamp.mostSignificantBits)
            out.writeLong(entry.stamp.leastSignificantBits)
            out.writeInt(entry.cap ?: 0)
            val f = entry.facts
            out.writeInt(f.context ?: 0)
            out.writeInt(f.inputLimit ?: 0)
            out.writeInt(f.outputLimit ?: 0)
            out.flag(f.imageInput)
            out.flag(f.tools)
            out.flag(f.reasoning)
            out.writeByte(f.efforts.size)
            for (level in f.efforts) out.writeByte(modelSpecLevels.indexOf(level))
        }
        out.writeLong(CRC32().apply { update(bytes.toByteArray()) }.value)
        require(bytes.size() <= MAX_BYTES)
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    fun decode(owner: SpecOwner, value: String): MutableMap<String, SpecEntry> {
        require(value.length in 1..(MAX_BYTES / 3 * 4))
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size in 8..MAX_BYTES && Base64.getEncoder().encodeToString(bytes) == value)
        val crc = CRC32().apply { update(bytes, 0, bytes.size - 8) }.value
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == VERSION && input.readUTF() == owner.name)
        val identity = input.readUTF()
        require(hash.matches(identity))
        val count = input.readInt()
        require(count in 0..MAX_ENTRIES)
        val sheet = mutableMapOf<String, SpecEntry>()
        repeat(count) {
            val key = input.readUTF()
            require(hash.matches(key) && key !in sheet)
            val stamp = UUID(input.readLong(), input.readLong())
            val cap = input.tokens()
            val facts = ModelSpecFacts(input.tokens(), input.tokens(), input.tokens(),
                input.flag(), input.flag(), input.flag(), input.levels())
            sheet[key] = SpecEntry(cap, facts, stamp)
        }
        require(input.readLong() == crc && input.read() == -1)
        // 同一渠道更换凭据、服务或授权主体后，不能复用上一连接的任何设置。
        return if (identity == owner.identity) sheet else mutableMapOf()
    }

    private fun DataOutputStream.flag(value: Boolean?) = writeByte(when (value) {
        null -> 0
        false -> 1
        true -> 2
    })

    private fun DataInputStream.tokens() = readInt().also { require(it >= 0) }.takeIf { it > 0 }
    private fun DataInputStream.flag(): Boolean? = when (readUnsignedByte()) {
        0 -> null
        1 -> false
        2 -> true
        else -> error("无法读取能力字段")
    }

    private fun DataInputStream.levels(): List<String> {
        val count = readUnsignedByte()
        require(count <= modelSpecLevels.size)
        val levels = mutableListOf<String>()
        repeat(count) {
            val level = modelSpecLevels[readUnsignedByte()]
            require(level !in levels)
            levels.add(level)
        }
        return levels
    }
}
