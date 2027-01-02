package com.mozhi.reader.feature.acp

import androidx.compose.ui.test.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.mozhi.reader.ui.theme.ThemeMode
import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.ai.acp.protocol.AcpConfigOptionChoice
import com.mozhi.reader.ai.acp.AcpConnectionTestResult
import com.mozhi.reader.ai.acp.protocol.AcpAgentCapabilities
import com.mozhi.reader.ai.acp.protocol.AcpInitializeResult
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOption
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOutcome
import com.mozhi.reader.ai.acp.protocol.AcpPermissionRequest
import com.mozhi.reader.ai.acp.protocol.AcpSessionInfo
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import androidx.compose.ui.test.junit4.createComposeRule
import com.mozhi.reader.ai.acp.*
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.ui.theme.MoReadTheme
import com.mozhi.reader.ui.theme.AppearanceSettings
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import android.app.Application
import android.content.res.Configuration
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpToolCallState
import com.mozhi.reader.ai.acp.protocol.AcpToolCallStatus
import com.mozhi.reader.feature.reader.AgentStepState
import com.mozhi.reader.feature.reader.CompanionBookEngineSelector
import com.mozhi.reader.feature.reader.ReaderCompanionViewModel
import com.mozhi.reader.feature.reader.companionChatPalette
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AcpLocalizationAndStateTest {
    @get:Rule val compose = createComposeRule()
    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun streamingDoesNotPullTheReaderBackAfterAnUpwardRead() {
        val profile = AcpAgentProfile("p", "c", "Fixture", "fixture")
        val vm = mockk<AcpChatViewModel>(relaxed = true)
        val messages = (1..34).map { AcpMessageItem(role = "user", text = "Line $it") }
        val session = MutableStateFlow(AcpSessionUiState(activeProfileId = "p", sessionId = "s", connectionStatus = AcpConnectionStatus.CONNECTED, messages = messages))
        every { vm.saved } returns MutableStateFlow(AcpPersistedState(profiles = listOf(profile)))
        every { vm.session } returns session
        every { vm.failed } returns MutableStateFlow(false); every { vm.authenticationRequired } returns MutableStateFlow(false)
        compose.setContent { MoReadTheme(AppearanceSettings()) { AcpChatScreen("p", {}, {}, vm) } }
        compose.waitForIdle()
        compose.onNodeWithText("Line 34").assertIsDisplayed()
        compose.onNodeWithTag("acp-transcript").performTouchInput { swipeDown() }
        compose.waitForIdle()
        compose.runOnIdle { session.value = session.value.copy(messages = messages + AcpMessageItem(role = "user", text = "New tail")) }
        compose.waitForIdle()
        compose.onNodeWithText("New tail").assertIsNotDisplayed()
    }
    private fun label(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun narrowDarkChatWaitsForSessionThenAcceptsInputSendAndStop() {
        val profile = AcpAgentProfile("p", "c", "Synthetic conversation", "fixture")
        val vm = mockk<AcpChatViewModel>(relaxed = true)
        val session = MutableStateFlow(AcpSessionUiState(activeProfileId = "p", connectionStatus = AcpConnectionStatus.CONNECTING, isChangingSession = true))
        val draft = mutableStateOf("")
        every { vm.saved } returns MutableStateFlow(AcpPersistedState(profiles = listOf(profile)))
        every { vm.session } returns session
        every { vm.failed } returns MutableStateFlow(false)
        every { vm.authenticationRequired } returns MutableStateFlow(false)
        every { vm.draft(any(), any()) } answers { draft.value }
        every { vm.setDraft(any(), any(), any()) } answers { draft.value = thirdArg() }
        every { vm.send(any(), any(), any()) } answers { draft.value = ""; true }
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                MoReadTheme(AppearanceSettings(themeMode = ThemeMode.DARK)) { AcpChatScreen("p", {}, {}, vm) }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and isEnabled()).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.acp_more_actions)).assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.acp_new_session)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.acp_manage)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.acp_manage)).performClick()
        compose.runOnIdle {
            session.value = session.value.copy(draftScope = "p:0:0", sessionId = "s",
                connectionStatus = AcpConnectionStatus.CONNECTED, isChangingSession = false)
        }
        compose.onNode(hasSetTextAction() and isEnabled()).performTextInput("Synthetic prompt")
        verify { vm.setDraft("p:0:0", "s", "Synthetic prompt") }
        compose.onNodeWithContentDescription("发送").assertIsDisplayed().assertIsEnabled().performClick()
        verify(exactly = 1) { vm.send("p:0:0", "s", "Synthetic prompt") }
        compose.runOnIdle { session.value = session.value.copy(turnState = AcpTurnState.STREAMING) }
        compose.onNodeWithContentDescription("停止生成").assertIsDisplayed().performClick()
        verify(exactly = 1) { vm.stop() }
        compose.runOnIdle { session.value = session.value.copy(turnState = AcpTurnState.CANCELLING) }
        compose.onNodeWithText(label(R.string.acp_cancelling)).assertIsDisplayed()
        compose.runOnIdle { session.value = session.value.copy(turnState = AcpTurnState.IDLE) }
        compose.onNode(hasSetTextAction() and isEnabled()).assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun firstConnectionFormValidatesAndAddsAnAgentThroughRealControls() {
        val saved = MutableStateFlow(AcpPersistedState())
        val vm = mockk<AcpConnectionsViewModel>(relaxed = true)
        every { vm.state } returns saved
        every { vm.busy } returns MutableStateFlow(false)
        every { vm.failed } returns MutableStateFlow(false)
        every { vm.authenticationRequired } returns MutableStateFlow(false)
        every { vm.discovered } returns MutableStateFlow<DiscoveredAgents?>(null)
        every { vm.testResult } returns MutableStateFlow<AcpConnectionTestResult?>(null)
        every { vm.errorKind } returns MutableStateFlow<AcpErrorKind?>(null)
        every { vm.testedProfileName } returns MutableStateFlow("")
        every { vm.profileConfig } returns MutableStateFlow(null)
        every { vm.saveConnection(any(), any(), any(), any()) } answers {
            val connection = firstArg<AcpConnectionConfig>()
            assertEquals("", secondArg<String>())
            assertEquals(false, thirdArg<Boolean>())
            saved.value = saved.value.copy(connections = listOf(connection))
            arg<() -> Unit>(3).invoke()
            Job().apply { complete() }
        }
        every { vm.saveProfile(any(), any()) } answers {
            saved.value = saved.value.copy(profiles = listOf(firstArg<AcpAgentProfile>()))
            secondArg<() -> Unit>().invoke()
            Job().apply { complete() }
        }
        compose.setContent { MoReadTheme(AppearanceSettings()) { AcpConnectionsScreen({}, {}, vm) } }
        compose.onNodeWithText(label(R.string.acp_add_connection)).performClick()
        compose.onNodeWithText(label(R.string.acp_save)).performScrollTo().assertIsNotEnabled()
        compose.onAllNodes(hasSetTextAction())[0].performScrollTo().performTextInput("Fixture")
        compose.onAllNodes(hasSetTextAction())[1].performScrollTo().performTextInput("https://example.test")
        compose.onNodeWithText(label(R.string.acp_save)).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals("Fixture", saved.value.connections.single().name)
            assertEquals("https://example.test", saved.value.connections.single().endpointUrl)
        }
        compose.onNodeWithText(label(R.string.acp_add_agent)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.acp_save)).performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onAllNodes(hasSetTextAction())[0].performScrollTo().performTextInput("Synthetic friend")
        val agentIdField = compose.onAllNodes(hasSetTextAction())[1]
        agentIdField.performScrollTo().performTextInput("invalid/id")
        compose.onNodeWithText(label(R.string.acp_save)).performScrollTo().assertIsNotEnabled()
        agentIdField.performScrollTo().performTextReplacement("synthetic-agent")
        compose.onNodeWithText(label(R.string.acp_save)).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals("Synthetic friend", saved.value.profiles.single().name)
            assertEquals("synthetic-agent", saved.value.profiles.single().agentId)
            assertEquals(saved.value.connections.single().id, saved.value.profiles.single().connectionId)
        }
        verify(exactly = 1) { vm.saveConnection(any(), any(), any(), any()) }
        verify(exactly = 1) { vm.saveProfile(any(), any()) }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun bookEngineOffersReadbackOnlyAfterOptInAndDistinguishesConnectionSupport() {
        val profile = AcpAgentProfile("p", "c", "Synthetic reader", "fixture")
        val route = AcpBookLookupGrant("p", "c", 2, 3)
        val engine = mutableStateOf(ReaderCompanionViewModel.BookEngine(
            profiles = listOf(profile), ready = true, book = 42,
            apiModels = mapOf(21L to "Fixture API")
        ))
        val support = mutableStateOf<Boolean?>(null)
        val decisions = mutableListOf<Triple<Long?, AcpBookLookupGrant?, Boolean>>()
        val choices = mutableListOf<String?>()
        val apiChoices = mutableListOf<Long>()
        fun title(current: String) = RuntimeEnvironment.getApplication().getString(R.string.acp_book_engine_label, current)
        val standard = title(label(R.string.acp_book_standard))
        val agent = profile.name
        val selected = title(agent)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                MoReadTheme(AppearanceSettings(themeMode = ThemeMode.DARK)) {
                    CompanionBookEngineSelector(
                        engine = engine.value, spoilerProtection = true, enabled = true,
                        palette = companionChatPalette(),
                        onSelect = { id ->
                            choices.add(id)
                            engine.value = engine.value.copy(profileId = id, lookupRoute = route.takeIf { id == profile.id },
                                configRoute = AcpBookRouteKey(profile.id, profile.connectionId, 2, 3).takeIf { id == profile.id },
                                lookupAllowed = false, apiModelId = null)
                        },
                        onSelectApi = { id ->
                            apiChoices.add(id)
                            engine.value = engine.value.copy(apiModelId = id, profileId = null, lookupRoute = null,
                                configRoute = null, lookupAllowed = false, followsGlobal = false)
                        },
                        lookupSupported = support.value,
                        onLookup = { scope, allowed ->
                            decisions.add(Triple(scope.book, scope.lookupRoute, allowed))
                            engine.value = engine.value.copy(lookupAllowed = allowed)
                        }
                    )
                }
            }
        }
        fun clickText(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
        compose.onNodeWithContentDescription(standard).assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.acp_book_lookup_allow)).assertDoesNotExist()
        clickText(agent)
        compose.onNodeWithText(label(R.string.acp_book_context_mode)).assertDoesNotExist()
        compose.onNodeWithContentDescription(selected).assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.acp_book_context_mode)).performScrollTo().assertIsDisplayed()
        clickText(label(R.string.acp_book_lookup_allow))
        compose.onNodeWithText(label(R.string.acp_book_lookup_pending)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { support.value = false }
        compose.onNodeWithText(label(R.string.acp_book_lookup_unsupported)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { support.value = true }
        compose.onNodeWithText(label(R.string.acp_book_lookup_supported)).performScrollTo().assertIsDisplayed()
        clickText(label(R.string.acp_book_lookup_revoke))
        compose.onNodeWithText(label(R.string.acp_book_context_mode)).performScrollTo().assertIsDisplayed()
        clickText(label(R.string.acp_book_standard))
        compose.onNodeWithContentDescription(standard).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.acp_book_context_mode)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("p", null), choices)
            assertEquals(listOf(Triple(42L, route, true), Triple(42L, route, false)), decisions)
        }
        compose.onNodeWithContentDescription(standard).performClick()
        compose.onNodeWithText(label(R.string.acp_book_chat_only)).performScrollTo().assertIsDisplayed()
        clickText("Fixture API")
        compose.onNodeWithContentDescription(title("Fixture API")).performClick()
        clickText(label(R.string.acp_book_standard))
        compose.onNodeWithContentDescription(standard).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(21L), apiChoices); assertEquals(listOf("p", null, null), choices) }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun connectionOperationsHaveVisibleBusyStateAndNoConflictActions() {
        val fixture = AcpConnectionConfig("c", "Synthetic bridge", "https://example.test")
        val profile = AcpAgentProfile("p", "c", "Synthetic agent", "fixture")
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(fixture), profiles = listOf(profile)))
        val busy = MutableStateFlow(false)
        val failure = MutableStateFlow(false)
        val result = MutableStateFlow<AcpConnectionTestResult?>(null)
        val vm = mockk<AcpConnectionsViewModel>(relaxed = true)
        every { vm.state } returns saved
        every { vm.busy } returns busy
        every { vm.failed } returns failure
        every { vm.authenticationRequired } returns MutableStateFlow(false)
        every { vm.discovered } returns MutableStateFlow<DiscoveredAgents?>(null)
        every { vm.testResult } returns result
        every { vm.errorKind } returns MutableStateFlow<AcpErrorKind?>(AcpErrorKind.ACCESS_DENIED)
        every { vm.testedProfileName } returns MutableStateFlow(profile.name)
        every { vm.profileConfig } returns MutableStateFlow(null)
        every { vm.dismissTest() } answers { result.value = null }
        every { vm.dismissError() } answers { failure.value = false }
        var started: String? = null
        compose.setContent { MoReadTheme(AppearanceSettings()) { AcpConnectionsScreen({}, { started = it }, vm) } }
        compose.onNodeWithText(label(R.string.acp_test)).performScrollTo().assertIsDisplayed().performClick()
        verify(exactly = 1) { vm.test("p") }
        compose.runOnIdle { busy.value = true }
        compose.onNodeWithTag("secondary-page-list").performScrollToNode(hasText(label(R.string.acp_connection_working)))
        compose.onNodeWithText(label(R.string.acp_connection_working)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.acp_add_connection)).assertIsNotEnabled()
        compose.onNodeWithTag("secondary-page-list").performScrollToNode(hasText(label(R.string.acp_start)))
        compose.onNodeWithText(label(R.string.acp_start)).assertIsNotEnabled()
        compose.runOnIdle {
            busy.value = false
            result.value = AcpConnectionTestResult(AcpInitializeResult(1, null, AcpAgentCapabilities()), true, false, true)
        }
        compose.onNodeWithText(label(R.string.acp_test_result)).assertIsDisplayed()
        val application = RuntimeEnvironment.getApplication()
        compose.onNodeWithText(application.getString(R.string.acp_test_handshake_ready, 1)).assertIsDisplayed()
        compose.onNodeWithText(application.getString(R.string.acp_test_session_ready, label(R.string.acp_yes))).assertIsDisplayed()
        compose.onNodeWithText(application.getString(R.string.acp_test_book_lookup, label(R.string.acp_yes))).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.ai_companion_adopt)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.ai_companion_keep)).performClick()
        verify(exactly = 0) { vm.useTestedAsCompanion(any()) }
        compose.runOnIdle { failure.value = true }
        compose.onNodeWithText(label(R.string.acp_access_denied)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.acp_ok)).performClick()
        compose.onNodeWithText(label(R.string.acp_start)).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("p", started) }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun permissionsSortOnceFirstAndWarnNextToPersistentAgentChoice() {
        val options = listOf(
            AcpPermissionOption("permanent-id", "Persistent fixture", "allow_always"),
            AcpPermissionOption("deny-id", "Reject fixture", "reject_once"),
            AcpPermissionOption("once-id", "Once fixture", "allow_once"),
            AcpPermissionOption("other-id", "Other fixture", "unknown")
        )
        assertEquals(listOf("once-id", "deny-id", "other-id", "permanent-id"),
            options.sortedBy { permissionPriority(it.kind) }.map { it.optionId })
        var answer: AcpPermissionOutcome? = null
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                AcpPermissionDialog(AcpPermissionRequest(JsonPrimitive(1), "session", options = options,
                    raw = JsonObject(emptyMap())), "Fixture") { answer = it }
            }
        }
        compose.onNodeWithText("Once fixture").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(AcpPermissionOutcome.Selected("once-id"), answer) }
        compose.onNodeWithText(label(R.string.acp_permission_persistent_risk)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Persistent fixture").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(AcpPermissionOutcome.Selected("permanent-id"), answer) }
        compose.onNodeWithText(label(R.string.acp_cancel)).performClick()
        compose.runOnIdle { assertEquals(AcpPermissionOutcome.Cancelled, answer) }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun configurationUsesWholeRowAndBlocksAllChoicesUntilAcknowledged() {
        val model = AcpConfigOption("model", "Model", currentValue = "fast", choices = listOf(
            AcpConfigOptionChoice("fast", "Fast", description = "Quick replies"),
            AcpConfigOptionChoice("strong", "Strong", description = "Longer reasoning")
        ))
        val effort = AcpConfigOption("effort", "Extra reasoning", currentValue = "false", valueType = AcpConfigValueType.BOOLEAN)
        val state = mutableStateOf(AcpSessionUiState(connectionStatus = AcpConnectionStatus.CONNECTED, sessionId = "s", configOptions = listOf(model, effort)))
        val changes = mutableListOf<Pair<String, String>>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                MoReadTheme(AppearanceSettings(themeMode = ThemeMode.DARK)) {
                    AcpConfigSheet(state.value, {}, onSelect = { option, value ->
                        changes.add(option.id to value)
                        state.value = state.value.copy(updatingConfigIds = setOf(option.id))
                    })
                }
            }
        }
        compose.onNodeWithText("Longer reasoning").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("model" to "strong"), changes) }
        compose.onNodeWithText("Extra reasoning").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(updatingConfigIds = emptySet(), configOptions = listOf(model.copy(currentValue = "strong"), effort)) }
        compose.onNodeWithText("Extra reasoning").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("model" to "strong", "effort" to "true"), changes) }
        compose.runOnIdle { state.value = state.value.copy(updatingConfigIds = emptySet(), connectionStatus = AcpConnectionStatus.DISCONNECTED) }
        compose.onNodeWithText("Extra reasoning").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun currentAgentAndCurrentSessionAreNotDestructiveNavigationActions() {
        val saved = AcpPersistedState(profiles = listOf(AcpAgentProfile("p","c","Fixture agent","fixture")),
            recentSessions = listOf(AcpRecentSessionRecord("p","c","s","Current conversation")))
        val state = mutableStateOf(AcpSessionUiState(activeProfileId = "p", sessionId = "s",
            connectionStatus = AcpConnectionStatus.CONNECTED, capabilities = AcpAgentCapabilities(loadSession = true),
            turnState = AcpTurnState.STREAMING))
        val selected = mutableListOf<String>()
        compose.setContent { MoReadTheme(AppearanceSettings()) { AcpSessionList(saved, state.value, {}, { selected.add(it) }, { selected.add(it) }, {}, {}, {}) } }
        compose.onNodeWithText("✓ Fixture agent").assertIsNotEnabled()
        compose.onNodeWithText("Current conversation").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(connectionStatus = AcpConnectionStatus.DISCONNECTED) }
        compose.onNodeWithText("✓ Fixture agent").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("p"), selected) }
    }

    @Test
    fun followsEndOfTallLastAnswerRatherThanItsBeginning() {
        assertEquals(420, acpTailScrollDelta(2, 1, 1040, 620))
        assertEquals(0, acpTailScrollDelta(2, 1, 615, 620))
        assertEquals(null, acpTailScrollDelta(3, 1, 1040, 620))
        assertEquals(0, acpTailScrollDelta(0, null, 0, 620))
    }
    @Test
    fun toolStatesAndSummariesMapToExecutionSteps() {
        val expected = mapOf(
            AcpToolCallStatus.PENDING to AgentStepState.RUNNING,
            AcpToolCallStatus.IN_PROGRESS to AgentStepState.RUNNING,
            AcpToolCallStatus.UNKNOWN to AgentStepState.RUNNING,
            AcpToolCallStatus.COMPLETED to AgentStepState.SUCCEEDED,
            AcpToolCallStatus.FAILED to AgentStepState.FAILED,
            AcpToolCallStatus.CANCELLED to AgentStepState.FAILED
        )
        assertEquals(AcpToolCallStatus.entries.toSet(), expected.keys)
        expected.forEach { (status, state) ->
            val step = AcpToolCallState(
                toolCallId = "call-1", title = "Read file", name = "read",
                status = status, rawInputSummary = "{\"path\":\"book.txt\"}", contentSummary = "result"
            ).toExecutionStep()
            assertEquals("call-1", step.callId)
            assertEquals("read", step.toolName)
            assertEquals("Read file", step.displayName)
            assertEquals(state, step.state)
            assertEquals("{\"path\":\"book.txt\"}", step.arguments)
            assertEquals("result", step.resultPreview)
            assertEquals(if (status == AcpToolCallStatus.FAILED) "result" else "", step.detail)
        }
        val fallback = AcpToolCallState(toolCallId = "2", kind = "search").toExecutionStep()
        assertEquals("search", fallback.toolName)
        assertEquals("search", fallback.displayName)
        assertEquals("{}", fallback.arguments)
    }

    @Test
    fun keyResourcesResolveAndFormatInChineseAndEnglish() {
        val base = RuntimeEnvironment.getApplication()
        listOf("zh-CN", "en-US").forEach { language ->
            val configuration = Configuration(base.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
            }
            val context = base.createConfigurationContext(configuration)
            listOf(R.string.acp_chat, R.string.acp_cancel, R.string.acp_direct,
                R.string.acp_origin_changed, R.string.acp_no_profiles, R.string.acp_waiting_permission)
                .forEach { assertTrue("$language: $it", context.getString(it).isNotBlank()) }
            val permission = context.getString(R.string.acp_permission_title, "TestAgent")
            assertTrue(permission.contains("TestAgent"))
            val capabilities = context.getString(R.string.acp_capabilities, "LIST", "LOAD", "RESUME")
            listOf("LIST", "LOAD", "RESUME").forEach { assertTrue(capabilities.contains(it)) }
            if (language == "en-US") assertEquals("ACP chat", context.getString(R.string.acp_chat))
            else assertEquals("ACP 自由聊天", context.getString(R.string.acp_chat))
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun compactConfigSheetOrdersModelsFirstFoldsLongListsSupportsSearchAndToggles() {
        val permissionMode = AcpConfigOption(
            id = "mode", name = "Permission Mode", category = "mode", currentValue = "ask",
            choices = listOf(
                AcpConfigOptionChoice("ask", "Always Ask", description = "Ask before tool"),
                AcpConfigOptionChoice("auto", "Auto", description = "Reviewer checks"),
                AcpConfigOptionChoice("plan", "Plan", description = "Read only"),
                AcpConfigOptionChoice("bypass", "Bypass", description = "Skip prompts")
            )
        )
        val models = (1..10).map { AcpConfigOptionChoice("m$it", "Model-$it") }
        val modelOpt = AcpConfigOption(id = "model", name = "Model", category = "model", currentValue = "m1", choices = models)
        val effortOpt = AcpConfigOption(
            id = "effort", name = "Thought", category = "thought_level", currentValue = "low",
            choices = listOf(
                AcpConfigOptionChoice("low", "Low"),
                AcpConfigOptionChoice("medium", "Medium"),
                AcpConfigOptionChoice("high", "High")
            )
        )
        val selectedChanges = mutableListOf<Pair<String, String>>()
        val bookOnlyState = mutableStateOf(false)
        val injectPresetsState = mutableStateOf(false)
        val injectMaskState = mutableStateOf(true)
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                AcpConfigOptionsSheet(
                    title = label(R.string.acp_companion_remote_config),
                    options = listOf(permissionMode, effortOpt, modelOpt),
                    canChange = true,
                    loading = false,
                    updating = false,
                    errorText = null,
                    onDismiss = {},
                    onSelect = { opt, value -> selectedChanges += opt.id to value },
                    onReset = {},
                    scopeToggle = bookOnlyState.value to { bookOnlyState.value = it },
                    contextToggles = AcpFreeChatContextToggles(
                        injectPresets = injectPresetsState.value,
                        injectMask = injectMaskState.value,
                        onPresetsChange = { injectPresetsState.value = it },
                        onMaskChange = { injectMaskState.value = it }
                    )
                )
            }
        }
        // Long lists and permission mode are collapsed by default.
        compose.onNodeWithText("Model-9").assertDoesNotExist()
        compose.onNodeWithText("Bypass").assertDoesNotExist()
        // Effort chips stay visible and clickable.
        compose.onNodeWithText("High").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("effort" to "high"), selectedChanges) }
        // Expand 10-item model selector, search for Model-9, and pick it.
        compose.onNodeWithText("Model").performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.acp_config_search_hint)).performScrollTo().performTextInput("Model-9")
        compose.onNode(hasText("Model-9") and isSelectable()).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals("model" to "m9", selectedChanges.last())
        }
        // Scope & context toggles react cleanly.
        compose.onNodeWithText(label(R.string.acp_book_config_only_title)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.acp_free_chat_inject_presets)).performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(bookOnlyState.value)
            assertTrue(injectPresetsState.value)
            assertTrue(injectMaskState.value)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun shrinkingCollapsibleChoicesClearsSearchAndShowsAllItems() {
        val tenChoices = (1..10).map { AcpConfigOptionChoice("m$it", "Model-$it") }
        val optionState = mutableStateOf(
            AcpConfigOption(id = "model", name = "Model", category = "model", currentValue = "m1", choices = tenChoices)
        )
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                AcpConfigOptionsSheet(
                    title = label(R.string.acp_companion_remote_config),
                    options = listOf(optionState.value),
                    canChange = true,
                    loading = false,
                    updating = false,
                    errorText = null,
                    onDismiss = {},
                    onSelect = { _, _ -> }
                )
            }
        }
        compose.onNodeWithText("Model").performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.acp_config_search_hint)).performScrollTo().performTextInput("Model-9")
        compose.onNode(hasText("Model-2") and isSelectable()).assertDoesNotExist()
        compose.runOnIdle {
            optionState.value = optionState.value.copy(choices = tenChoices.take(5))
        }
        compose.onNodeWithText(label(R.string.acp_config_search_hint)).assertDoesNotExist()
        compose.onNode(hasText("Model-2") and isSelectable()).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Model-5") and isSelectable()).performScrollTo().assertIsDisplayed()
    }
}
