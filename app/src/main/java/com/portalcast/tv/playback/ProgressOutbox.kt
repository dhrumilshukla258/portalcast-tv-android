package com.portalcast.tv.playback

import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** A row not stored yet, and when it was written (server time). */
@Serializable
class Unsent(val row: ProgressRecord, val at: Long)

/** Rows kept on this device until they are stored: this viewer's (data/store/UnsentProgress.kt). */
interface KeptProgress {
    suspend fun load(): List<Unsent>
    fun keep(rows: List<Unsent>)
}

/**
 * Progress rows on their way to the server: one at a time, the newest of each id only, so a save
 * never lands after the finish that followed it. They are tried until they are stored, also after a
 * restart; what another device wrote meanwhile wins. The web app's utils/progressWriter.ts does the same.
 */
class ProgressOutbox(
    private val users: UserRepository,
    private val scope: CoroutineScope,
    private val kept: KeptProgress?,
    /** The server's time: what `updatedAt` is compared with. */
    private val serverNow: () -> Long,
) {
    private val lock = Any()
    private val rows = LinkedHashMap<String, Unsent>()
    /** Another device may have written since [rows] were: compared with the server before they go out. */
    private var stale = false
    private var sending = false
    private val waiting = mutableListOf<CompletableDeferred<Boolean>>()
    /** When each row was last asked for: a lookup that took longer is out of date. */
    private val asked = HashMap<String, Long>()
    private var outdated = 0L
    private var turns = 0L

    val turn: Long get() = synchronized(lock) { turns }

    /** True when row [id] was asked for after [since], or a card was removed: what a lookup found is old. */
    fun newerThan(since: Long, id: String): Boolean = synchronized(lock) { maxOf(asked[id] ?: 0L, outdated) > since }

    fun put(new: List<ProgressRecord>) {
        synchronized(lock) {
            for (row in new) {
                asked[row.mediaId] = ++turns
                rows[row.mediaId] = Unsent(rows[row.mediaId]?.let { ShowProgress.keepMarks(it.row, row) } ?: row, serverNow())
            }
            keep()
        }
        send()
    }

    private fun send() {
        synchronized(lock) {
            if (sending || rows.isEmpty()) return
            sending = true
        }
        scope.launch {
            var failures = 0
            while (synchronized(lock) { rows.isNotEmpty().also { if (!it) { sending = false; tell(true) } } }) {
                if (sendOne()) continue
                synchronized(lock) { tell(false) }
                delay(RETRY_MS[minOf(failures++, RETRY_MS.lastIndex)])
            }
        }
    }

    /** One attempt; false: the server cannot be reached now. */
    private suspend fun sendOne(): Boolean {
        if (synchronized(lock) { stale }) {
            val now = users.progress(forceRefresh = true).getOrNull() ?: return false
            synchronized(lock) {
                stale = false
                if (rows.isEmpty()) return true
                for ((id, x) in rows.toList()) {
                    val row = ShowProgress.keptRow(x.row, x.at, now)
                    if (row == null) rows.remove(id) else rows[id] = Unsent(row, x.at)
                }
                keep()
            }
            return true
        }
        val next = synchronized(lock) { rows.values.firstOrNull() } ?: return true
        val error = users.saveProgress(next.row).exceptionOrNull()
        synchronized(lock) {
            if (error == null || (error is ApiError.Http && error.code in REFUSALS)) {
                // Unless a newer one took its place.
                if (rows[next.row.mediaId] === next) {
                    rows.remove(next.row.mediaId)
                    keep()
                }
                return true
            }
            stale = true
            // One the server fails on must not hold up other titles: its show's rows go last, in their order.
            val show = next.row.parsedMeta?.mediaId
            for ((id, x) in rows.toList()) if (x.row.parsedMeta?.mediaId == show) { rows.remove(id); rows[id] = x }
        }
        return false
    }

    private fun tell(stored: Boolean) {
        waiting.forEach { it.complete(stored) }
        waiting.clear()
    }

    private fun keep() { kept?.keep(rows.values.toList().takeLast(MAX_KEPT)) }

    /** True once nothing is left to store; false when the server cannot be reached now. */
    suspend fun stored(): Boolean {
        val answer = CompletableDeferred<Boolean>()
        synchronized(lock) { if (rows.isEmpty()) return true else waiting += answer }
        return answer.await()
    }

    /** Before a card is removed: everything is stored, and no lookup under way brings it back. */
    suspend fun settle(): Boolean = stored().also { synchronized(lock) { outdated = ++turns } }

    /** The app starts for a viewer: what the last run could not store. */
    suspend fun resume() {
        val mine = kept?.load().orEmpty()
        if (mine.isEmpty()) return
        synchronized(lock) {
            for (x in mine) rows[x.row.mediaId] = rows[x.row.mediaId]?.let { Unsent(ShowProgress.keepMarks(x.row, it.row), it.at) } ?: x
            stale = true
        }
        send()
    }

    /** The session ended: nothing is sent any more. What is kept on the device stays. */
    fun forget() = synchronized(lock) { rows.clear() }

    companion object {
        val RETRY_MS = listOf(1_000L, 3_000L, 10_000L, 30_000L)
        /** Rows kept on the device at most, the newest. */
        private const val MAX_KEPT = 50
        /** The server will never take the row. Any other answer, also a gateway's 403 or 404, is an outage. */
        private val REFUSALS = setOf(400, 413, 422)
    }
}
