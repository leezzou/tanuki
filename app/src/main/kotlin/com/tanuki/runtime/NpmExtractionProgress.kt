package com.tanuki.runtime

/** 归档可以被多个依赖位置复用。只按当前平台的安装清单和 npm 实际报告的完成事件记数。 不把包名、日志或估算时间发送给界面，npm 不提供计时事件时仍用不定进度。 */
internal class NpmExtractionProgress(locations: List<String>) {
    private val remaining = locations.toMutableSet()
    private val total = remaining.size

    @Synchronized
    fun read(line: String): Pair<Int, Int>? {
        if (!line.startsWith("npm timing reifyNode:")) return null
        val location = DONE.matchEntire(line)?.groupValues?.get(1) ?: return null
        if (!remaining.remove(location)) return null
        return (total - remaining.size) to total
    }

    private companion object {
        val DONE = Regex("""npm timing reifyNode:(node_modules/\S+) Completed in \d+ms""")
    }
}
