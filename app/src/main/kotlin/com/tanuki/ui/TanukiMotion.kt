package com.tanuki.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.tanuki.ui.design.TanukiDesign
import com.tanuki.ui.design.TanukiMotion as TanukiMotionTokens
import com.tanuki.ui.design.TanukiMotionToken
import com.tanuki.ui.design.TanukiSpace
import com.tanuki.ui.design.TanukiMotionEasing

/**
 * 读取动效令牌时长。
 *
 * 系统开启“移除动画”时统一返回 0，调用方不需要各自判断无障碍设置。
 */
@Composable
internal fun tanukiMotionMs(token: TanukiMotionToken): Int {
    val tokens = TanukiDesign.tokens
    return if (tokens.reducedMotion) 0 else token.durationMs
}

/** 反馈类动画（按压、选中、状态切换），时长走 feedback/toggle 令牌。 */
@Composable
internal fun tanukiToggleSpec(): FiniteAnimationSpec<Float> = TanukiDesign.motion.toggle()

/** 原生内容的一次性入场；不包含也不能包住任何 WebView。 */
internal fun Modifier.tanukiEnter(): Modifier = composed {
    // 页面宿主已接管时保留兼容调用，但不创建第二个入场动画。
    if (LocalTanukiPageMotionOwned.current) return@composed this
    val durationMs = tanukiMotionMs(TanukiMotionTokens.page)
    if (durationMs == 0) return@composed this
    val progress = remember { Animatable(0f) }
    LaunchedEffect(durationMs) {
        progress.animateTo(1f, animationSpec = tween(durationMillis = durationMs, easing = TanukiMotionEasing.enter))
    }
    graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * TanukiSpace.SM_DP.dp.toPx()
    }
}

/**
 * 折叠面板的展开/收起。
 *
 * 结构动画使用 expand 令牌；系统移除动画时时长为 0，内容立即出现/消失，
 * 不会留下半透明残影。
 */
@Composable
internal fun TanukiExpandVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val durationMs = tanukiMotionMs(TanukiMotionTokens.expand)
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically(animationSpec = tween(durationMillis = durationMs)) +
            fadeIn(animationSpec = tween(durationMillis = durationMs)),
        exit = shrinkVertically(animationSpec = tween(durationMillis = durationMs)) +
            fadeOut(animationSpec = tween(durationMillis = durationMs)),
    ) {
        content()
    }
}

/** 和 Flutter 工作台使用同一组位置和颜色。渐变留在页面外壳，切换子页时保持不动。 */
internal fun Modifier.workbenchBackground(): Modifier = composed {
    val dark = TanukiDesign.tokens.isDark
    drawWithCache {
        val background = Brush.linearGradient(
            0f to if (dark) Color(0xff112f29) else Color(0xffd3ede4),
            .56f to if (dark) Color(0xff151e20) else Color(0xfff0f7f5),
            1f to if (dark) Color(0xff19252b) else Color(0xffe1eff4),
            start = Offset(size.width * .85f, 0f),
            end = Offset(size.width * .225f, size.height)
        )
        onDrawBehind { drawRect(background) }
    }
}

@Composable
internal fun tanukiHeroBrush(): Brush = SolidColor(MaterialTheme.colorScheme.surface)
