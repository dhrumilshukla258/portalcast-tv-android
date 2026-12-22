package com.portalcast.tv.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.playback.PlaybackSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The subtitles are over the controls while those show, and back at the bottom after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class SubtitlesOverControlsTest {
    @get:Rule val rule = createComposeRule()

    private fun subtitles() = rule.onNodeWithText("Two lines\nof subtitles").getBoundsInRoot()
    private fun settle() { rule.waitForIdle(); rule.mainClock.advanceTimeBy(400); rule.waitForIdle() }

    @Test fun theyMoveUpAndBackDown() {
        var shown by mutableStateOf(false)
        val film = MediaItem(id = "1", name = "A Film")
        val state = PlayerUiState(session = PlaybackSession.Movie(film, "1", null), durationMs = 60_000, videoStats = "1080p")
        rule.setContent {
            var height by remember { mutableIntStateOf(0) }
            Box(Modifier.fillMaxSize()) {
                val lift = rememberSubtitleLift(height.takeIf { shown })
                if (shown) VodOverlay(state, barFocused = true, Modifier.onSizeChanged { height = it.height }) { Box(Modifier.height(70.dp)) }
                SubtitleLine("Two lines\nof subtitles", lift)
            }
        }
        settle()
        val low = subtitles()
        rule.runOnIdle { shown = true }
        settle()
        val title = rule.onNodeWithText("A Film").getBoundsInRoot()
        assertTrue("${subtitles()} over $title", subtitles().bottom <= title.top)
        assertTrue("on the screen: ${subtitles()}", subtitles().top.value >= 0f)
        rule.runOnIdle { shown = false }
        settle()
        assertEquals(low.bottom.value, subtitles().bottom.value, 0.5f)
    }

    @Test fun aBuiltInTrackCountsTheBarUnderThePicture() {
        // 1080 high screen, picture 800 high, so 140 of black bar under it; the line's usual 128 from the bottom.
        assertEquals((440f + 128f - 140f) / 800f, subtitlePadding(440f, 128f, 1080, 800), 0.001f)
        assertEquals(0.08f, subtitlePadding(0f, 128f, 1080, 800), 0.001f)
        assertEquals(0.08f, subtitlePadding(20f, 128f, 1080, 800), 0.001f)
    }
}
