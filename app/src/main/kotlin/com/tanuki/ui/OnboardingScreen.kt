package com.tanuki.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import com.tanuki.ui.design.TanukiDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tanuki.onboarding.*
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiButton as Button
import com.tanuki.ui.design.TanukiOutlinedButton as OutlinedButton

/** 首启分为选择运行位置和准备本机环境两步。 */
@Composable
internal fun OnboardingScreen(
    presentation: OnboardingPresentation,
    snapshot: Snapshot,
    conversationReady: Boolean = false,
    components: ComponentInventory,
    tools: RequiredToolsStatus,
    onContinue: () -> Unit,
    onBack: () -> Unit,
    onSkip: () -> Unit,
    onPrepare: () -> Unit,
    onCommand: (String) -> Unit,
    onCancelPrepare: () -> Unit,
    onRefreshDevice: () -> Unit,
    onComplete: (OnboardingFinish) -> Unit,
) {
    val welcome = presentation.step == OnboardingStep.WELCOME
    val report = remember(presentation.device) { OnboardingEnvironment.evaluate(presentation.device) }
    val journey = rememberSetupJourney(snapshot, components, tools)
    var showDevice by rememberSaveable { mutableStateOf(false) }
    var remote by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(welcome) { scroll.scrollTo(0) }
    BackHandler { if (welcome) onSkip() else onBack() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (!welcome) TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
                Text("豆芽", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onSkip, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (snapshot.operationActive) "后台继续" else "稍后设置")
                }
            }
            Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
                .padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(2) { step ->
                    val active = step == 0 || !welcome
                    val color by animateColorAsState(
                        if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        tween(if (TanukiDesign.tokens.reducedMotion) 0 else 180), label = "准备步骤")
                    Surface(Modifier.weight(1f).height(3.dp), shape = MaterialTheme.shapes.small, color = color) {}
                }
            }
            Column(Modifier.weight(1f).widthIn(max = 640.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
                .verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (welcome) {
                    Spacer(Modifier.height(16.dp))
                    androidx.compose.foundation.Image(
                        androidx.compose.ui.res.painterResource(com.tanuki.R.drawable.ic_tanuki),
                        contentDescription = null, modifier = Modifier.size(48.dp)
                    )
                    Text("选择运行位置", style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.semantics { heading() })
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        RuntimeOption("这台手机", "在手机上安装、登录和运行 Agent", TanukiGlyph.Terminal, !remote) { remote = false }
                        RuntimeOption("远程主机", "通过 SSH 或中继连接电脑", TanukiGlyph.Layers, remote) { remote = true }
                    }
                    Button(onClick = { if (remote) onComplete(OnboardingFinish.REMOTE) else onContinue() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text(when {
                            remote -> "连接远程电脑"
                            journey.componentsComplete -> "使用本机环境"
                            else -> "在这台手机上准备"
                        })
                    }
                } else if (!snapshot.remote.usingPhone) {
                    Text("切换到这台手机", style = MaterialTheme.typography.headlineMedium)
                    Text("请先断开远程主机，再使用本机环境。")
                    Button(onClick = { onComplete(OnboardingFinish.REMOTE) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("管理远程主机") }
                } else {
                    SetupJourneyContent(journey, snapshot, report.canContinue, onPrepare,
                        onCommand = { command ->
                            if (command == "OPEN_COMPONENTS") onComplete(OnboardingFinish.HOME) else onCommand(command)
                        }, onCancel = onCancelPrepare,
                        onOpenChat = { onComplete(OnboardingFinish.FIRST_MESSAGE) },
                        conversationReady = conversationReady)
                    report.requirements.filter { it.status != RequirementStatus.OK }.forEach { RequirementRow(it) }
                    if (report.blocking) {
                        OutlinedButton(onClick = { onComplete(OnboardingFinish.REMOTE) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("改用远程电脑") }
                    }
                    HorizontalDivider()
                    SetupDependencySummary(components, tools)
                    TextButton(onClick = { showDevice = !showDevice }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (showDevice) "收起设备检查" else "查看设备检查")
                    }
                    if (showDevice) {
                        report.requirements.filter { it.status == RequirementStatus.OK }.forEach { RequirementRow(it) }
                        TextButton(onClick = onRefreshDevice, modifier = Modifier.heightIn(min = 48.dp)) { Text("重新检测") }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun RuntimeOption(title: String, description: String, glyph: TanukiGlyph, selected: Boolean, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val border by animateColorAsState(if (selected) colors.primary else colors.outlineVariant,
        tween(if (TanukiDesign.tokens.reducedMotion) 0 else 140), label = "选择主机")
    Surface(shape = MaterialTheme.shapes.large, color = colors.surface, border = BorderStroke(if (selected) 2.dp else 1.dp, border)) {
        Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = choose)
            .padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TanukiIcon(glyph, tint = if (selected) colors.primary else colors.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            RadioButton(selected = selected, onClick = null)
        }
    }
}

@Composable
private fun RequirementRow(requirement: EnvironmentRequirement) {
    val color = if (requirement.status == RequirementStatus.BLOCKING) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(requirement.title + if (requirement.status == RequirementStatus.OK) " · 满足" else " · 需要注意",
            style = MaterialTheme.typography.titleSmall, color = color)
        Text("当前 ${requirement.actual} · 要求 ${requirement.requirement}", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        requirement.advice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = color) }
    }
}

/** 跳过后保留恢复入口，不把查看过页面当作已经准备好运行环境。 */
@Composable
internal fun OnboardingBannerCard(banner: OnboardingStep, onOpen: () -> Unit, onDismiss: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (banner == OnboardingStep.ENVIRONMENT) "继续准备本机环境" else "继续设置豆芽",
                style = MaterialTheme.typography.titleSmall)
            Row {
                TextButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("继续设置")
                }
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("关闭") }
            }
        }
    }
}
