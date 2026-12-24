package com.tanuki

import com.tanuki.ui.DshAttachmentStatus
import com.tanuki.ui.DshComposerController
import com.tanuki.ui.DshComposerState
import com.tanuki.ui.DshPickedAttachment
import com.tanuki.ui.DshStopOutcome
import com.tanuki.ui.MemoryDshDraftStore
import com.tanuki.web.DshAttachmentKind
import com.tanuki.web.DshComposerClient
import com.tanuki.web.DshComposerRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class DshComposerControllerTest {
    private data class Call(val method: String, val args: JSONObject)

    private class FakeRemote : DshComposerRemote {
        val calls = CopyOnWriteArrayList<Call>()
        var commands: JSONArray = JSONArray()
        var imageLimits: JSONObject = JSONObject()
            .put("maxImageBytes", 10 * 1024 * 1024)
            .put("maxImagesPerMessage", 5)
            .put("maxMessageImageBytes", 20 * 1024 * 1024)
            .put("maxImagePixels", 40_000_000L)
            .put("maxImageDimension", 8192)
        var uploadDelayMillis = 0L
        var commandsDelayMillis = 0L
        var promptDelayMillis = 0L
        var promptFailure: Throwable? = null
        var promptAccepted = true
        var cancelDelayMillis = 0L
        var cancelFailure: Throwable? = null
        var cancelAccepted = true

        override suspend fun call(method: String, args: JSONObject): Any? {
            calls += Call(method, args)
            return when (method) {
                "session/projections" -> JSONObject().put("kind", "sequenced")
                    .put("values", JSONObject().put("imageLimits", imageLimits))
                "commands/list" -> {
                    if (commandsDelayMillis > 0) delay(commandsDelayMillis)
                    commands
                }
                "fileReferences/list" -> JSONArray().put(
                    JSONObject().put("path", "src/Main.kt").put("kind", "file")
                )
                "sessionReferenceResolver/candidates" -> JSONArray().put(
                    JSONObject().put("mention", "@[历史会话](dsh-session:history-1)")
                        .put("sessionId", "history-1").put("label", "历史会话")
                        .put("sameWorkspace", true).put("createdAt", 1L)
                )
                "fileUploads/upload" -> {
                    if (uploadDelayMillis > 0) delay(uploadDelayMillis)
                    JSONObject().put("receiptId", "receipt-1").put(
                        "file",
                        JSONObject().put("attachmentId", "attachment-1")
                            .put("name", "a.txt").put("bytes", 5)
                    )
                }
                "session/prompt" -> {
                    if (promptDelayMillis > 0) delay(promptDelayMillis)
                    promptFailure?.let { throw it }
                    JSONObject().put("accepted", promptAccepted)
                }
                "session/cancel" -> {
                    if (cancelDelayMillis > 0) delay(cancelDelayMillis)
                    cancelFailure?.let { throw it }
                    JSONObject().put("accepted", cancelAccepted)
                }
                "commands/execute" -> JSONObject().put("commandId", "c1")
                    .put("result", JSONObject().put("kind", "success"))
                else -> null
            }
        }
    }

    private fun controller(
        remote: FakeRemote,
        store: MemoryDshDraftStore = MemoryDshDraftStore(),
        onSent: (String) -> Unit = {},
        stopConfirmTimeoutMillis: Long = 4_000L,
        runningStaleTimeoutMillis: Long = 30_000L
    ): DshComposerController = DshComposerController(
        client = DshComposerClient(remote),
        drafts = store,
        scope = CoroutineScope(Dispatchers.Unconfined),
        onSent = onSent,
        timeZoneProvider = { "Asia/Shanghai" },
        stopConfirmTimeoutMillis = stopConfirmTimeoutMillis,
        runningStaleTimeoutMillis = runningStaleTimeoutMillis
    )

    @Test fun flutterDraftAndRevisionAdvanceAsOneValueAndResetOnSwitch() {
        val controller = controller(FakeRemote())
        try {
            controller.setSession("s1")
            repeat(80) { position ->
                val revision = position + 1
                controller.updateText("字".repeat(revision), inputRevision = revision)
                val state = controller.state.value
                assertEquals(revision, state.inputRevision)
                assertEquals("字".repeat(revision), state.text)
            }
            controller.updateText("补全后的文本")
            assertEquals(80, controller.state.value.inputRevision)
            controller.setSession("s2")
            assertEquals(0, controller.state.value.inputRevision)
            assertTrue(controller.state.value.text.isEmpty())
            controller.setSession("s1")
            assertEquals(0, controller.state.value.inputRevision)
            assertEquals("补全后的文本", controller.state.value.text)
        } finally {
            controller.close()
        }
    }

    @Test fun draftIsKeptPerSessionAndFlushedOnSwitch() {
        val store = MemoryDshDraftStore()
        val controller = controller(FakeRemote(), store)
        controller.setSession("s1")
        controller.updateText("第一行\n第二行", 7)
        controller.setSession("s2")
        controller.updateText("另一个会话", 5)
        controller.setSession("s1")
        assertEquals("第一行\n第二行", controller.state.value.text)
        assertEquals("第一行\n第二行", store.read("s1"))
        assertEquals("另一个会话", store.read("s2"))
        controller.close()
        assertNull(controller.state.value.sessionId)
        assertEquals("第一行\n第二行", store.read("s1"))
    }

    @Test fun runningDraftKeepsSendAndIndependentStopAvailable() {
        val empty = DshComposerState(sessionId = "s1", generationRunning = true)
        assertEquals(com.tanuki.ui.DshComposerAction.STOP, empty.primaryAction)
        val draft = empty.copy(text = "补充约束")
        assertEquals(com.tanuki.ui.DshComposerAction.QUEUE, draft.primaryAction)
        assertTrue(draft.canSend)
        assertTrue(draft.showSeparateStop)
        assertFalse(draft.copy(sending = true).canSend)
        assertEquals(com.tanuki.ui.DshComposerAction.SEND, draft.copy(generationRunning = false).primaryAction)
        assertEquals(com.tanuki.ui.DshComposerAction.VOICE, empty.copy(generationRunning = false).primaryAction)
    }

    @Test fun busySendUsesChosenOfficialModeAndKeepsStopUntilOfficialIdle() {
        val remote = FakeRemote()
        val controller = controller(remote)
        controller.setSession("s1")
        controller.setGenerationRunning(true)
        controller.updateText("补充约束")
        controller.send(com.tanuki.ui.DshSendMode.STEER)
        val state = awaitState(controller) { !it.sending && it.notice != null }
        assertTrue(state.generationRunning)
        assertEquals("已提交插话，等待助手下一步处理", state.notice)
        assertEquals("steer", remote.calls.first { it.method == "session/prompt" }
            .args.getJSONObject("request").getString("mode"))
        controller.updateText("下一轮处理")
        controller.send()
        val queued = awaitState(controller) { !it.sending && it.text.isEmpty() }
        assertEquals("已提交到队列，等待助手处理", queued.notice)
        assertTrue(queued.generationRunning)
        controller.close()
    }

    @Test fun sendIntentSurvivesFastReceiptButInvalidSubmissionAndTypingDoNotTriggerIt() {
        val controller = controller(FakeRemote())
        controller.setSession("s1")
        controller.send()
        assertEquals(0L, controller.state.value.sendAttempt)
        controller.updateText("主动发送")
        assertEquals(0L, controller.state.value.sendAttempt)
        controller.send()
        val sent = awaitState(controller) { it.notice == "已发送" }
        assertFalse(sent.sending)
        assertEquals(1L, sent.sendAttempt)
        controller.updateText("只是编辑")
        assertEquals(1L, controller.state.value.sendAttempt)
        controller.setSession("s2")
        assertEquals(0L, controller.state.value.sendAttempt)
        controller.close()
    }

    @Test fun channelCheckCannotReplaceTheNewerDraftEvenWhenBothTextsAreIdentical() {
        for (next in listOf("下一条", "上一条")) {
            val remote = FakeRemote()
            val store = MemoryDshDraftStore()
            val controller = controller(remote, store)
            controller.setSession("s1")
            controller.updateText("上一条", inputRevision = 41)
            controller.updateText(next, inputRevision = 42)
            controller.submitText("上一条", 41, com.tanuki.ui.DshSendMode.QUEUE)
            val state = awaitState(controller) { !it.sending && it.notice?.startsWith("已发送") == true }
            val call = remote.calls.single { it.method == "session/prompt" }
            assertEquals("上一条", call.args.getJSONObject("request")
                .getJSONArray("content").getJSONObject(0).getString("text"))
            assertEquals(next, state.text)
            assertEquals(next, store.read("s1"))
            assertEquals(42, state.inputRevision)
            controller.close()
        }
    }

    @Test fun busySendFailureKeepsDraftAndDoesNotClaimQueued() {
        val remote = FakeRemote().apply { promptFailure = IOException("网络中断") }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.setGenerationRunning(true)
        controller.updateText("保留补充内容")
        controller.send(com.tanuki.ui.DshSendMode.STEER)
        val failed = awaitState(controller) { it.sendFailed }
        assertEquals("保留补充内容", failed.text)
        assertNull(failed.notice)
        assertTrue(failed.generationRunning)
        controller.close()
    }

    @Test fun sendPromptCarriesImageThenTextAndClearsDraft() {
        val remote = FakeRemote()
        val store = MemoryDshDraftStore()
        val controller = controller(remote, store)
        controller.setSession("s1")
        controller.addImages(listOf(image(png(100, 100), "a.png")), controller.captureSessionToken())
        assertEquals(1, controller.state.value.attachments.size)
        controller.updateText("看看这张图", 5)
        controller.send()
        val state = awaitState(controller) { it.notice == "已发送" }
        assertTrue(state.text.isEmpty())
        assertTrue(state.attachments.isEmpty())
        assertEquals("", store.read("s1"))

        val call = remote.calls.first { it.method == "session/prompt" }
        val request = call.args.getJSONObject("request")
        assertEquals("s1", request.getString("sessionId"))
        assertEquals("queue", request.getString("mode"))
        assertEquals("Asia/Shanghai", request.getString("clientTimeZone"))
        assertTrue(request.getString("requestId").isNotBlank())
        val content = request.getJSONArray("content")
        assertEquals(2, content.length())
        assertEquals("image", content.getJSONObject(0).getString("type"))
        assertEquals("image/png", content.getJSONObject(0).getString("mediaType"))
        assertEquals("a.png", content.getJSONObject(0).getString("name"))
        assertEquals("看看这张图", content.getJSONObject(1).getString("text"))
    }

    @Test fun fileUploadsBeforePromptAndUsesReceipt() {
        val remote = FakeRemote().apply { uploadDelayMillis = 20 }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.addFiles(
            listOf(
                DshPickedAttachment(
                    name = "a.txt",
                    mediaType = "text/plain",
                    bytes = "hello".toByteArray(),
                    kind = DshAttachmentKind.FILE
                )
            ),
            controller.captureSessionToken()
        )
        // 上传成功与 worker 收尾是两个状态更新，必须一起等待，避免 CI 上读到中间态。
        val uploaded = awaitState(controller) {
            it.attachments.singleOrNull()?.status == DshAttachmentStatus.UPLOADED && !it.uploadBusy
        }
        assertEquals("receipt-1", uploaded.attachments.single().receiptId)
        assertFalse(uploaded.uploadBusy)

        controller.updateText("处理附件", 4)
        controller.send()
        awaitState(controller) { it.notice == "已发送" }
        val content = remote.calls.first { it.method == "session/prompt" }
            .args.getJSONObject("request").getJSONArray("content")
        assertEquals("file", content.getJSONObject(0).getString("type"))
        assertEquals("receipt-1", content.getJSONObject(0).getString("receiptId"))
        assertEquals("处理附件", content.getJSONObject(1).getString("text"))
    }

    @Test fun slashCommandWaitsForCatalogBeforeTreatingAsPrompt() {
        val remote = FakeRemote().apply {
            commandsDelayMillis = 60
            commands = JSONArray().put(JSONObject().put("name", "compact").put("description", "压缩"))
        }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.updateText("/compact", 8)
        controller.send()
        assertTrue(controller.state.value.error.orEmpty().contains("正在读取斜杠命令"))
        assertFalse(remote.calls.any { it.method == "session/prompt" || it.method == "commands/execute" })
        awaitState(controller) { it.commandsLoaded }
        controller.send()
        awaitState(controller) { it.notice == "已发送" }
        assertTrue(remote.calls.any { it.method == "commands/execute" })
    }

    @Test fun knownSlashCommandUsesExecuteAndHonorsAttachmentPolicy() {
        val remote = FakeRemote().apply {
            commands = JSONArray()
                .put(JSONObject().put("name", "compact").put("description", "压缩"))
                .put(
                    JSONObject().put("name", "goal").put("description", "目标")
                        .put("input", JSONObject().put("hint", "目标").put("attachments", true))
                )
        }
        val controller = controller(remote)
        controller.setSession("s1")
        awaitState(controller) { it.commands.size == 2 }

        controller.updateText("/compact", 8)
        controller.addImages(listOf(image(png(20, 20), "a.png")), controller.captureSessionToken())
        controller.send()
        assertTrue(controller.state.value.error.orEmpty().contains("不接受附件"))
        assertFalse(remote.calls.any { it.method == "commands/execute" })

        controller.removeAttachment(controller.state.value.attachments.single().id)
        controller.send()
        val compactState = awaitState(controller) { it.notice == "已发送" }
        // 斜杠命令不一定产生生成回合，不能凭命令成功就显示停止入口。
        assertFalse(compactState.generationRunning)
        val compact = remote.calls.first { it.method == "commands/execute" }
        assertEquals("/compact", compact.args.getString("line"))
        assertEquals(0, compact.args.getJSONArray("submittedAttachments").length())

        controller.updateText("/goal 完成目标", 8)
        controller.addImages(listOf(image(png(20, 20), "b.png")), controller.captureSessionToken())
        controller.send()
        awaitState(controller) { it.notice == "已发送" }
        val goal = remote.calls.filter { it.method == "commands/execute" }.last()
        assertEquals(1, goal.args.getJSONArray("submittedAttachments").length())
        assertEquals("image", goal.args.getJSONArray("submittedAttachments").getJSONObject(0).getString("type"))
    }

    @Test fun oversizeImageIsRejectedWithChineseMessage() {
        val remote = FakeRemote().apply {
            imageLimits = JSONObject()
                .put("maxImageBytes", 1024)
                .put("maxImagesPerMessage", 2)
                .put("maxMessageImageBytes", 2048)
                .put("maxImagePixels", 1_000_000L)
                .put("maxImageDimension", 1000)
        }
        val controller = controller(remote)
        controller.setSession("s1")
        awaitState(controller) { it.limits.maxImageBytes == 64 * 1024 }
        controller.addImages(listOf(image(png(100, 100) + ByteArray(70 * 1024), "big.png")), controller.captureSessionToken())
        assertTrue(controller.state.value.attachments.isEmpty())
        assertTrue(controller.state.value.error.orEmpty().contains("单张图片不能超过"))
    }

    @Test fun mentionCandidatesLoadFromSessionsAndFiles() {
        val controller = controller(FakeRemote())
        controller.setSession("s1")
        controller.updateText("看看 @a", 6)
        val state = awaitState(controller) { it.mentionCandidates.size == 2 }
        assertEquals("a", state.mentionQuery?.query)
        assertTrue(state.mentionCandidates[0] is com.tanuki.ui.DshMentionCandidate.Session)
        assertTrue(state.mentionCandidates[1] is com.tanuki.ui.DshMentionCandidate.File)
        assertEquals("@[历史会话](dsh-session:history-1)", state.mentionCandidates[0].insertion)
        assertEquals("@src/Main.kt", state.mentionCandidates[1].insertion)
    }

    @Test fun sendKeepsEditsMadeWhileWaitingForResponse() {
        val remote = FakeRemote().apply { promptDelayMillis = 80 }
        val store = MemoryDshDraftStore()
        val controller = controller(remote, store)
        controller.setSession("s1")
        controller.addImages(listOf(image(png(20, 20), "old.png")), controller.captureSessionToken())
        controller.updateText("A", 1)
        controller.send()
        controller.updateText("B", 1)
        controller.addImages(listOf(image(png(21, 21), "new.png")), controller.captureSessionToken())
        val state = awaitState(controller) { it.notice?.startsWith("已发送") == true }
        assertEquals("B", state.text)
        assertEquals(listOf("new.png"), state.attachments.map { it.name })
        assertEquals("B", store.read("s1"))
        assertTrue(state.notice!!.contains("新编辑已保留"))
    }

    @Test fun restoredPickerResultWithoutTokenIsRejected() {
        val controller = controller(FakeRemote())
        controller.setSession("s1")
        assertFalse(controller.canApplyAttachmentResult(null))
        assertTrue(controller.canApplyAttachmentResult(controller.captureSessionToken()))
    }

    @Test fun staleAttachmentTokenIsRejectedAfterSessionSwitch() {
        val controller = controller(FakeRemote())
        controller.setSession("s1")
        val token = controller.captureSessionToken()
        controller.setSession("s2")
        assertFalse(controller.isCurrentSession(token))
        controller.addImages(listOf(image(png(20, 20), "stale.png")), token)
        assertTrue(controller.state.value.attachments.isEmpty())
        val current = controller.captureSessionToken()
        assertTrue(controller.isCurrentSession(current))
        controller.addImages(listOf(image(png(20, 20), "current.png")), current)
        assertEquals(listOf("current.png"), controller.state.value.attachments.map { it.name })
    }

    @Test fun failedSendKeepsDraftAndAttachments() {
        val remote = FakeRemote().apply { promptFailure = IOException("网络请求失败") }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.updateText("不要丢", 3)
        controller.addImages(listOf(image(png(20, 20), "a.png")), controller.captureSessionToken())
        controller.send()
        val state = awaitState(controller) { it.error != null }
        assertTrue(state.error!!.contains("网络请求失败"))
        assertEquals("不要丢", state.text)
        assertEquals(1, state.attachments.size)
        assertFalse(state.sending)
    }

    @Test fun officialAttachmentErrorMapsToChineseMessage() {
        val remote = FakeRemote().apply {
            promptFailure = com.tanuki.web.DshApiException("attachment/too-large")
        }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.updateText("发送", 2)
        controller.send()
        val state = awaitState(controller) { it.error != null }
        val error = state.error.orEmpty()
        assertTrue(error.contains("附件超过官方大小限制"))
        assertFalse(error.contains("attachment/too-large"))
    }

    @Test fun rejectedPromptKeepsDraft() {
        val remote = FakeRemote().apply { promptAccepted = false }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.updateText("保留", 2)
        controller.send()
        val state = awaitState(controller) { it.error != null }
        assertTrue(state.error!!.contains("未接受"))
        assertEquals("保留", state.text)
    }

    @Test fun onSentReceivesSessionId() = runBlocking {
        // notice 在回调前发布；等待回调自己的完成信号，不能以状态更新推断回调已执行。
        val sent = kotlinx.coroutines.CompletableDeferred<String>()
        val controller = controller(FakeRemote(), onSent = { sent.complete(it) })
        controller.setSession("s1")
        controller.updateText("发送", 2)
        controller.send()
        assertEquals("s1", withTimeout(2_000) { sent.await() })
        assertEquals("已发送", controller.state.value.notice)
        controller.close()
    }

    @Test fun failedSendCanBeResentWithoutLosingDraft() {
        val remote = FakeRemote().apply { promptFailure = IOException("网络请求失败") }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.updateText("重试内容", 4)
        controller.send()
        val failed = awaitState(controller) { it.sendFailed }
        assertTrue(failed.error.orEmpty().contains("网络请求失败"))
        assertEquals("重试内容", failed.text)
        assertFalse(failed.sending)

        remote.promptFailure = null
        controller.send()
        val sent = awaitState(controller) { it.notice == "已发送" }
        assertTrue(sent.text.isEmpty())
        assertFalse(sent.sendFailed)
        assertEquals(2, remote.calls.count { it.method == "session/prompt" })
    }

    @Test fun switchingSessionDoesNotCarryAttachmentsOrOtherDraft() {
        val controller = controller(FakeRemote())
        controller.setSession("s1")
        controller.updateText("会话一草稿", 5)
        controller.addImages(listOf(image(png(20, 20), "a.png")), controller.captureSessionToken())
        assertEquals(1, controller.state.value.attachments.size)

        controller.setSession("s2")
        assertTrue(controller.state.value.text.isEmpty())
        assertTrue(controller.state.value.attachments.isEmpty())
        controller.updateText("会话二草稿", 5)

        controller.setSession("s1")
        assertEquals("会话一草稿", controller.state.value.text)
        // 附件不跨会话保留，避免把上一个会话的图片发到新会话。
        assertTrue(controller.state.value.attachments.isEmpty())
    }

    @Test fun cancelingUploadRemovesAttachmentAndLateResultDoesNotReturn() {
        val remote = FakeRemote().apply { uploadDelayMillis = 200 }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.addFiles(
            listOf(
                DshPickedAttachment(
                    name = "a.txt",
                    mediaType = "text/plain",
                    bytes = "hello".toByteArray(),
                    kind = DshAttachmentKind.FILE
                )
            ),
            controller.captureSessionToken()
        )
        val uploading = awaitState(controller) {
            it.attachments.singleOrNull()?.status == DshAttachmentStatus.UPLOADING
        }
        val id = uploading.attachments.single().id
        controller.removeAttachment(id)
        assertTrue(controller.state.value.attachments.isEmpty())
        assertTrue(controller.state.value.notice.orEmpty().contains("已取消上传"))
        Thread.sleep(350)
        assertTrue(controller.state.value.attachments.isEmpty())
        assertFalse(controller.state.value.uploadBusy)
    }

    @Test fun stopAcceptedWaitsForOfficialIdleBeforeStopped() {
        val remote = FakeRemote()
        val controller = controller(remote)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("运行中", 3)
        controller.send()
        awaitState(controller) { it.notice == "已发送" }
        assertTrue(controller.state.value.generationRunning)

        controller.requestStop()
        // accepted 后先保持“正在停止”，不能立刻隐藏停止入口或宣称已停止。
        val requested = awaitState(controller) { it.stopOutcome == DshStopOutcome.REQUESTED }
        assertTrue(requested.generationRunning)
        assertTrue(requested.stopping)
        assertTrue(requested.notice.orEmpty().contains("正在结束本次回复"))
        assertTrue(remote.calls.any { it.method == "session/cancel" })

        controller.setGenerationRunning(false)
        val stopped = awaitState(controller) { it.stopOutcome == DshStopOutcome.STOPPED }
        assertFalse(stopped.generationRunning)
        assertFalse(stopped.stopping)
        assertTrue(stopped.notice.orEmpty().contains("已结束本次回复"))
    }

    @Test fun stopTimeoutReopensStopEntryAndKeepsRequested() {
        val remote = FakeRemote()
        val controller = controller(remote, stopConfirmTimeoutMillis = 40)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("运行中", 3)
        controller.send()
        awaitState(controller) { it.notice == "已发送" }

        controller.requestStop()
        awaitState(controller) { it.stopping && it.stopOutcome == DshStopOutcome.REQUESTED }
        // 官方迟迟未给 idle：超时后停止入口重新可用，但状态仍是“仍在收尾”。
        val timedOut = awaitState(controller) {
            !it.stopping && it.stopOutcome == DshStopOutcome.REQUESTED
        }
        assertTrue(timedOut.generationRunning)
        assertTrue(timedOut.notice.orEmpty().contains("仍在收尾"))

        controller.setGenerationRunning(false)
        awaitState(controller) { it.stopOutcome == DshStopOutcome.STOPPED }
    }

    @Test fun staleStopResponseDoesNotAffectReenteredSession() {
        val remote = FakeRemote().apply { cancelDelayMillis = 120 }
        val controller = controller(remote)
        controller.setSession("A")
        controller.setGenerationRunning(false)
        controller.updateText("运行中", 3)
        controller.send()
        awaitState(controller) { it.notice == "已发送" }
        controller.requestStop()

        // 停止请求还在等待时切到 B 再切回 A；旧回执必须被代次拒绝。
        controller.setSession("B")
        controller.setSession("A")
        Thread.sleep(220)
        assertNull(controller.state.value.stopOutcome)
        assertNull(controller.state.value.error)
        assertFalse(controller.state.value.stopping)

        controller.setGenerationRunning(true)
        controller.requestStop()
        val requested = awaitState(controller) { it.stopOutcome == DshStopOutcome.REQUESTED }
        assertNull(requested.error)
    }

    @Test fun stopDoesNotCancelDelayedPromptReceipt() {
        val remote = FakeRemote().apply { promptDelayMillis = 120 }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("B", 1)
        controller.send()
        assertTrue(controller.state.value.sending)

        controller.requestStop()
        val requested = awaitState(controller) { it.stopOutcome == DshStopOutcome.REQUESTED }
        // 停止请求在 prompt 回执前被接受；提交回执必须继续走完，不能被 cancel。
        assertTrue(requested.sending)

        val sent = awaitState(controller) { it.notice == "已发送" }
        assertFalse(sent.sending)
        assertFalse(sent.sendFailed)
        assertEquals(1, remote.calls.count { it.method == "session/prompt" })
        // prompt 回执不能把仍在收尾的停止状态清掉。
        assertEquals(DshStopOutcome.REQUESTED, sent.stopOutcome)

        controller.setGenerationRunning(false)
        awaitState(controller) { it.stopOutcome == DshStopOutcome.STOPPED }
    }

    @Test fun stopFailureKeepsRunningAndShowsFailure() {
        val remote = FakeRemote().apply { cancelAccepted = false }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("运行中", 3)
        controller.send()
        awaitState(controller) { it.notice == "已发送" }

        controller.requestStop()
        val failed = awaitState(controller) { it.stopOutcome == DshStopOutcome.FAILED }
        assertTrue(failed.error.orEmpty().contains("停止失败"))
        assertTrue(failed.generationRunning)
    }

    @Test fun unboundControllerKeepsSendPathAfterPromptAccepted() {
        val remote = FakeRemote()
        val controller = controller(remote)
        controller.setSession("s1")
        controller.updateText("A", 1)
        controller.send()
        awaitState(controller) { it.notice == "已发送" }
        // 未接入官方 running 时不能把唯一发送键永久换成停止键。
        assertFalse(controller.state.value.generationRunning)

        controller.clearNotice()
        controller.updateText("B", 1)
        controller.send()
        awaitState(controller) { it.notice == "已发送" && it.text.isEmpty() }
        assertEquals(2, remote.calls.count { it.method == "session/prompt" })
        assertFalse(controller.state.value.generationRunning)
    }

    @Test fun freshEventsAndIdleRetireOnlyTheWatchdogNotice() {
        val controller = controller(FakeRemote(), runningStaleTimeoutMillis = 80)
        controller.setSession("s1")
        controller.setGenerationRunning(true)
        awaitState(controller) { it.runStateStale }
        controller.setGenerationRunning(true)
        assertFalse(controller.state.value.runStateStale)
        assertNull(controller.state.value.notice)
        awaitState(controller) { it.runStateStale }
        controller.setGenerationRunning(false)
        assertFalse(controller.state.value.generationRunning)
        assertFalse(controller.state.value.runStateStale)
        assertNull(controller.state.value.notice)

        controller.setGenerationRunning(true)
        awaitState(controller) { it.runStateStale }
        controller.showNotice("提问已放回草稿")
        controller.setGenerationRunning(false)
        assertEquals("提问已放回草稿", controller.state.value.notice)
    }

    @Test fun approvalPausesStaleTimerWithoutInferringAnIdleTurn() {
        val controller = controller(FakeRemote(), runningStaleTimeoutMillis = 60)
        controller.setSession("s1")
        controller.setGenerationRunning(true)
        awaitState(controller) { it.runStateStale }
        controller.setAwaitingApproval("other", true)
        assertTrue(controller.state.value.runStateStale)
        controller.setAwaitingApproval("s1", true)
        assertNull(controller.state.value.notice)
        controller.setGenerationRunning(true)
        Thread.sleep(180)
        assertFalse(controller.state.value.runStateStale)
        assertTrue(controller.state.value.generationRunning)
        controller.setAwaitingApproval("s1", false)
        awaitState(controller) { it.runStateStale }
        controller.setAwaitingApproval("s1", true)
        controller.setSession("s2")
        controller.setGenerationRunning(true)
        awaitState(controller) { it.runStateStale }
        controller.setGenerationRunning(false)
    }

    @Test fun runningWatchdogRestoresSendAfterNoEvents() {
        val remote = FakeRemote()
        val controller = controller(remote, runningStaleTimeoutMillis = 40)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("A", 1)
        controller.send()
        awaitState(controller) { it.generationRunning }

        // 接入了 running 但长时间没有新事件：只进入 UI 降级，不推测回合结束。
        val stale = awaitState(controller) { it.runStateStale && it.generationRunning }
        assertTrue(stale.generationRunning)
        assertTrue(stale.notice.orEmpty().contains("继续发送"))

        controller.clearNotice()
        controller.updateText("B", 1)
        controller.send()
        val queued = awaitState(controller) { !it.sending && it.text.isEmpty() }
        assertEquals("已提交到队列，等待助手处理", queued.notice)
        assertEquals(2, remote.calls.count { it.method == "session/prompt" })
        assertFalse(queued.runStateStale)
    }

    @Test fun silentTimeoutKeepsStopAvailable() {
        val remote = FakeRemote()
        val controller = controller(remote, runningStaleTimeoutMillis = 40)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("A", 1)
        controller.send()
        awaitState(controller) { it.generationRunning && it.runStateStale }

        controller.requestStop()
        val requested = awaitState(controller) { it.stopOutcome == DshStopOutcome.REQUESTED }
        // 静默超时不能被当成已停止：官方运行态和停止能力都要保留。
        assertTrue(requested.generationRunning)
        assertFalse(requested.stopOutcome == DshStopOutcome.STOPPED)
    }

    @Test fun watchdogBeforeCancelAcceptedDoesNotMarkStopped() {
        val remote = FakeRemote().apply { cancelDelayMillis = 120 }
        val controller = controller(remote, runningStaleTimeoutMillis = 40)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("A", 1)
        controller.send()
        awaitState(controller) { it.generationRunning }
        controller.requestStop()

        // watchdog 先于 cancel accepted 触发：仍应保留运行态与 stopping。
        val stale = awaitState(controller) { it.runStateStale && it.stopping }
        assertTrue(stale.generationRunning)
        val accepted = awaitState(controller) { it.stopOutcome == DshStopOutcome.REQUESTED }
        assertTrue(accepted.generationRunning)
        assertFalse(accepted.stopOutcome == DshStopOutcome.STOPPED)
    }

    @Test fun runningStateTogglesWithOfficialEvents() {
        val controller = controller(FakeRemote())
        controller.setSession("s1")
        controller.setGenerationRunning(true)
        assertTrue(controller.state.value.generationRunning)
        controller.setGenerationRunning(false)
        assertFalse(controller.state.value.generationRunning)
    }

    @Test fun latePromptReceiptDoesNotReopenConfirmedStop() {
        val remote = FakeRemote().apply { promptDelayMillis = 120 }
        val controller = controller(remote)
        controller.setSession("s1")
        controller.setGenerationRunning(false)
        controller.updateText("B", 1)
        controller.send()
        controller.requestStop()
        val requested = awaitState(controller) {
            it.stopOutcome == DshStopOutcome.REQUESTED && it.stopping
        }
        assertTrue(requested.sending)

        // cancel accepted 后先确认 idle，再让延迟的 prompt accepted 到达。
        controller.setGenerationRunning(false)
        val stopped = awaitState(controller) {
            it.stopOutcome == DshStopOutcome.STOPPED && !it.generationRunning
        }
        assertTrue(stopped.sending)
        val sent = awaitState(controller) {
            it.notice == "已发送" && !it.sending && !it.generationRunning
        }
        assertEquals(DshStopOutcome.STOPPED, sent.stopOutcome)
        assertEquals(1, remote.calls.count { it.method == "session/prompt" })
    }

    @Test fun commandCandidatesSearchNameAndDescription() {
        val remote = FakeRemote().apply {
            commands = JSONArray()
                .put(JSONObject().put("name", "compact").put("description", "压缩上下文"))
                .put(JSONObject().put("name", "goal").put("description", "查看长期目标"))
        }
        val controller = controller(remote)
        controller.setSession("s1")
        awaitState(controller) { it.commands.size == 2 }

        controller.updateText("/目", 2)
        assertEquals(listOf("goal"), controller.state.value.commandCandidates.map { it.name })
        controller.updateText("/comp", 5)
        assertEquals(listOf("compact"), controller.state.value.commandCandidates.map { it.name })
    }

    private fun awaitState(
        controller: DshComposerController,
        predicate: (DshComposerState) -> Boolean
    ): DshComposerState = runBlocking {
        withTimeout(3_000) { controller.state.first(predicate) }
    }

    private fun image(bytes: ByteArray, name: String) = DshPickedAttachment(
        name = name,
        mediaType = "image/png",
        bytes = bytes,
        kind = DshAttachmentKind.IMAGE,
        width = 100,
        height = 100
    )

    private fun png(width: Int, height: Int): ByteArray {
        val header = byteArrayOf(
            0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
            0, 0, 0, 13, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte()
        )
        return header + be32(width) + be32(height)
    }

    private fun be32(value: Int) = byteArrayOf(
        (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte()
    )
}
