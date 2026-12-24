package com.tanuki.ui.design

/** 工作台、登录、管理页和引导共用同一份配色，状态和错误仍有固定的语义色。 */
internal data class WorkbenchTone(
    val primary: Long, val tint: Long, val start: Long, val middle: Long, val end: Long,
) {
    val stops = listOf(start, middle, end)
    fun frame() = mapOf("primary" to primary, "tint" to tint, "stops" to stops)
}

internal enum class WorkbenchAccent(
    val id: String, val title: String, val light: WorkbenchTone, val dark: WorkbenchTone,
) {
    SPROUT("sprout", "豆芽绿",
        WorkbenchTone(0xFF09654E, 0xFFE3F5ED, 0xFFD3EDE4, 0xFFF0F7F5, 0xFFE1EFF4),
        WorkbenchTone(0xFF79DDBB, 0xFF133D31, 0xFF112F29, 0xFF151E20, 0xFF19252B)),
    SEA("sea", "海蓝",
        WorkbenchTone(0xFF285798, 0xFFE5EFFF, 0xFFD5E6FC, 0xFFF3F6FC, 0xFFE3EDF7),
        WorkbenchTone(0xFFA6CCFF, 0xFF183353, 0xFF162942, 0xFF191E28, 0xFF192733)),
    IRIS("iris", "鸢尾紫",
        WorkbenchTone(0xFF634299, 0xFFF0EAFE, 0xFFE7DBFA, 0xFFF8F6FB, 0xFFE6EAFB),
        WorkbenchTone(0xFFCFBAFF, 0xFF3A2C52, 0xFF302442, 0xFF211D2A, 0xFF1F2233)),
    ROSE("rose", "蔷薇粉",
        WorkbenchTone(0xFF943B60, 0xFFFCE8F0, 0xFFF9DCE7, 0xFFFBF5F7, 0xFFF6E9E6),
        WorkbenchTone(0xFFFFB1CD, 0xFF492336, 0xFF3B212F, 0xFF241C22, 0xFF2A2222)),
    AMBER("amber", "琥珀橙",
        WorkbenchTone(0xFF91460C, 0xFFFFECDC, 0xFFFBE4CB, 0xFFFCF7F2, 0xFFF6EBDF),
        WorkbenchTone(0xFFFFBB85, 0xFF482E1D, 0xFF382819, 0xFF25201D, 0xFF292423)),
    SLATE("slate", "石墨灰",
        WorkbenchTone(0xFF414E62, 0xFFE5EBF4, 0xFFE1E6EC, 0xFFF6F7F9, 0xFFE7ECF1),
        WorkbenchTone(0xFFC0CBDC, 0xFF2C3747, 0xFF202936, 0xFF1C1E21, 0xFF1D252B));

    fun tone(isDark: Boolean) = if (isDark) dark else light

    fun colors(isDark: Boolean): TanukiColorTokens {
        val base = if (isDark) TanukiColorTokens.Dark else TanukiColorTokens.Light
        if (this == SPROUT) return base
        val tone = tone(isDark)
        return base.copy(
            primary = tone.primary, accent = tone.primary, accentIcon = tone.primary,
            primaryFill = light.primary,
            primaryPressed = TanukiColorMath.composite(0xFF000000, .20, light.primary),
            primaryContainer = tone.tint, onPrimaryContainer = tone.primary,
            info = tone.primary, infoContainer = tone.tint, onInfoContainer = tone.primary,
        )
    }

    companion object {
        val choices = entries.map { mapOf("id" to it.id, "title" to it.title,
            "light" to it.light.frame(), "dark" to it.dark.frame()) }

        fun fromId(id: String?) = entries.find { it.id == id }
    }
}
