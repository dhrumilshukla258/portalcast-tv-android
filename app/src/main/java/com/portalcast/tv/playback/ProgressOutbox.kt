package com.portalcast.tv.playback

import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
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
 * restart; what another device wrote meanwhile wins. A show the server fails
 * on waits alone. The web app's utils/progressWriter.ts does the same.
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
    private val waiting = mutableListOf<Pair<String, CompletableDeferred<Boolean>>>()
    /** Until the next try: the shows the server failed on, and whether it could not be read at all. */
    private val failed = HashSet<String>()
    private var offline = false
    private var failures = 0
    private var retrying = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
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
            if (rows.isEmpty()) return
            if (sending) { wake.trySend(Unit); return }
            sending = true
        }
        scope.launch {
            while (true) {
                val next = synchronized(lock) {
                    if (rows.isEmpty()) {
                        sending = false
                        failures = 0
                        again()
                        tell()
                        return@launch
                    }
                    if (offline) null else rows.values.firstOrNull { showOf(it) !in failed }
                }
                if (next != null) {
                    sendOne(next)
                    synchronized(lock) { tell() }
                } else {
                    tryLater()
                    wake.receive()
                }
            }
        }
    }

    private fun tryLater() {
        val wait = synchronized(lock) {
            if (retrying) return
            retrying = true
            RETRY_MS[minOf(failures++, RETRY_MS.lastIndex)]
        }
        scope.launch {
            delay(wait)
            synchronized(lock) {
                retrying = false
                again()
            }
            wake.trySend(Unit)
        }
    }

    private fun again() {
        failed.clear()
        offline = false
    }

    private suspend fun sendOne(next: Unsent) {
        if (synchronized(lock) { stale }) {
            val now = users.progress(forceRefresh = true).getOrNull()
            synchronized(lock) {
                offline = now == null
                if (now == null) return
                stale = false
                if (rows.isEmpty()) return
                for ((id, x) in rows.toList()) {
                    val row = ShowProgress.keptRow(x.row, x.at, now)
                    if (row == null) rows.remove(id) else rows[id] = Unsent(row, x.at)
                }
                keep()
            }
            return
        }
        val error = users.saveProgress(next.row).exceptionOrNull()
        synchronized(lock) {
            if (error == null || (error is ApiError.Http && error.code in REFUSALS)) {
                // Unless a newer one took its place.
                if (rows[next.row.mediaId] === next) {
                    rows.remove(next.row.mediaId)
                    keep()
                }
                return
            }
            stale = true
            failed += showOf(next)
        }
    }

    /** Rows of one show (a movie is its own) are stored in order. */
    private fun showOf(x: Unsent): String = x.row.parsedMeta?.mediaId?.takeIf { it.isNotBlank() } ?: x.row.mediaId

    private fun isUnsent(show: String) = rows.values.any { showOf(it) == show }

    /** Those whose show is stored, or cannot be now. */
    private fun tell() {
        waiting.removeAll { (show, answer) ->
            when {
                !isUnsent(show) -> answer.complete(true)
                offline || show in failed -> answer.complete(false)
                else -> return@removeAll false
            }
            true
        }
    }

    private fun keep() { kept?.keep(rows.values.toList().takeLast(MAX_KEPT)) }

    /** True once nothing of this show (or of the title with this row) is left to store; false when that fails now. */
    suspend fun stored(id: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        synchronized(lock) {
            val show = rows[id]?.let { showOf(it) } ?: id
            if (!isUnsent(show)) return true
            waiting += show to answer
        }
        return answer.await()
    }

    /** Before the card with this row is removed: its title is stored, and no lookup under way brings it back. */
    suspend fun settle(cardRowId: String): Boolean = stored(cardRowId).also { synchronized(lock) { outdated = ++turns } }

    /** The app starts for a viewer: what the last run could not store. */
    suspend fun resume() {
        // Another viewer's.
        synchronized(lock) {
            rows.clear()
            again()
        }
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
