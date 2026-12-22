package com.portalcast.tv.playback

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.repo.SeriesRepository
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.data.store.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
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
 * - one write at a time, in the order asked for, so a save never lands after the finish that
 *   followed it (the web app's utils/progressWriter.ts does the same);
 * - [resumePositionMs] = saved progress when > 2 s and not completed;
 * - never anything for live TV.
 *
 * [onProgress] is called from the player's 1 s ticker, so it must not suspend; the
 * actual PUT runs on [scope]. Only one save is in flight at a time.
 */
class DefaultProgressReporter(
    private val users: UserRepository,
    private val hasSession: () -> Boolean,
    private val scope: CoroutineScope,
    /** For what follows an episode when the session's siblings do not say. */
    private val series: SeriesRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ProgressReporter {

    constructor(users: UserRepository, sessionStore: SessionStore, series: SeriesRepository) : this(
        users = users,
        hasSession = { sessionStore.session.value != null },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        series = series,
    )

    private val lock = Any()
    private var activeKey: String? = null
    private var lastSaveAt: Long = 0L
    /** Position of the last save: a paused player (same position) is not saved again. */
    private var lastSavedPositionMs: Long = -1L
    @Volatile private var saving = false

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
            if (!isSavable(positionMs, durationMs) || saving) return
            // Paused (or barely moved): nothing new to tell the server.
            if (lastSavedPositionMs >= 0 && kotlin.math.abs(positionMs - lastSavedPositionMs) < MIN_MOVE_MS) {
                lastSaveAt = now
                return
            }
            lastSaveAt = now
            lastSavedPositionMs = positionMs
        }
        val turn = turns.incrementAndGet()
        saving = true
        scope.launch {
            try {
                save(session, positionMs, durationMs, turn)
            } finally {
                saving = false
            }
        }
    }

    override suspend fun flush(session: PlaybackSession, positionMs: Long, durationMs: Long) {
        if (session is PlaybackSession.Live) return
        synchronized(lock) {
            activeKey = sessionKey(session)
            lastSaveAt = clock()
        }
        if (!isSavable(positionMs, durationMs)) return
        save(session, positionMs, durationMs, turns.incrementAndGet())
    }

    /** Writes go one at a time ([Mutex] is first come, first served). */
    private val writing = Mutex()
    private val turns = AtomicLong()
    /** The last finish and its turn: a save asked for before it that gets here later is dropped. */
    private var finished: Pair<String, Long>? = null

    /** Null: the rows could not be read. */
    private suspend fun readRows(): List<ProgressRecord>? {
        users.progress().getOrNull()?.let { return it }
        delay(READ_RETRY_MS)
        return users.progress().getOrNull()
    }

    /** False: it was not stored, after every retry. */
    private suspend fun writeSurely(record: ProgressRecord): Boolean {
        for (wait in WRITE_RETRY_MS) {
            if (users.saveProgress(record).isSuccess) return true
            delay(wait)
        }
        return users.saveProgress(record).isSuccess
    }

    override suspend fun markCompleted(session: PlaybackSession, durationMs: Long): Boolean {
        if (session is PlaybackSession.Live || !hasSession()) return true
        val durationSec = durationMs.coerceAtLeast(0L) / 1000.0
        val meta = buildMeta(session, positionMs = durationMs, durationMs = durationMs) ?: return true
        val turn = turns.incrementAndGet()
        // Not cut off half-way when the player closes right after the end.
        return withContext(NonCancellable) {
            writing.withLock {
                finished = sessionKey(session) to turn
                if (session is PlaybackSession.Episode) finishEpisode(session, meta, durationSec)
                else rowIds(session).map { writeSurely(ProgressRecord(mediaId = it, progress = durationSec, completed = true, meta = meta.toJson())) }.all { it }
            }
        }
    }

    private suspend fun finishEpisode(session: PlaybackSession.Episode, meta: ProgressMeta, durationSec: Double): Boolean {
        val ownRow = session.fileId != session.series.id
        // First, and nothing else without it.
        if (ownRow && !writeSurely(ProgressRecord(mediaId = session.fileId, progress = durationSec, completed = true, meta = meta.toJson()))) return false
        val rows = readRows()
        val next = nextAfter(meta, session.series.id, rows, session.siblings, session.category ?: session.series.categoryId)
        val stored = writeSurely(showRowAfter(meta, session.series.id, durationSec, next, rows))
        return ownRow || stored
    }

    override suspend fun lookUpNext(seriesId: String, loaded: List<MediaItem>): NextLookup {
        if (!hasSession()) return NextLookup.Unknown
        return withContext(NonCancellable) {
            writing.withLock {
                val rows = readRows() ?: return@withLock NextLookup.Unknown
                val row = ShowProgress.continueRow(rows, seriesId) ?: return@withLock NextLookup.Finished
                val meta = row.parsedMeta
                if (meta == null || !ShowProgress.isEnded(row)) return@withLock NextLookup.Next(row)
                val show = meta.mediaId?.takeIf { it.isNotBlank() } ?: row.mediaId
                val next = nextAfter(meta, show, rows, loaded, meta.categoryId)
                if (next is NextEpisode.Unknown) return@withLock NextLookup.Unknown
                val ended = meta.copy(ended = null, watched = null, mirrorOf = null)
                val showRow = showRowAfter(ended, show, meta.duration?.takeIf { it > 0 } ?: row.progress, next, rows)
                writeSurely(showRow)
                if (next is NextEpisode.Found) NextLookup.Next(showRow) else NextLookup.Finished
            }
        }
    }

    /** What follows the finished episode [meta] is about. */
    private suspend fun nextAfter(meta: ProgressMeta, seriesId: String, rows: List<ProgressRecord>?, loaded: List<MediaItem>, category: String?): NextEpisode {
        // Without the rows a watched episode could be taken for the next one.
        val states = ShowProgress.episodeStates(rows ?: return NextEpisode.Unknown)
        return NextEpisode.find(
            episodeId = listOf(meta.episodeCardId, meta.playbackFileId, meta.id).firstOrNull { !it.isNullOrBlank() }.orEmpty(),
            episodeTitle = meta.episodeTitle,
            seasonId = meta.seasonId.orEmpty(),
            loaded = loaded,
            watched = { states[it]?.watched == true },
            seasons = { series?.seasons(seriesId, category)?.getOrNull() },
            page = { season, page -> series?.episodes(seriesId, season, page, category)?.getOrNull() },
        )
    }

    /**
     * The series row after an episode was finished: at the next one, not started; completed after the
     * last; at the finished one (`ended`) when the next could not be looked up.
     */
    private fun showRowAfter(meta: ProgressMeta, seriesId: String, durationSec: Double, next: NextEpisode, rows: List<ProgressRecord>?): ProgressRecord {
        val own = if (meta.playbackFileId == seriesId) listOfNotNull(meta.playbackFileId, meta.episodeCardId) else emptyList()
        val also = (ShowProgress.alsoWatched(rows.orEmpty(), seriesId) + own).distinct().ifEmpty { null }
        val atEnd = meta.copy(alsoWatched = also)
        return when (next) {
            is NextEpisode.Found -> ProgressRecord(mediaId = seriesId, progress = 0.0, completed = false, meta = notStarted(atEnd, next).toJson())
            is NextEpisode.None -> ProgressRecord(mediaId = seriesId, progress = durationSec, completed = true, meta = atEnd.toJson())
            is NextEpisode.Unknown -> ProgressRecord(mediaId = seriesId, progress = durationSec, completed = false, meta = atEnd.copy(ended = true).toJson())
        }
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

    override suspend fun resumePositionMs(session: PlaybackSession): Long? {
        val wanted = resumeRowId(session) ?: return null
        val rows = readRows() ?: return null
        if (session is PlaybackSession.Episode) return ShowProgress.savedPosition(rows, wanted).takeIf { it > 0 }?.let { (it * 1000).toLong() }
        val row = com.portalcast.tv.ui.components.ProgressRows.movieRow(rows, wanted) ?: return null
        if (row.mediaId != wanted) legacyRows[wanted] = row.mediaId
        if (row.completed || row.progress <= RESUME_MIN_SEC) return null
        return (row.progress * 1000).toLong()
    }

    private suspend fun save(session: PlaybackSession, positionMs: Long, durationMs: Long, turn: Long) {
        if (!hasSession()) return
        val meta = buildMeta(session, positionMs, durationMs) ?: return
        val progressSec = positionMs / 1000.0
        fun row(id: String, meta: ProgressMeta) = ProgressRecord(mediaId = id, progress = progressSec, completed = false, meta = meta.toJson())
        withContext(NonCancellable) {
            writing.withLock<Unit> {
                val last = finished
                if (last != null && last.first == sessionKey(session) && turn < last.second) return@withLock
                if (session !is PlaybackSession.Episode) {
                    for (id in rowIds(session)) users.saveProgress(row(id, meta))
                    return@withLock
                }
                val show = session.series.id
                val rows = readRows()
                if (rows == null) {
                    // The file's row may hold a mark nobody knows of now: only the series row is written.
                    if (session.fileId != show) users.saveProgress(row(show, meta))
                    return@withLock
                }
                // Finished before: it says so while it is watched again.
                val watched = ShowProgress.episodeStates(rows)[session.fileId]?.watched == true
                val marked = if (watched) meta.copy(watched = true) else meta
                if (session.fileId != show) users.saveProgress(row(session.fileId, marked))
                users.saveProgress(row(show, marked.copy(alsoWatched = ShowProgress.alsoWatched(rows, show).ifEmpty { null })))
            }
        }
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

    private fun rowIds(session: PlaybackSession): List<String> = when (session) {
        is PlaybackSession.Live -> emptyList()
        is PlaybackSession.Movie -> listOfNotNull(session.item.id, legacyRows[session.item.id]).distinct()
        is PlaybackSession.Episode -> listOf(session.fileId, session.series.id).distinct()
    }

    /** The webui restores from the row keyed by `itemId || mediaId`: the file row for episodes, the movie row for movies. */
    private fun resumeRowId(session: PlaybackSession): String? = when (session) {
        is PlaybackSession.Live -> null
        is PlaybackSession.Movie -> session.item.id
        is PlaybackSession.Episode -> session.fileId
    }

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
        private const val READ_RETRY_MS = 1_000L
        private val WRITE_RETRY_MS = listOf(1_000L, 3_000L, 10_000L)

        /** Contract §6.2 skip rules: `currentTime <= 2`, no duration, or ≥ 90 %. */
        fun isSavable(positionMs: Long, durationMs: Long): Boolean {
            if (durationMs <= 0L) return false
            if (positionMs <= RESUME_MIN_SEC * 1000) return false
            return positionMs.toDouble() / durationMs < COMPLETION_FRACTION
        }
    }
}
