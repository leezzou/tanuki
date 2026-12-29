// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

/** 只汇集本轮最后一个工具之后的正文。分页缺失、重复事件或混入其他任务都拒绝分享。 */
internal class TeamAnswer(private val turn: String) {
    private val seen = mutableSetOf<String>()
    private val text = StringBuilder()
    private var ended = false
    private var seq: Long? = null
    fun accept(event: DesktopEvent) {
        require(!ended && event.task == turn && seen.add(event.id) && seen.size <= 4096)
        val last = seq
        require(if (last == null) event.type == "user" else event.seq == last+1 && event.type != "user")
        seq = event.seq
        when (event.type) {
            "delta" -> if (text.length < 64000) text.append(event.text.take(64000 - text.length))
            "tool","tool.result","approval","question" -> text.clear()
            "complete" -> ended = true
            "cancelled","error" -> error("成员没有完成这一轮")
        }
    }
    fun text() = if (ended) text.toString() else null
}
