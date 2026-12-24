package com.tanuki.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import com.tanuki.ui.design.TanukiButton as Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import com.tanuki.ui.design.TanukiOutlinedButton as OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tanuki.web.DshApprovalOutcome
import com.tanuki.web.DshApprovalPresentation
import com.tanuki.web.DshRememberedChoice
import com.tanuki.web.DshRiskLevel
import com.tanuki.web.DshToolArguments

/**
 * 原生审批面板。
 *
 * 只展示当前选中会话的待审批请求；其他会话的请求给出数量提示，避免静默丢失。
 * 允许/拒绝都回传官方 eventId；“记住本次运行”只影响同一会话、同一工具、同一风险等级，
 * 不写 DSH 配置、不跨重启。批量请求逐条编号，高风险允许需要二次确认，降低误点风险。
 */
@Composable
fun DshApprovalPanel(
    state: DshApprovalState,
    sessionId: String?,
    onAnswer: (eventId: String, outcome: DshApprovalOutcome, remember: Boolean) -> Unit,
    onRetry: () -> Unit,
    onClearRemembered: () -> Unit,
    modifier: Modifier = Modifier,
    sessionTitle: String? = null,
    onForgetRemembered: ((DshRememberedChoice) -> Unit)? = null,
    onDismissNotice: () -> Unit = {},
    arrival: Boolean = false
) {
    val pending = state.pendingFor(sessionId)
    val others = state.otherPendingCount(sessionId)
    if (!state.shouldShowPanel()) return
    val sessionLabel = sessionTitle?.takeIf { it.isNotBlank() }
        ?: sessionId?.let { "会话 ${it.take(8)}" }
        ?: "当前会话"
    Column(
        modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (pending.isEmpty()) "工具权限" else "审批请求",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.weight(1f))
            if (!state.ready || pending.size > 1 || arrival) {
                Text(
                    when {
                        !state.ready -> if (state.connecting) "连接中" else "已断开"
                        arrival -> "有新请求 · ${pending.size} 项"
                        else -> "${pending.size} 项待处理"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        state.error?.let { message ->
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("审批通道异常", fontWeight = FontWeight.SemiBold)
                        SelectionContainer { Text(message, style = MaterialTheme.typography.bodySmall) }
                        if (state.pending.isNotEmpty()) {
                            Text(
                                "重新连接后可继续审批",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                    TextButton(onClick = onRetry, enabled = !state.connecting) { Text("重试连接") }
                }
            }
        }
        state.notice?.let { notice ->
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        notice,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = onDismissNotice) { Text("知道了") }
                }
            }
        }
        if (others > 0) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "其他会话还有 $others 项待处理",
                    Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        pending.forEachIndexed { index, item ->
            key(item.request.eventId) {
                ApprovalCard(
                    item = item,
                    ready = state.ready,
                    ordinal = index + 1,
                    total = pending.size,
                    sessionLabel = sessionLabel,
                    onAnswer = onAnswer
                )
            }
        }
        if (state.remembered.isNotEmpty()) {
            RememberedChoices(state.remembered, onForgetRemembered, onClearRemembered)
        }
        if (state.connecting) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    "正在连接…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 已记住的选择列表：可逐条查看并撤销。
 *
 * 撤销只影响之后到达的相同会话/工具/风险请求；已经回传官方的结果不会伪造撤回。
 */
@Composable
private fun RememberedChoices(
    choices: List<DshRememberedChoice>,
    onForget: ((DshRememberedChoice) -> Unit)?,
    onClear: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "已记住 ${choices.size} 项选择",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "仅本次运行有效，撤销后恢复询问",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onClear) { Text("全部清除") }
            }
            choices.forEach { choice ->
                key(choice.id) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "${choice.toolName} · ${choice.outcomeLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "风险 ${choice.risk.label} · 会话 ${choice.sessionId.take(8)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (DshApprovalActions.canForget(onForget)) {
                            TextButton(onClick = { onForget?.invoke(choice) }) { Text("撤销") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ApprovalCard(
    item: DshPendingApproval,
    ready: Boolean,
    ordinal: Int,
    total: Int,
    sessionLabel: String,
    onAnswer: (String, DshApprovalOutcome, Boolean) -> Unit
) {
    // 参数补齐、风险变化或切换连接时，取消已经点过的确认。二次确认不跨页面恢复。
    var keep by remember(item.request, item.arguments, item.risk, ready) { mutableStateOf(false) }
    var details by remember(item.request, item.arguments) { mutableStateOf(false) }
    var confirming by remember(item, ready, keep) { mutableStateOf(false) }
    val highRisk = item.risk.level == DshRiskLevel.HIGH
    val canAnswer = ready && !item.answering
    val canAllow = canAnswer && item.approvalBlocked == null
    val colors = MaterialTheme.colorScheme
    val reason = item.request.displayReason ?: item.request.reason
    val summary = remember(item.arguments) { DshApprovalPresentation.summarize(item.arguments) }
    val command = remember(item.arguments) { DshToolArguments.command(item.arguments) }
    val directory = remember(item.arguments) { DshToolArguments.cwd(item.arguments) }
    val escalation = remember(item.arguments) { DshApprovalPresentation.requestsFullAccess(item.arguments) }
    Surface(
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        (if (total > 1) "$ordinal/$total · " else "") + item.request.toolName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        listOfNotNull(item.request.source?.takeIf { it.isNotBlank() }, sessionLabel).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                DshRiskPill(item.risk.level, item.risk.summary)
            }
            Text(
                when {
                    item.request.unknownTool -> "无法识别该工具，只能拒绝"
                    item.lookupPending -> "正在读取工具参数…"
                    item.lookupError != null -> "未能读取参数，暂时只能拒绝"
                    escalation -> "请求在沙箱外执行，命令可访问豆芽有权读写的文件。"
                    else -> item.risk.summary
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (highRisk || item.lookupError != null) colors.error else colors.onSurface
            )
            if (summary != null) {
                Surface(
                    color = colors.surfaceContainerLow,
                    shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SelectionContainer {
                            Text(
                                command ?: summary.headline,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        if (directory != null && directory != summary.headline) {
                            Text(directory, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                }
            } else if (!reason.isNullOrBlank()) {
                Text(reason, style = MaterialTheme.typography.bodyMedium)
            }
            if (!item.arguments.isNullOrBlank() || (reason != null && summary != null)) {
                TextButton(onClick = { details = !details }) {
                    Text(if (details) "收起详情" else "查看原因和参数")
                }
                if (details) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (summary != null && !reason.isNullOrBlank()) {
                                Text(reason, style = MaterialTheme.typography.bodySmall)
                            }
                            DshToolArguments.pretty(item.arguments)?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
            if (item.approvalBlocked == null && !item.automatic) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = keep, onCheckedChange = { keep = it }, enabled = canAllow)
                    Text("本次运行记住选择", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (keep) {
                Text(
                    "此会话中，同一工具和风险等级将自动沿用本次选择，即使命令内容不同。",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (highRisk) colors.error else colors.onSurfaceVariant
                )
            }
            if (item.automatic || item.answering) {
                Text(if (item.automatic) "正在沿用已记住的选择…" else "正在提交…",
                    style = MaterialTheme.typography.bodySmall)
            }
            item.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f), enabled = canAnswer,
                    onClick = { onAnswer(item.request.eventId, DshApprovalOutcome.REJECTED, keep && canAllow) }
                ) { Text("拒绝") }
                Button(
                    modifier = Modifier.weight(1.3f), enabled = canAllow,
                    onClick = {
                        if (highRisk && !confirming) confirming = true
                        else {
                            confirming = false
                            onAnswer(item.request.eventId, DshApprovalOutcome.ALLOWED_ONCE, keep)
                        }
                    }
                ) {
                    Text(when {
                        confirming -> "确认允许高风险"
                        keep -> "允许并记住"
                        else -> "允许一次"
                    })
                }
            }
        }
    }
}

/** 审批组件的接线安全策略：未提供单条撤销回调时，界面不得显示可点击但无效的“撤销”。 */
object DshApprovalActions {
    fun canForget(onForget: ((DshRememberedChoice) -> Unit)?): Boolean = onForget != null
}
