package com.portalcast.tv.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.portalcast.tv.data.model.DiscoverFacets
import com.portalcast.tv.data.model.FacetValue
import com.portalcast.tv.ui.discover.FilterDim
import com.portalcast.tv.ui.discover.FilterMenu
import com.portalcast.tv.ui.discover.PosterBadges
import com.portalcast.tv.ui.live.LiveFilter
import com.portalcast.tv.ui.live.LiveGroupList
import com.portalcast.tv.ui.movies.CategoryListPadding
import com.portalcast.tv.ui.movies.titlesStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Many TVs cut the picture's edges off: what can be focused keeps [SafeSide] from both sides. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class ScreenEdgeTest {
    @get:Rule val rule = createComposeRule()

    private fun check(content: @Composable () -> Unit) {
        rule.setContent { Box(Modifier.fillMaxSize()) { content() } }
        rule.mainClock.advanceTimeBy(400)
        rule.waitForIdle()
        val all = rule.onAllNodes(hasClickAction())
        val count = all.fetchSemanticsNodes().size
        assertTrue("nothing to focus", count > 0)
        for (i in 0 until count) {
            val b = all[i].getBoundsInRoot()
            assertTrue("$b", b.left.value >= SafeSide.value - 0.5f && b.right.value <= 960f - SafeSide.value + 0.5f)
        }
    }

    @Test fun liveTvGroups() = check { LiveGroupList(LiveFilter.withSyntheticGroups(emptyList()), "", {}) }

    @Test fun categories() = check {
        LazyColumn(Modifier.width(256.dp), contentPadding = CategoryListPadding) {
            items(3) { SideListItem(text = "Category $it", selected = it == 0, onClick = {}) }
        }
    }

    @Test fun aCategorysTitlesWithoutTheList() = assertEquals(PageSide, titlesStart(listShown = false))

    @Test fun filters() {
        val values = listOf(FacetValue("A", 3))
        val focus = FilterDim.entries.associateWith { FocusRequester() }
        check {
            Box(Modifier.fillMaxSize()) {
                FilterMenu(
                    facets = DiscoverFacets(genres = values, languages = values), query = null,
                    focus = focus, topPx = 0, onOpen = {}, onClear = {}, onDismiss = {},
                )
            }
        }
    }

    /** On a poster the channel's name ends before the rating starts, however long it is. */
    @Test fun theChannelStaysBesideTheRating() {
        rule.setContent {
            Box(Modifier.width(119.dp)) { PosterBadges("A Channel With A Very Long Name", null, null, badge = null, rating = "8.4") }
        }
        val channel = rule.onNodeWithText("A Channel With A Very Long Name").getBoundsInRoot()
        val star = rule.onNodeWithText("★").getBoundsInRoot()
        assertTrue("$channel over $star", channel.right < star.left)
    }
}
