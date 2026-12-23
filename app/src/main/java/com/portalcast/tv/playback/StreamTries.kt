package com.portalcast.tv.playback

/**
 * What the player does again by itself for one title or channel whose stream stops, how fast, and when it gives up. The rule is
 * shared with the web and Apple TV apps (test resources shared-cases/stream-tries.json). It starts anew after
 * [STEADY_MS] of playing: that a stream opened is not enough, one that opens and ends, or is refused, each
 * time would go round without end. Times are a clock's that never goes back (elapsedRealtime).
 */
class StreamTries {
    private var hasAskedAnew = false
    private var tries = 0
    private var missing = 0
    /** A picture came, now or earlier: it is there and can be played. */
    var hasPlayed = false
        private set
    /** Since the first failure, without the time it played. */
    private var spentMs = 0L
    private var failedAt: Long? = null
    private var playsSince: Long? = null

    /** It is open or playing at [nowMs]. */
    fun plays(nowMs: Long) {
        hasPlayed = true
        failedAt?.let { spentMs += nowMs - it }
        failedAt = null
        val since = playsSince ?: nowMs.also { playsSince = it }
        if (nowMs - since >= STEADY_MS) reset()
    }

    /**
     * It failed, ended or stalled: how long until it is opened again; null: give up. [waitedMs]: how long the
     * picture had stood still by then, while the player tried by itself.
     */
    fun failed(nowMs: Long, status: Int? = null, waitedMs: Long = 0L): Long? {
        stopped(nowMs)
        spentMs += failedAt?.let { nowMs - it } ?: waitedMs
        failedAt = nowMs
        if (status == 404 && ++missing > MISSING_TRIES) return null
        return pauseMs(tries, spentMs, hasPlayed)?.also { tries++ }
    }

    /** A refused link is asked for anew once. */
    fun mayAskAnew(nowMs: Long): Boolean {
        stopped(nowMs)
        return !hasAskedAnew.also { hasAskedAnew = true }
    }

    private fun stopped(nowMs: Long) {
        if (playsSince != null) plays(nowMs)
        playsSince = null
    }

    /** The viewer wants it again, or it played for a minute. */
    fun reset() {
        hasAskedAnew = false
        tries = 0
        missing = 0
        spentMs = 0L
        failedAt = null
        playsSince = null
    }

    companion object {
        const val STEADY_MS = 60_000L
        private const val GIVE_UP_MS = 60_000L
        private val PAUSES_MS = longArrayOf(0L, 1_000L, 2_000L, 5_000L, 10_000L, 20_000L)
        /** 404: it is not there. The first pauses only. */
        const val MISSING_TRIES = 4
        /** Before the first picture ever came. */
        private const val FIRST_TRIES = 5

        /** The pause after [tries] tries that took [spentMs] so far, at most [maxMs]; null: give up. */
        fun pauseMs(tries: Int, spentMs: Long, hasPlayed: Boolean, maxMs: Long = Long.MAX_VALUE): Long? =
            minOf(PAUSES_MS[tries.coerceAtMost(PAUSES_MS.lastIndex)], maxMs)
                .takeIf { spentMs + it <= GIVE_UP_MS && (hasPlayed || tries < FIRST_TRIES) }
    }
}
