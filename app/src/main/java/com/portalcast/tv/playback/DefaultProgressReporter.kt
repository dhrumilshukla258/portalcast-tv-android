package com.portalcast.tv.playback

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.ServerClock
import com.portalcast.tv.data.repo.SeriesRepository
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.data.store.SessionStore
import com.portalcast.tv.ui.components.ProgressRows
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * [ProgressReporter] implementing contract §6.2, shaped like the webui's
 * `useProgressTracking.ts` so Continue Watching lines up across devices:
 *
 * - at most one save every [SAVE_INTERVAL_MS] while playing, plus one on [flush];
 * - skipped when position ≤ 2 s, no duration, or ≥ 90 %;
 * - movies: one row keyed by the movie id; episodes: two rows (episode file id and
 *   series id) with identical `meta`;
 * - [markCompleted] writes `completed = true, progress = duration`; for an episode under its file's
 *   id, and the series row then points at the next one, not started ([NextEpisode]), or is
 *   completed after the last. How the rows are read: [ShowProgress];
 * - how rows get to the server: [ProgressOutbox];
 * - [resumePositionMs] = saved progress when > 2 s and not completed, read once per playback; nothing is
 *   saved until it is known, and one that came too late is kept until playback has passed it;
 * - never anything for live TV.
 *
 * [onProgress] is called from the player's 1 s ticker, so it must not suspend: rows go to the outbox.
 */
class DefaultProgressReporter(
    private val users: UserRepository,
    private val hasSession: () -> Boolean,
    private val scope: CoroutineScope,
    /** For what follows an episode when the session's siblings do not say. */
    private val series: SeriesRepository? = null,
    kept: KeptProgress? = null,
    /** The server's time, when it can differ from [clock]. */
    serverNow: (() -> Long)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ProgressReporter {

    constructor(users: UserRepository, sessionStore: SessionStore, series: SeriesRepository, kept: KeptProgress) : this(
        users = users,
        hasSession = { sessionStore.session.value != null },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        series = series,
        kept = kept,
        serverNow = ServerClock::now,
    )

    val outbox = ProgressOutbox(users, scope, kept, serverNow ?: clock)

    private val lock = Any()
    private var activeKey: String? = null
    private var lastSaveAt: Long = 0L
    /** Position of the last save: a paused player (same position) is not saved again. */
    private var lastSavedPositionMs: Long = -1L

    private class Playback(
        val key: String,
        /** Its saved position is known, or the viewer chose one: it may be saved. */
        var known: Boolean,
    ) {
        /** What was known when it started: the marks to send along (servers before 2026-12-22 drop them). */
        var rows: List<ProgressRecord> = emptyList()
        var started = known
        /** A saved position that came too late to start from: kept until playback has passed it. */
        var place = 0.0
        val position = CompletableDeferred<Double>()
    }

    @Volatile private var playback: Playback? = null

    private fun start(session: PlaybackSession, chosen: Boolean): Playback {
        val p = Playback(sessionKey(session), known = chosen)
        playback = p
        scope.launch {
            var tries = 0
            while (playback === p) {
                val rows = users.progress().getOrNull()
                if (rows != null) {
                    synchronized(lock) {
                        val saved = savedPosition(session, rows)
                        if (p.started && !chosen) p.place = saved
                        p.rows = rows
                        p.known = true
                        p.position.complete(saved)
                    }
                    return@launch
                }
                delay(ProgressOutbox.RETRY_MS[minOf(tries++, ProgressOutbox.RETRY_MS.lastIndex)])
            }
        }
        return p
    }

    /** [session]'s playback; null when another one runs. One that nobody announced starts here. */
    private fun current(session: PlaybackSession): Playback? {
        val p = playback ?: return start(session, chosen = true)
        return p.takeIf { it.key == sessionKey(session) }
    }

    override fun positionChosen(session: PlaybackSession) {
        if (session !is PlaybackSession.Live && hasSession()) start(session, chosen = true)
    }

    override suspend fun resumePositionMs(session: PlaybackSession): Long? {
        if (session is PlaybackSession.Live) return null
        val p = start(session, chosen = false)
        withTimeoutOrNull(START_WAIT_MS) { p.position.await() }
        val saved = synchronized(lock) {
            p.started = true
            if (p.known) p.position else null
        }?.await() ?: return null
        return (saved * 1000).toLong().takeIf { it > 0 }
    }

    override fun onProgress(session: PlaybackSession, positionMs: Long, durationMs: Long) {
        if (session is PlaybackSession.Live) return
        val now = clock()
        synchronized(lock) {
            val key = sessionKey(session)
            if (key != activeKey) {
                // New title: the 30 s clock starts now (the webui's interval fires 30 s after mount).
                activeKey = key
                lastSaveAt = now
                lastSavedPositionMs = -1L
                return
            }
            if (now - lastSaveAt < SAVE_INTERVAL_MS) return
            if (!isSavable(positionMs, durationMs)) return
            // Paused (or barely moved): nothing new to tell the server.
            if (lastSavedPositionMs >= 0 && kotlin.math.abs(positionMs - lastSavedPositionMs) < MIN_MOVE_MS) {
                lastSaveAt = now
                return
            }
            lastSaveAt = now
            lastSavedPositionMs = positionMs
        }
        save(session, positionMs, durationMs)
    }

    override suspend fun flush(session: PlaybackSession, positionMs: Long, durationMs: Long) {
        // Late, for a playback that another one followed: that one's place and pace stay as they are.
        if (session is PlaybackSession.Live || !hasSession() || current(session) == null) return
        synchronized(lock) {
            activeKey = sessionKey(session)
            lastSaveAt = clock()
        }
        if (!isSavable(positionMs, durationMs)) return
        save(session, positionMs, durationMs)
        outbox.stored(titleId(session))
    }

    override suspend fun markCompleted(session: PlaybackSession, durationMs: Long) {
        if (session is PlaybackSession.Live || !hasSession()) return
        val durationSec = durationMs.coerceAtLeast(0L) / 1000.0
        val meta = buildMeta(session, positionMs = durationMs, durationMs = durationMs) ?: return
        fun row(id: String, completed: Boolean, meta: ProgressMeta) = ProgressRecord(mediaId = id, progress = durationSec, completed = completed, meta = meta.toJson())
        if (session !is PlaybackSession.Episode) {
            outbox.put(rowIds(session).map { row(it, true, meta) })
            outbox.stored(titleId(session))
            return
        }
        // The file's row (none when it has the series' id), then the series row, at the finished
        // episode until the next one is looked up.
        val show = session.series.id
        val own = session.fileId == show
        val also = ShowProgress.alsoWatched(current(session)?.rows.orEmpty(), show) + if (own) listOf(session.fileId, session.episode.id) else emptyList()
        val ended = row(show, false, meta.copy(ended = true, alsoWatched = also.distinct().ifEmpty { null }))
        outbox.put(if (own) listOf(ended) else listOf(row(session.fileId, true, meta), ended))
        val since = outbox.turn
        // On the reporter's scope: the player may close now. However long storing it takes; the show
        // stays at this episode until then.
        scope.launch {
            while (!outbox.stored(show)) Unit
            if (!outbox.newerThan(since, show)) lookUp(show, session.siblings, session.category ?: session.series.categoryId)
        }.join()
    }

    override suspend fun lookUpNext(seriesId: String, loaded: List<MediaItem>): NextLookup =
        if (hasSession()) lookUp(seriesId, loaded, null) else NextLookup.Unknown

    private suspend fun lookUp(seriesId: String, loaded: List<MediaItem>, category: String?): NextLookup {
        val since = outbox.turn
        val rows = (if (outbox.stored(seriesId)) users.progress().getOrNull() else null) ?: return NextLookup.Unknown
        playback?.rows = rows
        val row = ShowProgress.continueRow(rows, seriesId) ?: return NextLookup.Finished
        val meta = row.parsedMeta
        if (meta == null || !ShowProgress.isEnded(row)) return NextLookup.Next(row)
        val show = meta.mediaId?.takeIf { it.isNotBlank() } ?: row.mediaId
        val states = ShowProgress.episodeStates(rows)
        val from = category ?: meta.categoryId
        val next = NextEpisode.find(
            episodeId = listOf(meta.episodeCardId, meta.playbackFileId, meta.id).firstOrNull { !it.isNullOrBlank() }.orEmpty(),
            episodeTitle = meta.episodeTitle,
            seasonId = meta.seasonId.orEmpty(),
            loaded = loaded,
            watched = { states[it]?.watched == true },
            seasons = { series?.seasons(show, from)?.getOrNull() },
            page = { season, page -> series?.episodes(show, season, page, from)?.getOrNull() },
        )
        // Something else of this show was saved meanwhile: that is newer.
        if (next is NextEpisode.Unknown || outbox.newerThan(since, show)) return NextLookup.Unknown
        val done = meta.copy(ended = null, watched = null, mirrorOf = null)
        val showRow = if (next is NextEpisode.Found) ProgressRecord(mediaId = show, progress = 0.0, completed = false, meta = notStarted(done, next).toJson())
        else ProgressRecord(mediaId = show, progress = meta.duration?.takeIf { it > 0 } ?: row.progress, completed = true, meta = done.toJson())
        outbox.put(listOf(showRow))
        return if (next is NextEpisode.Found) NextLookup.Next(showRow) else NextLookup.Finished
    }

    /** The series row's meta at the next episode, not started. */
    private fun notStarted(meta: ProgressMeta, next: NextEpisode.Found): ProgressMeta = meta.copy(
        id = next.episode.id,
        playbackFileId = next.episode.id,
        itemId = next.episode.id,
        episodeCardId = next.episode.id,
        seasonId = next.seasonId,
        currentTime = 0.0,
        duration = 0.0,
        progressPercent = 0,
        timestamp = clock(),
        episodeTitle = titleOf(next.episode),
        series_number = next.episode.seriesNumber,
    )

    private fun titleOf(episode: MediaItem): String =
        episode.displayTitle.ifBlank { episode.episodeNum?.let { "Episode $it" } ?: "" }

    /** A movie's older row under another id (its file's), kept in step: movie id -> row id. */
    private val legacyRows = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun savedPosition(session: PlaybackSession, rows: List<ProgressRecord>): Double {
        if (session is PlaybackSession.Episode) return ShowProgress.savedPosition(rows, session.fileId)
        val movie = (session as? PlaybackSession.Movie)?.item?.id ?: return 0.0
        val row = ProgressRows.movieRow(rows, movie) ?: return 0.0
        if (row.mediaId != movie) legacyRows[movie] = row.mediaId
        return (ProgressRows.resumableMs(row) ?: 0L) / 1000.0
    }

    private fun save(session: PlaybackSession, positionMs: Long, durationMs: Long) {
        if (!hasSession()) return
        val meta = buildMeta(session, positionMs, durationMs) ?: return
        val progressSec = positionMs / 1000.0
        fun row(id: String, meta: ProgressMeta) = ProgressRecord(mediaId = id, progress = progressSec, completed = false, meta = meta.toJson())
        val p = current(session) ?: return
        val known = synchronized(lock) {
            if (!p.known || progressSec < p.place) return
            p.place = 0.0
            p.rows
        }
        if (session !is PlaybackSession.Episode) return outbox.put(rowIds(session).map { row(it, meta) })
        val show = row(session.series.id, meta.copy(alsoWatched = ShowProgress.alsoWatched(known, session.series.id).ifEmpty { null }))
        // Finished before: it says so while it is watched again.
        val watched = ShowProgress.episodeStates(known)[session.fileId]?.watched == true
        val file = row(session.fileId, if (watched) meta.copy(watched = true) else meta)
        outbox.put(if (session.fileId == session.series.id) listOf(show) else listOf(file, show))
    }

    /**
     * Mirrors the webui's `progressData`: for movies every id is the movie id; for
     * episodes `id`/`playbackFileId`/`itemId` are the episode file id, `episodeCardId`
     * the episode's own and `mediaId` the series id. A blank title is never written (it renders as "??" on the web).
     */
    private fun buildMeta(session: PlaybackSession, positionMs: Long, durationMs: Long): ProgressMeta? {
        val currentSec = positionMs.coerceAtLeast(0L) / 1000.0
        val durationSec = durationMs.coerceAtLeast(0L) / 1000.0
        val percent = if (durationMs > 0) ((positionMs.toDouble() / durationMs) * 100).roundToInt().coerceIn(0, 100) else 0
        return when (session) {
            is PlaybackSession.Live -> null
            is PlaybackSession.Movie -> {
                val title = session.item.displayTitle.takeIf { it.isNotBlank() } ?: return null
                ProgressMeta(
                    id = session.item.id,
                    playbackFileId = session.fileId,
                    mediaId = session.item.id,
                    itemId = session.item.id,
                    seasonId = null,
                    categoryId = session.category ?: session.item.categoryId,
                    type = "movie",
                    title = title,
                    currentTime = currentSec,
                    duration = durationSec,
                    progressPercent = percent,
                    timestamp = clock(),
                    name = title,
                    episodeTitle = title,
                    screenshot_uri = session.item.screenshotUri ?: "",
                    is_series = 0,
                    cmd = null,
                    series_number = null,
                    catalogId = session.item.catalogId ?: "movie_${session.item.rawId}",
                )
            }
            is PlaybackSession.Episode -> {
                val title = session.series.displayTitle.takeIf { it.isNotBlank() } ?: return null
                val episodeTitle = titleOf(session.episode)
                ProgressMeta(
                    id = session.fileId,
                    playbackFileId = session.fileId,
                    mediaId = session.series.id,
                    itemId = session.fileId,
                    episodeCardId = session.episode.id.ifBlank { session.fileId },
                    seasonId = session.seasonId,
                    categoryId = session.category ?: session.series.categoryId,
                    type = "series",
                    title = title,
                    currentTime = currentSec,
                    duration = durationSec,
                    progressPercent = percent,
                    timestamp = clock(),
                    name = title,
                    episodeTitle = episodeTitle,
                    screenshot_uri = session.series.screenshotUri ?: session.episode.screenshotUri ?: "",
                    is_series = 1,
                    cmd = null,
                    series_number = session.episode.seriesNumber,
                    catalogId = session.series.catalogId ?: "series_${session.series.rawId}",
                )
            }
        }
    }

    /** What its rows are about (`meta.mediaId`). */
    private fun titleId(session: PlaybackSession): String = when (session) {
        is PlaybackSession.Live -> session.channel.id
        is PlaybackSession.Movie -> session.item.id
        is PlaybackSession.Episode -> session.series.id
    }

    /** A movie's rows: its own, and an older one under its file's id. */
    private fun rowIds(session: PlaybackSession): List<String> =
        (session as? PlaybackSession.Movie)?.item?.id?.let { listOfNotNull(it, legacyRows[it]).distinct() }.orEmpty()

    private fun sessionKey(session: PlaybackSession): String = when (session) {
        is PlaybackSession.Live -> "live:${session.channel.id}"
        is PlaybackSession.Movie -> "movie:${session.item.id}:${session.fileId}"
        is PlaybackSession.Episode -> "episode:${session.fileId}"
    }

    companion object {
        const val SAVE_INTERVAL_MS = 30_000L
        const val MIN_MOVE_MS = 5_000L
        const val COMPLETION_FRACTION = 0.9
        const val RESUME_MIN_SEC = 2.0
        /** Playback waits this long for the saved position, then starts without it. */
        private const val START_WAIT_MS = 5_000L

        /** Contract §6.2 skip rules: `currentTime <= 2`, no duration, or ≥ 90 %. */
        fun isSavable(positionMs: Long, durationMs: Long): Boolean {
            if (durationMs <= 0L) return false
            if (positionMs <= RESUME_MIN_SEC * 1000) return false
            return positionMs.toDouble() / durationMs < COMPLETION_FRACTION
        }
    }
}
