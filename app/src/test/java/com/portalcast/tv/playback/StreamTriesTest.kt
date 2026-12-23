package com.portalcast.tv.playback

import androidx.media3.common.C
import com.portalcast.tv.SharedCases
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTriesTest {
    @Test
    fun `tries, pauses and giving up, as in the web and Apple TV apps`() {
        val cases = SharedCases.load("stream-tries.json")
        assertTrue(cases.isNotEmpty())
        for (c in cases) {
            val tries = StreamTries()
            c.getValue("steps").jsonArray.map { it.jsonObject }.forEachIndexed { i, s -> step(tries, s, "${c["name"]}, step ${i + 1}") }
        }
    }

    private fun step(tries: StreamTries, s: JsonObject, name: String) {
        val at = s.getValue("atMs").jsonPrimitive.long
        when (val what = s.getValue("do").jsonPrimitive.content) {
            "fails" -> assertEquals(name, s.getValue("pauseMs").jsonPrimitive.longOrNull, tries.failed(at, s["status"]?.jsonPrimitive?.intOrNull))
            "plays" -> tries.plays(at)
            "refused" -> assertEquals(name, s.getValue("asksAnew").jsonPrimitive.boolean, tries.mayAskAnew(at))
            "again" -> tries.reset()
            else -> throw AssertionError("unknown step $what")
        }
    }

    @Test
    fun `parts that each fail once are not asked for again without a pause`() {
        var now = 0L
        val policy = policy(LoadSituation(hasPlayed = true)) { now }
        assertEquals(0L, policy.pauseMs(errorCount = 1, code = 502))
        now = 3_000
        assertEquals(1_000L, policy.pauseMs(errorCount = 1, code = 502))
        now = 63_000
        assertEquals(0L, policy.pauseMs(errorCount = 1, code = 502))
        now = 121_000
        assertEquals("a minute after its first failure", C.TIME_UNSET, policy.pauseMs(errorCount = 7, code = 502))
    }

    private fun policy(situation: LoadSituation, now: () -> Long) = PortalcastLoadErrorPolicy({ _, _ -> }, now) { situation }

    /** When a load that fails until [backAtMs] is tried, and whether it comes through. */
    private fun triedAt(situation: LoadSituation, backAtMs: Long): Pair<List<Long>, Boolean> {
        var now = 0L
        val policy = policy(situation) { now }
        val at = mutableListOf<Long>()
        while (true) {
            val pause = policy.pauseMs(errorCount = at.size + 1, code = null, isPart = true)
            if (pause == C.TIME_UNSET) return at to false
            now += pause
            at += now
            if (now >= backAtMs) return at to true
        }
    }

    @Test
    fun `one part that fails while it plays is loaded again at once, and nothing is seen`() {
        assertEquals(listOf(0L) to true, triedAt(LoadSituation(isLive = true, hasPlayed = true), backAtMs = 0))
    }

    @Test
    fun `an outage of 20 s is over for the player 5 s later at most`() {
        val (at, isBack) = triedAt(LoadSituation(isLive = true, hasPlayed = true), backAtMs = 20_000)
        assertTrue("$at", isBack && at.last() <= 25_000)
        assertFalse("after a minute it is up", triedAt(LoadSituation(hasPlayed = true), backAtMs = 70_000).second)
    }

    @Test
    fun `before the first picture it gives up sooner`() {
        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L, 18_000L) to false, triedAt(LoadSituation(), backAtMs = 70_000))
    }

    @Test
    fun `a live part that is not there gets two quick tries, a stream being opened again has its tries counted elsewhere`() {
        val live = policy(LoadSituation(isLive = true, hasPlayed = true)) { 0L }
        assertEquals(listOf(1_000L, 2_000L, C.TIME_UNSET), List(3) { live.pauseMs(errorCount = it + 1, code = 404, isPart = true) })
        assertEquals("the next part has its own", 1_000L, live.pauseMs(errorCount = 1, code = 404, isPart = true))
        assertEquals(0L, policy(LoadSituation(isLive = true, hasPlayed = true)) { 0L }.pauseMs(errorCount = 1, code = 404))
        val again = policy(LoadSituation(isLive = true, hasPlayed = true, isOpenedAgain = true)) { 0L }
        assertEquals(C.TIME_UNSET, again.pauseMs(errorCount = 1, code = 502))
    }
}
