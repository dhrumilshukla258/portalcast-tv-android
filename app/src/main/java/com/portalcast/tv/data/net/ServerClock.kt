package com.portalcast.tv.data.net

import okhttp3.Response

/** The server's time, from the `Date` of its answers: a TV's own clock can be hours off. */
object ServerClock {
    @Volatile private var ahead = 0L

    /** For answers from the network only: a stored one has the date it was stored. */
    fun report(response: Response) {
        // Whole seconds, so rounded up.
        response.headers.getDate("Date")?.let { ahead = it.time + 1000 - System.currentTimeMillis() }
    }

    fun now(): Long = System.currentTimeMillis() + ahead
}
