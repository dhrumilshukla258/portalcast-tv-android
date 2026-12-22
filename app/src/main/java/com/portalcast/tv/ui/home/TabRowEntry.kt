package com.portalcast.tv.ui.home

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.delay

/**
 * Which button of the tab row takes the focus that enters it: the current tab, except on the way
 * back from Settings. Compose asks the row's `enter` rule also when the app itself moves focus onto
 * one of its buttons, so without this the gear could not be reached from outside the row.
 */
internal class TabRowEntry(private val settings: FocusRequester) {
    private var toSettings = false

    fun target(currentTab: FocusRequester): FocusRequester = if (toSettings) settings else currentTab

    /** Focus onto the gear as soon as it can take it; [rowFocused] tells when it has. */
    suspend fun focusSettings(rowFocused: () -> Boolean) {
        toSettings = true
        try {
            repeat(20) {
                withFrameNanos { }
                runCatching { settings.requestFocus() }
                withFrameNanos { }
                if (rowFocused()) return
                delay(40)
            }
        } finally {
            toSettings = false
        }
    }
}
