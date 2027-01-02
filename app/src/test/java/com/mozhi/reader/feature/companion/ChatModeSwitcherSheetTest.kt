package com.mozhi.reader.feature.companion

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpConnectionStatus
import com.mozhi.reader.ai.acp.AcpSessionUiState
import com.mozhi.reader.core.acp.AcpAgentProfile
import com.mozhi.reader.core.acp.AcpPersistedState
import com.mozhi.reader.feature.acp.AcpChatScreen
import com.mozhi.reader.feature.acp.AcpChatViewModel
import com.mozhi.reader.ui.theme.AppearanceSettings
import com.mozhi.reader.ui.theme.MoReadTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatModeSwitcherSheetTest {
    @get:Rule val compose = createComposeRule()

    private fun label(id: Int, vararg args: Any) =
        if (args.isEmpty()) RuntimeEnvironment.getApplication().getString(id)
        else RuntimeEnvironment.getApplication().getString(id, *args)

    private val sampleBooks = listOf(
        ChatSwitchBookOption(10L, "First Book"),
        ChatSwitchBookOption(20L, "Second Book")
    )

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun sheetShowsAllThreeModesAndDescriptionsForEveryCurrentMode() {
        val currentState = androidx.compose.runtime.mutableStateOf(ChatModeKind.SINGLE_BOOK)
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                ChatModeSwitcherSheet(
                    config = ChatModeSwitchConfig(
                        current = currentState.value,
                        books = sampleBooks,
                        preferredBookId = 10L
                    ),
                    onDismiss = {}
                )
            }
        }
        ChatModeKind.entries.forEach { current ->
            compose.runOnIdle { currentState.value = current }
            compose.onNodeWithText(label(R.string.chat_mode_book_title)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_mode_book_desc)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_mode_library_title)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_mode_library_desc)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_mode_acp_title)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_mode_acp_desc)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_mode_current)).assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun libraryModeSwitchesToDefaultBookOrPickedSecondBook() {
        val switchedBooks = mutableListOf<Long>()
        var dismissed = 0
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                ChatModeSwitcherSheet(
                    config = ChatModeSwitchConfig(
                        current = ChatModeKind.LIBRARY,
                        books = sampleBooks,
                        preferredBookId = 10L,
                        onSwitchToBook = { switchedBooks.add(it) }
                    ),
                    onDismiss = { dismissed++ }
                )
            }
        }
        compose.onNodeWithText(label(R.string.chat_mode_book_title)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(10L), switchedBooks)
            assertEquals(1, dismissed)
        }
        compose.onNodeWithText(label(R.string.chat_mode_pick_book)).performClick()
        compose.onNodeWithText("Second Book").performClick()
        compose.runOnIdle {
            assertEquals(listOf(10L, 20L), switchedBooks)
            assertEquals(2, dismissed)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun singleBookModeSwitchesToLibraryAndAcp() {
        var libraryClicks = 0
        var acpClicks = 0
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                ChatModeSwitcherSheet(
                    config = ChatModeSwitchConfig(
                        current = ChatModeKind.SINGLE_BOOK,
                        books = sampleBooks,
                        preferredBookId = 10L,
                        onSwitchToLibrary = { libraryClicks++ },
                        onSwitchToAcp = { acpClicks++ }
                    ),
                    onDismiss = {}
                )
            }
        }
        compose.onNodeWithText(label(R.string.chat_mode_library_title)).performClick()
        compose.onNodeWithText(label(R.string.chat_mode_acp_title)).performClick()
        compose.runOnIdle {
            assertEquals(1, libraryClicks)
            assertEquals(1, acpClicks)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun emptyBookshelfShowsHintAndDoesNotSwitchToBook() {
        val switchedBooks = mutableListOf<Long>()
        var dismissed = 0
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                ChatModeSwitcherSheet(
                    config = ChatModeSwitchConfig(
                        current = ChatModeKind.ACP_FREE,
                        books = emptyList(),
                        onSwitchToBook = { switchedBooks.add(it) }
                    ),
                    onDismiss = { dismissed++ }
                )
            }
        }
        compose.onNodeWithText(label(R.string.chat_mode_no_books)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.chat_mode_book_title)).performClick()
        compose.runOnIdle {
            assertTrue(switchedBooks.isEmpty())
            assertEquals(0, dismissed)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun acpScreenOpensModeSwitcherFromTitleAndMoreMenu() {
        val profile = AcpAgentProfile("p", "c", "Alpha Agent", "alpha")
        val vm = mockk<AcpChatViewModel>(relaxed = true)
        every { vm.saved } returns MutableStateFlow(AcpPersistedState(profiles = listOf(profile)))
        every { vm.session } returns MutableStateFlow(
            AcpSessionUiState(
                activeProfileId = "p",
                sessionId = "s",
                connectionStatus = AcpConnectionStatus.CONNECTED
            )
        )
        every { vm.failed } returns MutableStateFlow(false)
        every { vm.authenticationRequired } returns MutableStateFlow(false)

        var librarySwitches = 0
        var bookSwitches = mutableListOf<Long>()
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                AcpChatScreen(
                    profileId = "p",
                    onBack = {},
                    onManage = {},
                    vm = vm,
                    modeSwitch = ChatModeSwitchConfig(
                        current = ChatModeKind.ACP_FREE,
                        books = sampleBooks,
                        preferredBookId = 20L,
                        onSwitchToBook = { bookSwitches.add(it) },
                        onSwitchToLibrary = { librarySwitches++ }
                    )
                )
            }
        }
        compose.waitForIdle()
        // Tap top bar title to open mode switcher sheet
        compose.onNodeWithText("Alpha Agent").performClick()
        compose.onNodeWithText(label(R.string.chat_mode_library_title)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, librarySwitches) }

        // Open via More menu and switch to book
        compose.onNodeWithContentDescription(label(R.string.acp_more_actions)).performClick()
        compose.onNodeWithText(label(R.string.chat_modes_guide_menu)).performClick()
        compose.onNodeWithText(label(R.string.chat_mode_book_title)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(20L), bookSwitches) }
    }
}
