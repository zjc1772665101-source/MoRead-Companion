package com.mozhi.reader.feature.reader

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.KnowledgeSnapshot
import com.mozhi.reader.ai.listen.ListenState
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.datastore.ReaderSettings
import com.mozhi.reader.core.datastore.ReaderTheme
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.speech.TtsEngineMode
import com.mozhi.reader.ui.theme.AppearanceSettings
import com.mozhi.reader.ui.theme.MoReadTheme
import com.mozhi.reader.ui.theme.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderR2VisualInteractionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun recapShowsLoadingThenRecoversFromFailureInPlaceWithNativeBookHeading() {
        val book = BookEntity(id = 88, title = "空铃试读", author = "", coverPath = null, epubPath = "",
            sourceType = BookSourceType.EPUB, importedAt = 1, totalChapters = 3)
        val pending = CompletableDeferred<Unit>()
        var attempts = 0
        compose.setContent {
            MoReadTheme(AppearanceSettings(themeMode = ThemeMode.DARK)) {
                RecapExportButton(book, emptyList(), R.string.recap_view, load = {
                    if (++attempts == 1) { pending.await(); error("synthetic read failure") }
                    KnowledgeSnapshot(book, readingScope = ReadingScope.upto(0, 2))
                })
            }
        }
        compose.onNodeWithText("查看 / 导出前情").performClick()
        compose.onNodeWithText("正在读取前情…").assertIsDisplayed()
        compose.runOnIdle { pending.complete(Unit) }
        compose.onNodeWithText("重新读取").assertIsDisplayed().performClick()
        compose.onNodeWithText(book.title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("# " + book.title).assertDoesNotExist()
        compose.onNodeWithText("保存为文件").assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        compose.runOnIdle { assertEquals(2, attempts) }
    }

    @Test fun dockedRightStillHasActionablePlaybackAndMoreControlsAt320dp() {
        var toggled = 0
        var ended = 0
        val state = ListenState(1, "空铃试读", chapterIndex = 0, chapterTitle = "雨停了", chapterCount = 3,
            sentenceStart = 0, sentenceEnd = 2, isPlaying = false, engineMode = TtsEngineMode.SYSTEM)
        compose.setContent {
            MoReadTheme(AppearanceSettings(themeMode = ThemeMode.DARK)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ReaderListenOrb(state, null, readerPalette(ReaderSettings(theme = ReaderTheme.DARK), true),
                        onOpenPlayer = {}, onToggle = { toggled++ }, onPrevSentence = {}, onNextSentence = {},
                        onPrevChapter = {}, onNextChapter = {}, onSleepTimer = {}, onExit = { ended++ })
                }
            }
        }
        val orb = compose.onNodeWithContentDescription("听书控制")
        val start = orb.getUnclippedBoundsInRoot()
        val sx = (start.left + start.right) / 2
        val sy = (start.top + start.bottom) / 2
        compose.onRoot().performTouchInput { swipe(Offset(sx.toPx(), sy.toPx()), Offset(width - 18f, sy.toPx()), 400) }
        compose.mainClock.advanceTimeBy(1200)
        val pane = compose.onRoot().getUnclippedBoundsInRoot()
        assertTrue("Drag must really dock on the right", orb.getUnclippedBoundsInRoot().left > (pane.left + pane.right) / 2)
        orb.performTouchInput { click() }
        compose.mainClock.advanceTimeBy(800)
        fun reachable(label: String): SemanticsNodeInteraction {
            val node = compose.onNodeWithContentDescription(label).assertIsDisplayed()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("Off-screen action: $label at $bounds in $pane", bounds.left >= pane.left && bounds.right <= pane.right)
            return node
        }
        reachable("上一段"); reachable("下一段"); reachable("继续").performTouchInput { click() }
        reachable("更多听书操作").performTouchInput { click() }
        compose.mainClock.advanceTimeBy(400)
        reachable("结束听书").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, toggled); assertEquals(1, ended) }
        orb.assertHasClickAction().performClick()
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithContentDescription("上一段").assertDoesNotExist()
    }
}
