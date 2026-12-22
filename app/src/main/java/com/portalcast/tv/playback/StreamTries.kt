package com.portalcast.tv.playback

/**
 * What the player does again by itself for one stream, and when that starts anew: after [STEADY_MS] of
 * playing. That it opened is not enough: one that opens and is refused, or ends, each time would go
 * round without end.
 */
class StreamTries {
    private var hasAskedAnew = false
    private var ends = 0
    private var playedMs = 0L

    fun opened() { playedMs = 0L }

    fun played(ms: Long) {
        playedMs += ms
        if (playedMs >= STEADY_MS) reset()
    }

    /** A refused link is asked for anew once. */
    fun mayAskAnew(): Boolean {
        val may = !hasAskedAnew
        hasAskedAnew = true
        return may
    }

    /** A live stream ended: 1, 2, 4 ... 30 s until it is opened again. */
    fun reopenPauseMs(): Long = (1_000L shl minOf(ends++, 5)).coerceAtMost(30_000L)

    fun reset() {
        hasAskedAnew = false
        ends = 0
    }

    companion object {
        const val STEADY_MS = 60_000L
    }
}
