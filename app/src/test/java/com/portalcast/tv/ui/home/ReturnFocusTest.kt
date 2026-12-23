package com.portalcast.tv.ui.home

import android.annotation.SuppressLint
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.portalcast.tv.ui.components.ReturnFocus
import com.portalcast.tv.ui.components.TvTextField
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Closing a page or panel puts focus on the button that opened it, with HomeScreen's own rules around it. */
@OptIn(ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class ReturnFocusTest {
    @get:Rule val rule = createComposeRule()

    private var settingsOpen by mutableStateOf(false)
    private var categoriesOpen by mutableStateOf(false)
    private var backToFilters by mutableStateOf(false)
    private val tab = FocusRequester()
    private val gear = FocusRequester()
    private val card = FocusRequester()

    @Composable
    private fun Stop(tag: String, requester: FocusRequester) =
        Box(Modifier.width(100.dp).height(40.dp).focusRequester(requester).focusable().testTag(tag))

    @Composable
    private fun Page(tag: String) {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { first.requestFocus() }
        Stop(tag, first)
    }

    /** The tab row's `enter` rule and the way back from Settings, as in HomeScreen. */
    @SuppressLint("RememberReturnType") // lint does not see the app's internal TabRowEntry from here and takes it for Unit
    @Composable
    private fun Home(fromSettings: Boolean) {
        val entry = remember { TabRowEntry(gear) }
        var rowFocused by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { if (fromSettings) entry.focusSettings { rowFocused } }
        Column {
            Row(
                Modifier.onFocusChanged { rowFocused = it.hasFocus }
                    .focusProperties { enter = { entry.target(tab) } }
                    .focusGroup(),
            ) {
                Stop("tab", tab)
                Stop("gear", gear)
            }
            Box(Modifier.fillMaxWidth().focusGroup()) {
                if (categoriesOpen) Page("category") else {
                    val filters = remember { FocusRequester() }
                    ReturnFocus(filters.takeIf { backToFilters }) { backToFilters = false }
                    Row {
                        Stop("card", card)
                        Stop("filters", filters)
                    }
                }
            }
        }
    }

    private fun settle() {
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
    }

    @Test fun closingSettingsGoesBackToTheGear() {
        var visited = false
        rule.setContent { if (settingsOpen) Page("theme") else Home(fromSettings = visited) }
        visited = true
        rule.runOnIdle { settingsOpen = true }
        settle()
        rule.onNodeWithTag("theme").assertIsFocused()
        rule.runOnIdle { settingsOpen = false }
        settle()
        rule.onNodeWithTag("gear").assertIsFocused()
        // Later the row is entered at the current tab again.
        rule.runOnIdle { card.requestFocus() }
        rule.runOnIdle { tab.requestFocus() }
        rule.onNodeWithTag("tab").assertIsFocused()
    }

    @Test fun closingTheCategoriesGoesBackToFilters() {
        rule.setContent { Home(fromSettings = false) }
        rule.runOnIdle { categoriesOpen = true }
        settle()
        rule.onNodeWithTag("category").assertIsFocused()
        rule.runOnIdle { categoriesOpen = false; backToFilters = true }
        settle()
        rule.onNodeWithTag("filters").assertIsFocused()
        rule.runOnIdle { assertFalse(backToFilters) }
    }

    @Test fun aFieldKeepsFocusWhileItsFormIsBusy() {
        var enabled by mutableStateOf(true)
        val field = FocusRequester()
        rule.setContent {
            Box(Modifier.testTag("field").onFocusChanged { fieldFocused = it.hasFocus }) {
                TvTextField(value = "x", onValueChange = {}, label = "Password", enabled = enabled, focusRequester = field)
            }
        }
        rule.runOnIdle { field.requestFocus() }
        rule.runOnIdle { enabled = false }
        settle()
        rule.runOnIdle { org.junit.Assert.assertTrue(fieldFocused) }
    }
    private var fieldFocused = false
}
