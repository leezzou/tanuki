package com.tanuki.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StableNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun keyboardFramesDoNotAddOrRemoveBarTwice() {
        val keyboard = mutableIntStateOf(0)
        var full = 0
        var bar = 0
        var content = 0
        compose.setContent {
            val ime = WindowInsets(bottom = keyboard.intValue)
            Scaffold(
                modifier = Modifier.fillMaxSize().onSizeChanged { full = it.height },
                contentWindowInsets = WindowInsets(0),
                bottomBar = {
                    Box(Modifier.fillMaxWidth().stableNavigation(ime).height(60.dp)
                        .onSizeChanged { bar = it.height })
                }
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                    .windowInsetsPadding(ime).onSizeChanged { content = it.height })
            }
        }
        compose.waitForIdle()
        check(bar > 0 && full > 2 * bar)
        val frames = listOf(0, 1, bar / 2, bar, bar + 1, bar * 2)
        for (height in frames + frames.reversed()) {
            compose.runOnIdle { keyboard.intValue = height }
            compose.runOnIdle { assertEquals("键盘高度 $height", full - maxOf(bar, height), content) }
        }
    }
}
