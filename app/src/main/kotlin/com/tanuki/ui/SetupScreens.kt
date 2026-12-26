package com.tanuki.ui

import com.tanuki.ui.design.TanukiOutlinedButton as OutlinedButton

import com.tanuki.ui.design.TanukiButton as Button

import com.tanuki.power.DeviceCondition
import com.tanuki.power.DeviceConditionState

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.tanuki.runtime.*
import com.tanuki.ui.design.TanukiPillButton
import com.tanuki.ui.design.TanukiPillButtonTone

@Composable
internal fun SetupOverview(model:TanukiUiModel,c:TanukiUiCallbacks,openDsh:()->Unit,onOpenStorage:()->Unit={},onOpenHosts:()->Unit={}) {
    val s=model.snapshot
    val comp=model.components
    val toolsPassed=model.tools.passed && model.tools.ubuntuMarker.startsWith("${comp.ubuntuVersion} ") && comp.nodeInstalled
    val complete=listOf(comp.ubuntuInstalled,comp.nodeInstalled,toolsPassed,comp.dshInstalled)
    var step by rememberSaveable { mutableIntStateOf(complete.indexOfFirst { !it }.takeIf { it>=0 } ?: 3) }
    var showSteps by rememberSaveable { mutableStateOf(false) }
    var showPermissions by rememberSaveable { mutableStateOf(false) }
    val ready=complete.take(3).all { it } && s.environment==EnvironmentState.READY
    if (!showSteps) {
        val stepInfo = rememberSetupJourney(s, comp, model.tools)
        val journey = if (stepInfo.command in setOf("RESUME_UPDATE", "START") && c.environmentStopped())
            stepInfo.copy(detail = DSH_ENVIRONMENT_STOPPED, action = null, command = null)
        else stepInfo
        val report = model.onboarding?.device?.let { com.tanuki.onboarding.OnboardingEnvironment.evaluate(it) }
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("这台手机", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                SetupJourneyContent(journey, s, canPrepare = report?.canContinue != false,
                    onPrepare = c.onboardingPrepare,
                    onCommand = { if (it == "OPEN_COMPONENTS") showSteps = true else c.command(it) },
                    onCancel = c.onboardingCancelPrepare, onOpenChat = openDsh,
                    conversationReady = model.cookieReady)
            }
        }
        if (journey.phase == SetupJourneyPhase.FAILED) s.displayFailure()?.let { failure ->
            failure.primaryAction.takeIf { it.kind != FailureActionKind.RETRY }?.let { action ->
                TextButton(onClick = {
                    performFailureAction(failure, action.kind, c, onOpenStorage,
                        onViewVersions = { showSteps = true }, onSwitchSource = { showSteps = true })
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(action.label) }
            }
            failure.secondaryAction?.let { action ->
                TextButton(onClick = {
                    performFailureAction(failure, action.kind, c, onOpenStorage,
                        onViewVersions = { showSteps = true }, onSwitchSource = { showSteps = true })
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(action.label) }
            }
        }
        if (report?.blocking == true) {
            report.requirements.filter { it.status == com.tanuki.onboarding.RequirementStatus.BLOCKING }.forEach {
                SetupCaption(it.advice ?: "${it.title}：${it.actual}，要求 ${it.requirement}")
            }
        }
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                ActionRow("远程主机", s.remote.host.takeIf { s.remote.agentConnectionId != null }, onClick = onOpenHosts)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ActionRow("管理 DSH 对话", "会话、模型与权限", onClick = c.openSessionManager)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ActionRow("组件与下载设置", onClick = { showSteps = true })
                if (ready) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(if (showPermissions) "收起权限说明" else "权限说明", onClick = { showPermissions = !showPermissions })
                    if (showPermissions) SandboxGuidance(s)
                }
            }
        }
        RecoveryGuidance(s,c)
        RuntimeRecoveryCard(s,c,comp,onOpenStorage)
        DeviceConditionBanner(model.deviceCondition)
        return
    }
    BackHandler(enabled=showSteps) { showSteps=false }
    TextButton(onClick={showSteps=false}, modifier=Modifier.heightIn(min=48.dp)) { Text("返回准备页面") }
    val controls = model.componentControls
    LaunchedEffect(step,s.setupIdle,controls,comp.incompleteNode,comp.selectedUbuntuVersion,comp.selectedNodeVersion,comp.ubuntuAutomatic,comp.nodeAutomatic) {
        if(s.setupIdle) {
            if(step==0 && controls.canSelect(RuntimeComponent.UBUNTU, comp) && comp.ubuntuAutomatic && !comp.ubuntuInstalled && model.ubuntuSpeed.measuredAtMillis==0L && !model.ubuntuSpeed.running)c.testSources(RuntimeComponent.UBUNTU)
            if(step==1 && controls.canSelect(RuntimeComponent.NODE, comp) && comp.nodeAutomatic && !comp.nodeInstalled && model.nodeSpeed.measuredAtMillis==0L && !model.nodeSpeed.running)c.testSources(RuntimeComponent.NODE)
        }
    }
    if (step == 3) {
        // 每次进入只自动查询一次。已有查询也算一次，取消或失败后由用户手动刷新。
        val checking = s.versionActivity == UpdateState.CHECKING || s.update == UpdateState.CHECKING
        var requested by rememberSaveable { mutableStateOf(checking || model.versions.isNotEmpty()) }
        LaunchedEffect(checking, s.setupIdle) {
            if (!requested && (checking || s.setupIdle)) {
                requested = true
                if (!checking && model.versions.isEmpty()) c.checkUpdates()
            }
        }
    }
    val steps=listOf(
        SetupGuideStep("ubuntu","系统组件","为助手准备系统组件，请先完成安装。",complete[0]),
        SetupGuideStep("node","运行组件","为助手准备运行组件，请继续安装。",complete[1]),
        SetupGuideStep("tools","基础工具","检查基础工具，只安装缺失的组件。",complete[2]),
        SetupGuideStep("dsh","DSH（可选）","其他助手可以单独安装。",complete[3]))
    val prerequisite=when {
        step>0 && controls.nodeRequiresUbuntu && !comp.ubuntuInstalled -> 0
        step>1 && !comp.nodeInstalled -> 1
        step==3 && !toolsPassed -> 2
        else -> null
    }
    SetupGuide(steps,step,onStep={step=it},busy=s.setupBusy,
        isReady=ready,
        onOpenDsh={if(comp.dshInstalled && s.service!=ServiceState.RUNNING)c.command("START");openDsh()}) {
        if(s.service==ServiceState.RUNNING)SetupCaption("请先停止 DSH 再安装或更换组件。停止会中断当前任务。")
        if(prerequisite!=null)SetupPanel {
            Text("先完成 ${steps[prerequisite].title}",style=MaterialTheme.typography.titleMedium)
            SetupCaption("请先完成前一步安装；查看其他步骤不会中断安装。")
            OutlinedButton(onClick={step=prerequisite},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {
                Text("返回上一步")
            }
        } else if(step==2)FoundationTools(model,c) else EnvironmentSection(model,c,step,onOpenStorage)
        s.download?.takeIf { it.component!=steps[step].id }?.let { progress ->
            SetupPanel {
                Text("安装仍在继续",style=MaterialTheme.typography.titleMedium)
                ComponentDownloadProgress(ComponentProgressModel(s.stage,progress.source,progress.received,
                    progress.total,progress.bytesPerSecond,progress.reused))
                TextButton(onClick={step=steps.indexOfFirst { it.id==progress.component }.takeIf { it>=0 } ?: step}) {
                    Text("查看安装进度")
                }
            }
        }
        if(step==3 && comp.dshInstalled)SandboxGuidance(s)
    }
    DeviceConditionBanner(model.deviceCondition)
    OperationCard(s,c,onOpenStorage)
    RuntimeRecoveryCard(s,c,model.components,onOpenStorage)
    RecoveryGuidance(s,c)
}

@Composable
private fun RecoveryGuidance(s:Snapshot,c:TanukiUiCallbacks) {
    if(s.update==UpdateState.RECOVERY_REQUIRED)SetupPanel {
        Text("上次更新需要确认",style=MaterialTheme.typography.titleMedium)
        val stopped = c.environmentStopped()
        SetupCaption(if (stopped) DSH_ENVIRONMENT_STOPPED else "请检查当前版本，或恢复对应的数据备份后继续。")
        TextButton(onClick={c.command("RESUME_UPDATE")},enabled=s.setupIdle && !stopped) { Text("检查当前版本") }
    }
}


@Composable
internal fun RuntimeRecoveryCard(
    s: Snapshot,
    c: TanukiUiCallbacks,
    components: ComponentInventory = ComponentInventory(),
    onOpenStorage: () -> Unit = {}
) {
    val recovery = s.recovery
    val activeRuntimeFailure = s.displayFailure()?.takeIf { it.domain == FailureDomain.RUNTIME }
    // 正常模式已在执行新操作时，不把历史失败再画成需要处理的当前故障。
    // 安全模式仍保留说明，正在启动时不展示来自旧代次的失败动作。
    if (recovery.mode == RecoveryMode.NORMAL && (s.service == ServiceState.RUNNING || s.operationActive)) return
    if (recovery.mode == RecoveryMode.NORMAL && recovery.lastFailure == null && activeRuntimeFailure == null) return
    val fallback = recovery.lastFailure?.let {
        FailureCatalog.fromRuntimeFailure(it, recovery, s.error, recovery.lastFailureAtMillis, recovery.restartAttempts)
    }
    val failure = if (s.operationActive) null else activeRuntimeFailure ?: fallback
    var showVersions by rememberSaveable { mutableStateOf(false) }

    val environmentStopped = c.environmentStopped()
    val trialHint = if (!environmentStopped && recovery.mode == RecoveryMode.SAFE) c.normalModeHint() else null
    fun enabled(kind: FailureActionKind) = !s.setupBusy && when (kind) {
        FailureActionKind.TRY_NORMAL -> !environmentStopped && trialHint == null
        FailureActionKind.RETRY, FailureActionKind.RESTART, FailureActionKind.SAFE_MODE -> !environmentStopped
        else -> true
    }

    fun runAction(kind: FailureActionKind) {
        when (kind) {
            FailureActionKind.RETRY, FailureActionKind.RESTART -> c.command("START")
            FailureActionKind.TRY_NORMAL -> c.command("RECOVERY_TRIAL")
            FailureActionKind.SAFE_MODE -> c.command("RECOVERY_SAFE")
            FailureActionKind.CLEAN_CACHE -> c.command("CACHE")
            FailureActionKind.OPEN_STORAGE -> onOpenStorage()
            FailureActionKind.OPEN_SETTINGS -> c.appSettings()
            else -> Unit
        }
    }

    SetupPanel {
        Text(
            when (recovery.mode) {
                RecoveryMode.SAFE -> "正在使用安全模式"
                RecoveryMode.PROBATION -> "正在试用正常模式"
                RecoveryMode.NORMAL -> failure?.title ?: "恢复助手"
            },
            style = MaterialTheme.typography.titleMedium
        )
        if (environmentStopped) SetupCaption(DSH_ENVIRONMENT_STOPPED)
        else if (trialHint != null) SetupCaption(trialHint)
        if (failure != null) {
            Text(failure.reason, style = MaterialTheme.typography.bodyMedium)
            if (recovery.lastFailureAtMillis > 0L) {
                SetupCaption("上次发生在 ${recoveryTime(recovery.lastFailureAtMillis)}" +
                    if (recovery.restartAttempts > 0) " · 已自动重试 ${recovery.restartAttempts} 次" else "")
            }
            TanukiPillButton(
                text = failure.primaryAction.label,
                onClick = { runAction(failure.primaryAction.kind) },
                enabled = enabled(failure.primaryAction.kind),
                tone = TanukiPillButtonTone.Filled,
                modifier = Modifier.fillMaxWidth()
            )
            failure.secondaryAction?.let { secondary ->
                TanukiPillButton(
                    text = secondary.label,
                    onClick = { runAction(secondary.kind) },
                    enabled = enabled(secondary.kind),
                    tone = TanukiPillButtonTone.Outline,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        when (recovery.mode) {
            RecoveryMode.SAFE -> {
                SetupCaption("安全模式不加载你的插件和设置；对话和工作区保留，请手动试用正常模式。")
                if (s.update == UpdateState.RESTORED_PENDING_CHECK) SetupCaption("恢复检查尚未完成，请在正常模式启动助手。")
                if (failure == null || failure.primaryAction.kind != FailureActionKind.TRY_NORMAL) {
                    TanukiPillButton(
                        text = "试用正常模式",
                        onClick = { c.command("RECOVERY_TRIAL") },
                        enabled = enabled(FailureActionKind.TRY_NORMAL),
                        tone = TanukiPillButtonTone.Filled,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                SetupCaption("两分钟内再次失败会回到安全模式；中断任务请确认状态后再继续。")
            }
            RecoveryMode.PROBATION -> {
                SetupCaption(if (s.service == ServiceState.RUNNING) "正在加载插件和设置；两分钟内再失败会回到安全模式，中断任务请手动继续。" else "正常模式试用已中断，请重新启动或返回安全模式；中断任务请手动继续。")
                if (failure == null || failure.primaryAction.kind != FailureActionKind.SAFE_MODE) {
                    TanukiPillButton(
                        text = "返回安全模式",
                        onClick = { c.command("RECOVERY_SAFE") },
                        enabled = !s.setupBusy && !environmentStopped,
                        tone = TanukiPillButtonTone.Outline,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            RecoveryMode.NORMAL -> {
                SetupCaption(if (s.service == ServiceState.RUNNING) "助手已正常运行，请确认中断任务的状态后再继续。" else "助手尚未运行，请查看当前状态后重新启动；中断任务请手动继续。")
            }
        }

        // 恢复卡始终保留清理与换版本入口，用户不用回工作台找组件维护。
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (failure?.primaryAction?.kind != FailureActionKind.CLEAN_CACHE &&
                failure?.secondaryAction?.kind != FailureActionKind.CLEAN_CACHE
            ) {
                TanukiPillButton(
                    text = "清理下载缓存",
                    onClick = { c.command("CACHE") },
                    enabled = !s.setupBusy,
                    tone = TanukiPillButtonTone.Outline,
                    modifier = Modifier.weight(1f)
                )
            }
            TanukiPillButton(
                text = "切换版本",
                onClick = { showVersions = true },
                enabled = !s.setupBusy,
                tone = TanukiPillButtonTone.Outline,
                modifier = Modifier.weight(1f)
            )
        }
    }

    if (showVersions) DshVersionManagerDialog(
        activeVersion = s.dsh,
        idle = s.setupIdle,
        inventoryKey = components.installedDshVersions,
        load = c.loadInstalledDsh,
        onSwitch = c.switchInstalledDsh,
        switchHint = c.maintenanceHints().switchDsh,
        onUninstall = c.uninstallInstalledDsh,
        onDismiss = { showVersions = false })
}

private fun recoveryTime(millis: Long): String = runCatching {
    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(millis))
}.getOrDefault("较早时间")

/**
 * 设备降级状态卡片。只在非正常状态出现，明确说明原因、降级额度和恢复方式，
 * 避免用户把后台更新延后误解为任务被中止。
 */
@Composable
private fun DeviceConditionBanner(state: DeviceConditionState) {
    if (!state.enabled || (state.condition == DeviceCondition.NORMAL && state.reasons.isEmpty())) return
    SetupPanel {
        Text("设备状态 · ${state.condition.label}", style = MaterialTheme.typography.titleMedium)
        SetupCaption(state.reasonText())
        SetupCaption("已调整后台活动，当前任务保持运行。")
        if (state.deferredChecks.isNotEmpty()) {
            SetupCaption("后台更新检查已延后，状态恢复后继续；助手和当前下载保持运行。")
        } else {
            SetupCaption("助手和当前操作保持运行，可在设置中调整后台选项。")
        }
    }
}

@Composable
internal fun FoundationTools(model:TanukiUiModel,c:TanukiUiCallbacks) {
    val s=model.snapshot
    val current=model.tools.checked && model.tools.ubuntuMarker.startsWith("${model.components.ubuntuVersion} ")
    val groups=listOf(
        "版本管理与网络工具" to setOf("git","curl","ca-certificates"),
        "脚本与开发工具" to setOf("python3","python3-venv"),
        "远程连接工具" to setOf("openssh-client","openssl"),
        "代码搜索工具" to setOf("ripgrep","jq"),
        "文件压缩工具" to setOf("xz-utils","zip","unzip"),
        "文件查看与同步工具" to setOf("file","less","rsync"),
        "项目构建工具" to setOf("patch","make","pkg-config"),
        "工作区支持工具" to setOf("xdg-user-dirs"),
        "运行支持组件" to setOf("libatomic1","libstdc++6"))
    SetupPanel {
        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            groups.forEachIndexed { index, (name,ids) ->
                Row(Modifier.fillMaxWidth().heightIn(min=44.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text(name,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                    Text(if(!current)"待检查" else if(model.tools.missing.any { it in ids })"需要补齐" else "已通过",
                        style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if(index<groups.lastIndex)HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
            }
        }
        SetupCaption(if(current && model.tools.passed)"基础工具已准备好，可继续安装助手。" else "将安装缺少的基础工具，工作区和助手设置保留，请留意安装进度。")
        SetupCaption("基础工具不会自动开放远程登录或扩大助手权限。")
        if(s.setupBusy && s.phasePercent!=null) {
            Text("${s.phasePercent}%",style=MaterialTheme.typography.headlineLarge,fontFamily=FontFamily.Monospace,color=MaterialTheme.colorScheme.primary)
            LinearProgressIndicator(progress={s.phasePercent/100f},modifier=Modifier.fillMaxWidth())
            SetupCaption("正在${operationStage(s.stage, s.environment, s.update).label}")
        }
        val toolsHint = c.maintenanceHints().tools
        if (toolsHint != null) SetupCaption(toolsHint)
        Button(onClick={c.command("TOOLS")},enabled=toolsHint == null && s.setupIdle &&
            model.components.ubuntuInstalled && model.components.nodeInstalled,
            modifier=Modifier.fillMaxWidth().heightIn(min=52.dp),shape=MaterialTheme.shapes.medium) {
            Text(if(s.setupBusy)"正在检查" else if(current && model.tools.passed)"重新检查" else "检查并补齐")
        }
        if(s.service==ServiceState.RUNNING)SetupCaption("请先停止助手，再检查和修复运行组件。")
    }
}

@Composable
internal fun SandboxGuidance(s:Snapshot) {
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("文件与命令权限",style=MaterialTheme.typography.titleMedium)
        when(s.confinement) {
            Confinement.UNAVAILABLE -> {
                SetupCaption("当前权限下无法执行命令，文件工具仍可使用。")
                SetupCaption("完全权限可访问工作区外文件和网络，请先核对助手权限设置。")
            }
            Confinement.PARTIAL -> SetupCaption("本机命令能力有限，请查看助手权限设置中的可用选项。")
            Confinement.FULL -> SetupCaption("本机可以执行命令，仍遵循你选择的权限设置。")
            Confinement.UNKNOWN -> SetupCaption("命令能力尚未确认，请重新检查运行环境。")
        }
    }
}

@Composable
private fun SetupPanel(content:@Composable ColumnScope.()->Unit) {
    Surface(
        shape=MaterialTheme.shapes.extraLarge,
        color=MaterialTheme.colorScheme.surfaceContainerLow,
        modifier=Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(22.dp),verticalArrangement=Arrangement.spacedBy(14.dp),content=content)
    }
}
@Composable
private fun SetupCaption(text:String)=Text(text,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)

private val Snapshot.setupBusy:Boolean get()=operationActive
private val Snapshot.setupIdle:Boolean get()=!setupBusy && service in setOf(ServiceState.STOPPED,ServiceState.FAILED,ServiceState.INTERRUPTED)
