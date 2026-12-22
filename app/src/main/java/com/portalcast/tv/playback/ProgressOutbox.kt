package com.portalcast.tv.playback

import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Rows kept on this device until they are stored: this viewer's (data/repo/UnsentProgress.kt). */
interface KeptProgress {
    suspend fun load(): List<ProgressRecord>
    fun keep(rows: List<ProgressRecord>)
}

/**
 * Progress rows on their way to the server: one at a time, the newest of each id only, so a save
 * never lands after the finish that followed it. A `sure` row (what ends an episode or a movie) is
 * tried until it is stored, also after a restart. The web app's utils/progressWriter.ts does the same.
 */
class ProgressOutbox(
    private val users: UserRepository,
    private val scope: CoroutineScope,
    private val kept: KeptProgress?,
) {
    private class Entry(val row: ProgressRecord, val sure: Boolean)

    private val lock = Any()
    private val rows = LinkedHashMap<String, Entry>()
    /** Kept from the last run, not in [rows] yet. */
    private var held: List<ProgressRecord> = emptyList()
    private var sending = false
    private val waiting = mutableListOf<CompletableDeferred<Boolean>>()
    /** When each row was last asked for: a lookup that took longer is out of date. */
    private val asked = HashMap<String, Long>()
    private var outdated = 0L
    private var turns = 0L

    val turn: Long get() = synchronized(lock) { turns }

    /** True when row [id] was asked for after [since], or a card was removed: what a lookup found is old. */
    fun newerThan(since: Long, id: String): Boolean = synchronized(lock) { maxOf(asked[id] ?: 0L, outdated) > since }

    fun put(new: List<ProgressRecord>, sure: Boolean) {
        synchronized(lock) {
            for (row in new) {
                val old = rows[row.mediaId]
                asked[row.mediaId] = ++turns
                rows[row.mediaId] = Entry(if (old == null) row else ShowProgress.keepMarks(old.row, row), sure || old?.sure == true)
            }
            if (new.any { rows[it.mediaId]?.sure == true }) keep()
            if (sending || rows.isEmpty()) return
            sending = true
        }
        scope.launch { send() }
    }

    private suspend fun send() {
        var failures = 0
        while (true) {
            val next = synchronized(lock) {
                rows.values.firstOrNull() ?: run {
                    sending = false
                    tell(true)
                    null
                }
            } ?: return
            val error = users.saveProgress(next.row).exceptionOrNull()
            if (error != null && next.sure && !refused(error)) {
                synchronized(lock) { tell(false) }
                delay(RETRY_MS[minOf(failures++, RETRY_MS.lastIndex)])
                continue
            }
            failures = 0
            synchronized(lock) {
                // Unless a newer one took its place. A plain save that failed: the next one makes up for it.
                if (rows[next.row.mediaId] === next) {
                    rows.remove(next.row.mediaId)
                    if (next.sure) keep()
                }
            }
        }
    }

    /** The server will never take this row (not an outage). */
    private fun refused(e: Throwable): Boolean = e is ApiError.Forbidden || (e is ApiError.Http && e.code in 400..499 && e.code != 408)

    private fun tell(stored: Boolean) {
        waiting.forEach { it.complete(stored) }
        waiting.clear()
    }

    private fun keep() {
        kept?.keep((held + rows.values.filter { it.sure }.map { it.row }).takeLast(MAX_KEPT))
    }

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
        synchronized(lock) { held = mine }
        var tries = 0
        while (synchronized(lock) { held === mine }) {
            val now = users.progress(forceRefresh = true).getOrNull()
            if (now != null) {
                synchronized(lock) {
                    if (held !== mine) return
                    held = emptyList()
                }
                put(mine.mapNotNull { ShowProgress.keptRow(it, now) }, sure = true)
                synchronized(lock) { keep() }
                return
            }
            delay(RETRY_MS[minOf(tries++, RETRY_MS.lastIndex)])
        }
    }

    /** Signed out: nothing of this viewer is sent any more (what was kept goes with the app's other files). */
    fun forget() = synchronized(lock) {
        rows.clear()
        held = emptyList()
    }

    companion object {
        val RETRY_MS = listOf(1_000L, 3_000L, 10_000L, 30_000L)
        /** Rows kept on the device at most, the newest. */
        private const val MAX_KEPT = 50
    }
}
