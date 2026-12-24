package com.tanuki.ui

import android.view.Window
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import com.tanuki.ui.design.TanukiDesign

/** 各Activity共用有效主题的系统栏策略；不改变全屏显隐和刘海布局。 */
@Suppress("DEPRECATION")
@Composable
internal fun TanukiSystemBars(window: Window, workbench: Boolean = false) {
    val tokens = TanukiDesign.tokens
    val dark = tokens.isDark
    val background = MaterialTheme.colorScheme.background.toArgb()
    val tone = if (workbench) tokens.accent.tone(dark) else null
    val status = tone?.start?.toInt() ?: background
    val navigation = tone?.end?.toInt() ?: background
    LaunchedEffect(window, dark, status, navigation) {
        window.statusBarColor = status
        window.navigationBarColor = navigation
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}
