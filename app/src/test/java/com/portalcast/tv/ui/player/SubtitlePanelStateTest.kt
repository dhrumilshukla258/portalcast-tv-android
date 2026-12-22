package com.portalcast.tv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the subtitles panel says is on, each time it opens (SubtitlePanelState.showing). */
class SubtitlePanelStateTest {
    private val builtIn = listOf(TextTrackOption("0:0", "English", true))

    @Test fun aFileBesideTheVideoKeepsItsMark() {
        val reopened = SubtitlePanelState().showing(DrawnSubtitle("File · English", fileUrl = "/api/local/sub/2"))
        assertEquals("File · English", reopened.activeLabel)
        assertEquals("/api/local/sub/2", reopened.activeFile)
        assertNull(reopened.activeKey)
    }

    @Test fun anOnlineOneKeepsItsNameAndMark() {
        val before = SubtitlePanelState(activeFile = "/api/local/sub/2")
        val reopened = before.showing(DrawnSubtitle("Online · Release", onlineKey = "os:5"))
        assertEquals("Online · Release", reopened.activeLabel)
        assertEquals("os:5", reopened.activeKey)
        assertNull(reopened.activeFile)
    }

    @Test fun elseTheBuiltInTrackOrOff() {
        assertEquals("English (built-in)", SubtitlePanelState(embedded = builtIn).showing(null).activeLabel)
        assertEquals("Off", SubtitlePanelState().showing(null).activeLabel)
    }
}
