package com.tanuki.tools

import java.util.ArrayDeque

/**
 * 本机和 SSH 终端在原有的锁内维护有限回看快照，显示端仍接收完整数据。
 * 直接持有大包，按键等小片段凑成一块。满屏后只挪动首块偏移，不反复复制整屏。
 */
internal class TerminalSnapshot {
    private val blocks = ArrayDeque<String>()
    private var tail = StringBuilder()
    private var offset = 0
    private var retained = 0

    fun append(data: String) {
        if (data.isEmpty()) return
        if (data.length >= LIMIT) {
            clear()
            blocks.addLast(data.takeLast(LIMIT))
            retained = LIMIT
            return
        }
        // 相邻小包总是合并，只有遇到大包才提前封存。即使每次到达一个字也不会积累数万个对象。
        if (data.length >= BLOCK) {
            seal()
            blocks.addLast(data)
        } else {
            tail.append(data)
            if (tail.length >= BLOCK) seal()
        }
        retained += data.length
        while (retained > LIMIT) {
            val end = blocks.first.length
            val removed = minOf(end - offset, retained - LIMIT)
            offset += removed
            retained -= removed
            if (offset == end) {
                blocks.removeFirst()
                offset = 0
            }
        }
    }

    private fun seal() {
        if (tail.isNotEmpty()) {
            blocks.addLast(tail.toString())
            tail.clear()
        }
    }

    fun snapshot(): String {
        if (blocks.isEmpty()) return tail.toString()
        return buildString(retained) {
            // 屏幕起点恰好落在代理对之间时略过低代理项。
            var start = if (blocks.first[offset].isLowSurrogate()) offset + 1 else offset
            for (block in blocks) {
                appendRange(block, start, block.length)
                start = 0
            }
            append(tail)
        }
    }

    fun clear() {
        blocks.clear()
        tail = StringBuilder()
        retained = 0
        offset = 0
    }

    private companion object {
        const val LIMIT = 65536
        const val BLOCK = 4096
    }
}
