package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import io.flutter.plugin.common.MethodCall
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccountRoutingTest {
    private val vault = object : SecretVault {
        val entries = mutableMapOf<String, String>()
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }
    private val store = AccountProfiles(vault)
    private val codex = AgentProgram.CODEX
    private val id = "deepseek-" + "d".repeat(32)
    private val second = "deepseek-" + "e".repeat(32)
    private val models = mapOf("flash" to "F", "pro" to "P")

    private fun allowCodex(key: String) {
        store.deepSeek(key, models)
        store.changeAccess(key, mapOf("visible" to listOf("CODEX")))
    }

    @Test fun sshKeyOnlyRoutesNeverReceivePhoneKeyOrCrossHostApproval() {
        for (action in listOf("agent", "parallelAdd")) {
            val args = mapOf("program" to "CLAUDE", "sshScope" to "host-A", "sshRevision" to "A1".repeat(16))
            val call = MethodCall(action, args)
            assertNull(requestedCliLaunch(call, true, "host-A"))
            assertThrows(CliSelectionChanged::class.java) { requestedCliLaunch(call, true, "host-B") }
            assertThrows(CliSelectionChanged::class.java) { requestedCliLaunch(call, false, "host-A") }
            for (bad in listOf(args - "sshScope", args - "sshRevision", args + ("program" to "CODEX"),
                    args + ("sshRevision" to "ABC"), args + ("apiKey" to "synthetic"), args + ("model" to "fake"),
                    args + ("useDefault" to true), args + ("sessionId" to "personal"))) {
                assertThrows(CliSelectionChanged::class.java) {
                    requestedCliLaunch(MethodCall(action, bad), true, "host-A")
                }
            }
        }
    }

    @Test fun apiOnlyProgramsRejectPersonalLoginWithoutDroppingAnApprovedSelection() {
        store.deepSeek(id, models)
        store.changeAccess(id, mapOf("visible" to listOf("CLAUDE", "GEMINI")))
        for (program in listOf(AgentProgram.CLAUDE, AgentProgram.GEMINI)) {
            assertTrue(program.requiresModelChannel)
            assertFalse(program.allowsLoginTerminal)
            assertThrows(IllegalStateException::class.java) { store.conversationRoute(program, official()) }
            assertThrows(IllegalStateException::class.java) { store.directConnection(program, null) }
            assertThrows(IllegalStateException::class.java) { store.freshSelection(program) }
            val selected = select()
            val route = requireNotNull(store.conversationRoute(program, selected).binding)
            assertEquals("flash", route.model)
            assertEquals(id, route.id)
            store.applySelection(program, selected)
            assertEquals(selected.pick, store.freshSelection(program).pick)
            // 可以取消默认分配，不能据此使用个人订阅。仍明确授权的原对话可继续使用原选择。
            store.applySelection(program, official())
            assertNull(store.binding(program))
            assertEquals(selected.pick, store.independentSelection(program, selected, "managed|old|flash").pick)
        }
        assertTrue(AgentProgram.QWEN.allowsLoginTerminal)
        assertFalse(AgentProgram.CODEX.requiresModelChannel)
        assertNull(store.conversationRoute(codex, official()).binding)
    }

    @Test fun duplicateAssignmentsNeverFallBackToVendorLogin() {
        allowCodex(id)
        allowCodex(second)
        val rows = JSONArray(vault.get("profiles"))
        rows.objects().forEach { it.put("agents", JSONArray(listOf("CODEX"))) }
        vault.put("profiles", rows.toString())
        assertThrows(IllegalStateException::class.java) { store.binding(codex) }
        assertThrows(IllegalStateException::class.java) { store.connection(codex) }
    }

    @Test fun staleAvailabilityCannotReenableSignedOutAccountOrAnotherIdentity() {
        allowCodex(id)
        store.assign(codex, id, "flash")
        val bound = requireNotNull(store.binding(codex))
        val row = store.get(id).put("signedIn", false)
        assertFalse(ChannelAccess.allowed(row, "CODEX", "flash"))
        assertTrue(bound.issue(row).isNotEmpty())
        row.put("signedIn", true).put("id", second)
        assertTrue(bound.issue(row).isNotEmpty())
    }

    @Test fun aBadCatalogEntryCannotHideOtherGrantedDeepSeekModels() {
        val response = JSONObject("""{"data":[{"id":"flash"},{"id":"bad","input_modalities":[8]},
            {"id":"pro","output_modalities":["text"]},{"id":12345},{"id":null},{"id":"pic","output_modalities":["image"]}]}""")
        assertEquals(listOf("flash","pro"), deepSeekModels(response).keys.toList())
    }

    private fun select(view: String = id, model: String = "flash") =
        CliSelection.checked("phone", "phone", view, store.get(view).getString("revision"), model, false)

    private fun official() = CliSelection.checked("phone", "phone", "", null, null, true)

    @Test fun zeroOrPartialPayloadCannotResetTheSelectedChannel() {
        allowCodex(id)
        val selected = select()
        store.applySelection(codex, selected)
        fun attempt(scope: String? = "phone", profile: String = id, version: String? = "v", model: String? = "flash", reset: Boolean = false) {
            assertThrows(IllegalArgumentException::class.java) {
                CliSelection.checked(scope, "phone", profile, version, model, reset)
            }
        }
        attempt(scope = "previous")
        attempt(scope = null)
        attempt(version = "")
        attempt(model = null)
        attempt(profile = "", version = null, model = null)
        attempt(reset = true)
        attempt(profile = "", reset = true)
        assertEquals(id, store.binding(codex, selected)?.id)
    }

    @Test fun delayedConnectCannotChargeAnotherKeyOrUseVendorLogin() {
        allowCodex(id)
        allowCodex(second)
        val chosen = select()
        store.applySelection(codex, chosen)
        val first = requireNotNull(store.binding(codex, chosen))
        assertTrue(first.hosted)
        assertEquals("flash", first.model)
        store.applySelection(codex, select(second))
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        assertEquals(second, store.binding(codex)?.id)
        store.applySelection(codex, official())
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        assertNull(store.binding(codex, official()))
        store.applySelection(codex, chosen)
        assertThrows(IllegalStateException::class.java) { store.binding(codex, official()) }
    }

    @Test fun failedFirstConnectRetainsSelectionUntilSuccessfulRetry() {
        allowCodex(id)
        allowCodex(second)
        val chosen = select()
        store.applySelection(codex, chosen)
        val thread = AgentThread(codex).apply { pinSelection(chosen) }
        assertEquals("pending", thread.route)
        store.applySelection(codex, select(second))
        repeat(2) {
            assertThrows(IllegalStateException::class.java) { store.binding(codex, thread.pendingSelection) }
        }
        store.applySelection(codex, chosen)
        val first = requireNotNull(store.binding(codex, thread.pendingSelection))
        thread.route = "managed|${first.revision}|${first.model}"
        assertNull(thread.pendingSelection)
        assertThrows(IllegalStateException::class.java) { thread.pinSelection(select(second)) }
    }

    @Test fun explicitVendorSettingsNeverChargeNewOrLegacyAssignments() {
        for (action in listOf("agent", "parallelAdd")) {
            val args = mapOf("program" to "CODEX", "useDefault" to true, "scope" to "phone")
            val call = MethodCall(action, args)
            val pinned = requireNotNull(requestedCliLaunch(call, false, "phone"))
            store.applySelection(codex, official())
            assertNull(store.binding(codex, pinned))
            allowCodex(id)
            store.assign(codex, id, "pro")
            assertThrows(IllegalStateException::class.java) { store.binding(codex, pinned) }
            assertEquals(id, store.binding(codex)?.id)
            val legacy = store.account("deepseek-account", "旧登录", listOf("flash"))
            store.assign(codex, legacy, "flash")
            assertThrows(IllegalStateException::class.java) { store.binding(codex, pinned) }
            assertEquals(legacy, store.binding(codex)?.id)
            assertThrows(IllegalArgumentException::class.java) { requestedCliLaunch(call, true, "phone") }
            assertThrows(IllegalArgumentException::class.java) { requestedCliLaunch(call, false, "other") }
            for (key in listOf("profileId", "revision", "model")) {
                assertThrows(IllegalArgumentException::class.java) {
                    requestedCliLaunch(MethodCall(action, args + (key to "unexpected")), false, "phone")
                }
            }
            assertNull(requestedCliLaunch(MethodCall(action, mapOf("program" to "CODEX")), true, "phone"))
        }
    }

    @Test fun incompleteLocalLaunchCannotConsumeAChannelAssignedByAnotherWindow() {
        allowCodex(id)
        store.assign(codex, id, "flash")
        for (action in listOf("agent", "parallelAdd")) {
            val args = mapOf("program" to "CODEX", "scope" to "phone")
            val full = args + mapOf("profileId" to id, "revision" to store.get(id).getString("revision"), "model" to "pro")
            for (partial in listOf(args - "scope", args, args + ("useDefault" to false), full - "revision",
                    full - "model", full - "scope", full - "profileId", full + ("model" to "bad value"),
                    full + ("scope" to "previous"))) {
                assertThrows(IllegalArgumentException::class.java) {
                    requestedCliLaunch(MethodCall(action, partial), false, "phone")
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                requestedCliLaunch(MethodCall(action, full), true, "phone")
            }
            assertEquals("flash", store.binding(codex)?.model)
        }
    }

    @Test fun customProgramWithoutManagedKeyKeepsItsOwnExplicitConfigurationForANewThread() {
        val program = AgentProgram.CUSTOM
        val key = store.save(mapOf("provider" to "openai", "name" to "测试 CLI", "agents" to listOf("CUSTOM"),
            "model" to "local-model", "baseUrl" to "https://example.org/v1"))
        val selection = store.freshSelection(program)
        assertEquals(key, selection.pick?.id)
        assertNull(store.binding(program, selection))
        assertEquals("local-model", store.conversationCli(program, selection).second.getString("model"))
        store.remove(key)
        assertThrows(IllegalStateException::class.java) { store.binding(program, selection) }
    }

    @Test fun privateEndpointTurnsRequireTheOriginalGrantAndNeverReceiveAGatewayTicket(): Unit = kotlinx.coroutines.runBlocking {
        val program = AgentProgram.CUSTOM
        val row = mapOf("provider" to "openai", "name" to "脚本 A", "agents" to listOf("CUSTOM"),
            "model" to "local-only", "baseUrl" to "https://example.org/v1")
        val key = store.save(row)
        val selection = store.freshSelection(program)
        val (route,config,scope) = store.directConnection(program,selection)
        val guard = checkNotNull(scope)
        assertTrue(guard.direct)
        assertTrue(!config.has("managed") && !config.has("apiKey"))
        assertEquals("https://example.org/v1",config.getString("baseUrl"))
        assertEquals(guard.revision,route)
        assertEquals(guard,store.directConnection(program,null).third)
        assertTrue(runCatching { guard.authorize(store) }.isFailure)
        assertTrue(runCatching { guard.config() }.isFailure)
        assertNull(store.directConnection(program,CliSelection.personal()).third)
        assertEquals("",guard.issue(store))
        val old = ChannelAccess.editRevision(store.get(key))
        store.changeAccess(key,mapOf("enabled" to false),old)
        assertEquals("渠道已暂停",guard.issue(store))
        assertThrows(IllegalStateException::class.java) { store.changeAccess(key,mapOf("enabled" to true),old) }
        store.changeAccess(key,mapOf("enabled" to true,"visible" to emptyList<String>()))
        assertEquals("渠道未开放",guard.issue(store))
        store.changeAccess(key,mapOf("visible" to listOf("CUSTOM")))
        assertEquals("",guard.issue(store))
        store.save(row + mapOf("name" to "脚本 B", "baseUrl" to "https://other.example.org/v1"))
        assertEquals("渠道已变更",guard.issue(store))
        assertTrue(runCatching { store.directConnection(program,selection) }.isFailure)
        store.remove(key)
        assertEquals("渠道不可用",guard.issue(store))
    }

    @Test fun onlyTheAssignedCredentialFreeCustomProfileIsOfferedAndNoEndpointLeaks() {
        val custom = AgentProgram.CUSTOM
        val row = mapOf("provider" to "openai", "name" to "本机脚本", "agents" to listOf("CUSTOM"),
            "model" to "local-only", "baseUrl" to "https://example.org/v1")
        val key = store.save(row)
        val unrelated = store.save(row + mapOf("agents" to emptyList<String>(), "name" to "无关地址"))
        val legacy = store.account("deepseek-account","单独管理", listOf("flash"))
        val option = store.launchOptions().single()
        assertEquals(key, option["id"])
        assertEquals(listOf("CUSTOM"), option["visible"])
        assertEquals(listOf("CUSTOM"), option["agents"])
        assertEquals("local-only", option["model"])
        for (hidden in listOf("apiKey", "baseUrl", "example.org", legacy, unrelated, "无关地址", "单独管理"))
            assertFalse(option.toString().contains(hidden))
        val choice = select(key, "local-only").pick!!
        assertNull(store.launchBinding(custom, choice))
        assertThrows(IllegalStateException::class.java) { store.bindChoice(custom, choice) }
        assertTrue(runCatching { store.launchBinding(custom, choice.copy(model = "other")) }.isFailure)
        assertTrue(runCatching { store.launchBinding(custom, choice.copy(revision = "older")) }.isFailure)
        assertTrue(runCatching { store.launchBinding(codex, choice) }.isFailure)
        assertTrue(runCatching { store.launchBinding(custom, select(unrelated, "local-only").pick!!) }.isFailure)
        store.changeAccess(key, mapOf("visible" to emptyList<String>()))
        assertTrue(runCatching { store.launchBinding(custom, choice) }.isFailure)
        assertFalse(store.launchOptions().toString().contains("本机脚本"))
        store.changeAccess(key, mapOf("visible" to listOf("CUSTOM")))
        store.assign(custom, "")
        assertTrue(store.launchOptions().isEmpty())
        assertTrue(runCatching { store.launchBinding(custom, choice) }.isFailure)
        for (extra in listOf(mapOf("apiKey" to "test-key-only"), mapOf("noAuth" to true))) {
            val secretId = store.save(row + extra)
            val privateChoice = select(secretId, "local-only").pick!!
            assertTrue(store.launchOptions().isEmpty())
            assertTrue(runCatching { store.launchBinding(custom, privateChoice) }.isFailure)
        }
    }

    @Test fun explicitLaunchAndRetryNeverRewriteANewerDefaultOrChargeIt() {
        allowCodex(id)
        allowCodex(second)
        val initial = select(model = "pro")
        store.applySelection(codex, initial)
        val args = mapOf("program" to "CODEX", "scope" to "phone", "profileId" to id,
            "model" to "pro", "revision" to store.get(id).getString("revision"))
        for (action in listOf("agent", "parallelAdd")) {
            val explicit = requireNotNull(requestedCliLaunch(MethodCall(action, args), false, "phone"))
            assertEquals(initial.pick, explicit.pick)
            val thread = AgentThread(codex).apply { pinSelection(explicit, fromPicker = true) }
            store.assign(codex, second, "flash")
            val newer = vault.get("profiles")
            repeat(2) {
                val launch = checkNotNull(store.launchBinding(codex, checkNotNull(thread.pendingLaunch)))
                assertEquals(id, launch.id)
                assertEquals("pro", launch.model)
                assertEquals(newer, vault.get("profiles"))
            }
            thread.route = "managed|${explicit.pick!!.revision}|pro"
            assertNull(thread.pendingLaunch)
            assertNull(thread.pendingSelection)
        }
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("flash"))))
        assertTrue(runCatching { store.launchBinding(codex, initial.pick!!) }.isFailure)
        assertEquals(second, store.binding(codex)?.id)
    }

    @Test fun independentChatPinsTheExactNewDefaultOrReusesTheVerifiedOriginalIfUnset() {
        allowCodex(id)
        allowCodex(second)
        val old = select(model = "pro")
        val route = "managed|${old.pick!!.revision}|pro"
        val saved = vault.get("profiles")
        val launch = store.launchBinding(codex, old.pick)
        assertEquals(saved, vault.get("profiles"))
        assertNull(store.binding(codex))
        assertEquals(old.pick, store.independentSelection(codex, old, route).pick)
        assertNull(store.independentSelection(codex, official(), "default|login").pick)
        store.assign(codex, second, "flash")
        val selected = store.independentSelection(codex, old, route)
        assertEquals(select(second).pick, selected.pick)
        assertEquals(launch, store.conversationRoute(codex, old).binding)
        store.assign(codex, id, "flash")
        val opened = store.conversationRoute(codex, selected).binding
        assertEquals(second, opened?.id)
        assertEquals("flash", opened?.model)
        assertEquals(id, store.binding(codex)?.id)
        store.changeAccess(second, mapOf("enabled" to false))
        assertTrue(runCatching { store.conversationRoute(codex, selected) }.isFailure)
        assertTrue(runCatching { store.independentSelection(codex, selected, "managed|${selected.pick!!.revision}|flash") }.isFailure)
    }

    @Test fun lostDisabledOrRevokedIdentityNeverUsesVendorOrAnotherAssignedAccount() {
        val seed = mapOf("provider" to "openai", "name" to "临时渠道", "agents" to emptyList<String>(),
            "model" to "flash", "models" to listOf("flash","pro"), "apiKey" to "synthetic-only")
        val key = store.save(seed)
        val old = select(key, "pro")
        val route = "managed|${old.pick!!.revision}|pro"
        fun refused() {
            assertTrue(runCatching { store.launchBinding(codex, old.pick) }.isFailure)
            assertTrue(runCatching { store.independentSelection(codex, old, route) }.isFailure)
        }
        store.changeAccess(key, mapOf("enabled" to false))
        refused()
        store.changeAccess(key, mapOf("enabled" to true, "visible" to emptyList<String>()))
        refused()
        store.changeAccess(key, mapOf("visible" to listOf("CODEX")))
        assertEquals(old.pick, store.independentSelection(codex, old, route).pick)
        store.save(seed + mapOf("id" to key, "apiKey" to "synthetic-new"))
        refused()
        store.remove(key)
        refused()
        allowCodex(second)
        store.assign(codex, second, "pro")
        refused()
        assertEquals(second, store.binding(codex)?.id)
    }

    @Test fun interruptedUnconfirmedArchiveKeepsItsDraftWithoutBorrowingAReplacementAccount() {
        allowCodex(id)
        store.assign(codex, id, "flash")
        for (route in listOf("", "pending", "invalid")) {
            val thread = AgentThread(codex)
            AgentArchive.restoreHistory(thread, JSONObject().put("title", "本地历史").put("history", JSONArray())
                .put("route", route).put("draft", "待核对"))
            assertThrows(CliSelectionChanged::class.java) { thread.requireLocalSelection() }
            assertEquals("待核对", thread.draft)
        }
        val pending = AgentThread(codex).apply { pinSelection(official()) }
        pending.requireLocalSelection()
        assertThrows(IllegalStateException::class.java) { store.binding(codex, pending.pendingSelection) }
        val archived = AgentThread(codex)
        val choice = select()
        AgentArchive.restoreHistory(archived, JSONObject().put("title", "已确认对话").put("history", JSONArray())
            .put("route", "pending").put("modelPin", CliModelSwitch.encode(choice)))
        archived.requireLocalSelection()
        assertEquals(choice.pick, archived.models.pinned?.pick)
        AgentThread(codex).apply { route = "default|previous" }.requireLocalSelection()
    }

    @Test fun newChatFromHistoryNeedsEvidenceAndKeepsThePersonalRouteIndependent() {
        allowCodex(id)
        val personal = store.independentSelection(codex, null, "default|login")
        assertNull(personal.pick)
        store.assign(codex, id, "flash")
        assertThrows(IllegalStateException::class.java) { store.binding(codex, personal) }
        assertEquals("default", store.conversationCli(codex, personal).first)
        for (legacy in listOf("pending", "invalid", "", "managed|someone-else|flash", "managed|${select().pick!!.revision}|pro")) {
            assertTrue(runCatching { store.independentSelection(codex, null, legacy) }.isFailure)
        }
        val saved = "managed|${select().pick!!.revision}|flash"
        assertEquals(select().pick, store.independentSelection(codex, null, saved).pick)
        store.applySelection(codex, personal)
        assertTrue(runCatching { store.independentSelection(codex, null, saved) }.isFailure)
    }

    @Test fun switchingModelsOrNarrowingAccessDuringLaunchIsNotImplicitConsent() {
        allowCodex(id)
        val chosen = select(model = "pro")
        store.applySelection(codex, chosen)
        store.applySelection(codex, select())
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        store.applySelection(codex, chosen)
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("flash"))))
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        assertThrows(IllegalArgumentException::class.java) { store.applySelection(codex, chosen) }
    }

    @Test fun stalePickerCannotSelectAReplacedApiKey() {
        val seed = mapOf("provider" to "openai", "name" to "测试", "agents" to emptyList<String>(),
            "model" to "flash", "models" to listOf("flash","pro"), "apiKey" to "fixture-original")
        val channel = store.save(seed)
        val chosen = select(channel)
        allowCodex(id)
        store.applySelection(codex, select())
        store.save(seed + mapOf("id" to channel, "apiKey" to "fixture-rotated"))
        assertThrows(IllegalStateException::class.java) { store.applySelection(codex, chosen) }
        assertEquals(id, store.binding(codex)?.id)
        val current = select(channel)
        store.applySelection(codex, current)
        assertEquals(channel, store.binding(codex, current)?.id)
        store.save(seed + mapOf("id" to channel, "agents" to listOf("CODEX"), "apiKey" to "fixture-third"))
        assertThrows(IllegalStateException::class.java) { store.binding(codex, current) }
    }

    @Test fun explicitLegacyDshAccountsRemainSelectableOutsideSetup() {
        val legacy = store.account("deepseek-account","本机旧登录", listOf("flash","pro"))
        assertTrue(store.launchOptions().isEmpty())
        val chosen = select(legacy)
        store.applySelection(codex, chosen)
        val binding = requireNotNull(store.binding(codex, chosen))
        assertTrue(binding.account)
        assertFalse(binding.hosted)
        assertThrows(IllegalStateException::class.java) { store.bindChoice(codex, chosen.pick!!) }
        assertEquals(binding, store.launchBinding(codex, chosen.pick!!))
    }

    @Test fun boundDshLaunchIsLimitedToEachExplicitClientAndExactModel() {
        val key = store.account(ChannelAccess.DEEPSEEK,"本机旧登录", listOf("flash","pro","other"))
        val flash = select(key).pick!!
        val pro = flash.copy(model = "pro")
        val claude = AgentProgram.CLAUDE
        assertTrue(store.launchOptions().isEmpty())
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, flash) }
        store.applySelection(codex, CliSelection.launched(pro))
        store.applySelection(claude, CliSelection.launched(flash))
        val options = store.launchOptions().single()
        assertEquals(key, options["id"])
        assertEquals(pro.revision, options["revision"])
        assertEquals(ChannelAccess.DEEPSEEK, options["provider"])
        assertEquals(listOf("CODEX", "CLAUDE"), options["visible"])
        assertEquals(mapOf("CLAUDE" to listOf("flash"), "CODEX" to listOf("pro")), options["modelAccess"])
        assertFalse(options.toString().contains("other"))
        for ((client, choice) in listOf(codex to pro, claude to flash)) {
            for (method in listOf("agent","parallelAdd")) {
                val args = mapOf("program" to client.name, "scope" to "phone", "profileId" to key,
                    "revision" to choice.revision, "model" to choice.model)
                val request = checkNotNull(requestedCliLaunch(MethodCall(method,args),false,"phone"))
                val bound = requireNotNull(store.launchBinding(client, request.pick!!))
                assertEquals(choice.model, bound.model)
                assertEquals(client, bound.agent)
                assertTrue(bound.account)
                assertFalse(bound.hosted)
            }
        }
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, flash) }
        assertThrows(IllegalStateException::class.java) { store.launchBinding(claude, pro) }
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, pro.copy(revision = "stale")) }
        store.assign(codex, key, "flash")
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, pro) }
        store.assign(codex, "")
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, flash) }
        assertEquals(listOf("CLAUDE"), store.launchOptions().single()["visible"])
    }

    @Test fun staleDshBindingCannotFallBackToOtherModelsOrVendorCredentials() {
        val key = store.account(ChannelAccess.DEEPSEEK,"本机旧登录", listOf("flash","pro"))
        val choice = select(key).pick!!
        store.assign(codex, key, "flash")
        fun blocked() {
            val option = store.launchOptions().single()
            assertEquals(listOf("CODEX"), option["agents"])
            assertEquals(false, option["available"])
            for (model in listOf("flash", "pro"))
                assertTrue(runCatching { store.launchBinding(codex, choice.copy(model = model)) }.isFailure)
            assertTrue(runCatching { store.binding(codex, official()) }.isFailure)
            assertTrue(runCatching { store.freshSelection(codex) }.isFailure)
        }
        store.changeAccess(key, mapOf("enabled" to false))
        blocked()
        store.changeAccess(key, mapOf("enabled" to true, "visible" to listOf("CLAUDE")))
        blocked()
        store.changeAccess(key, mapOf("visible" to listOf("CODEX"), "modelAccess" to mapOf("CODEX" to listOf("pro"))))
        blocked()
        store.changeAccess(key, mapOf("modelAccess" to emptyMap<String, List<String>>()))
        assertEquals("flash", store.launchBinding(codex, choice)?.model)
        store.account(ChannelAccess.DEEPSEEK,"本机旧登录", listOf("pro"))
        blocked()
        store.account(ChannelAccess.DEEPSEEK,"本机旧登录", listOf("pro","flash"))
        assertEquals("flash", store.launchBinding(codex, choice)?.model)
        store.account(ChannelAccess.DEEPSEEK,"本机旧登录", emptyList(),"需要登录")
        blocked()
        store.account(ChannelAccess.DEEPSEEK,"本机旧登录", listOf("flash","pro"))
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, choice) }
        allowCodex(id)
        val independent = select().pick!!
        store.applySelection(codex, CliSelection.launched(independent))
        assertEquals(id, store.launchOptions().single()["id"])
        assertTrue(store.launchBinding(codex, independent)?.hosted == true)
        assertThrows(IllegalStateException::class.java) { store.launchBinding(codex, select(key).pick!!) }
    }
}
