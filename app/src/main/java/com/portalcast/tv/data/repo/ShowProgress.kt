package com.portalcast.tv.data.repo

import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import java.time.Instant

/**
 * How a show's progress rows are read. The web app's src/utils/showProgress.ts is the same rule; both
 * run shared-cases/finished-episode.json. The rows are written by DefaultProgressReporter:
 *
 * - The file row (`mediaId` = the played file's id) says how far that episode is. Finished, it stays
 *   `completed`.
 * - The show row (`mediaId` = the series' id) says where the viewer is in the show: the episode
 *   playing, or, once that one is finished, the next unwatched one at 0 s ("not started"), or
 *   `completed` when there is none. While the next one could not be looked up it stays at the
 *   finished episode (`meta.ended`), to be looked up later. It alone decides the show's card.
 * - `meta.playbackFileId` is the file, or for a not-started episode the episode's own id: its file
 *   is looked up when it plays. `meta.episodeCardId` is always the episode's own id.
 * - A file with the series' own id shares the show row: `meta.alsoWatched` keeps its mark there.
 */
object ShowProgress {
    /** Up to here nothing counts as started (the resume rule's 2 s). */
    private const val STARTED_SEC = 2.0

    /** [percent]: how far an episode in progress is (0-100), else null. */
    data class EpisodeState(val watched: Boolean, val percent: Double? = null)

    private fun rawId(id: String?): String = id.orEmpty().trim().removePrefix("series_")

    /** A record with its meta parsed once. */
    private class Row(val record: ProgressRecord) {
        val meta: ProgressMeta = record.parsedMeta ?: ProgressMeta()
        val id: String = record.mediaId.trim()
        val own: String = rawId(id)
        val isSeries: Boolean = meta.type == "series" || meta.is_series == 1
        val completed: Boolean = record.completed
        val mirrored: Boolean = !meta.mirrorOf.isNullOrBlank()
        val marked: Boolean = meta.markedWatched == true
        val title: String = meta.title.orEmpty().trim().lowercase()
        val position: Double = record.progress.takeIf { it != 0.0 } ?: meta.currentTime ?: 0.0

        /** When it was last written: the server's clock, the same for every app; else the app's. */
        val at: Long = record.updatedAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }?.takeIf { it > 0 }
            ?: meta.timestamp ?: 0L

        /** The file (or not-started episode) it is about. */
        val pointed: String = listOf(meta.playbackFileId, meta.itemId, meta.id).firstOrNull { !it.isNullOrBlank() }.orEmpty().trim()
        val itemId: String = meta.itemId.orEmpty().trim()
        val episodeIds: List<String> = listOf(pointed, meta.episodeCardId.orEmpty().trim()).filter { it.isNotEmpty() }
        val notStarted: Boolean = !completed && position <= STARTED_SEC
        val ended: Boolean = !completed && meta.ended == true
        val alsoWatched: List<String> = meta.alsoWatched.orEmpty().filter { it.isNotBlank() }

        /**
         * Web apps before this rule finished an episode by writing "play the next one" into the
         * finished file's own row (and one under the next episode's id): `itemId` = finished,
         * `playbackFileId` = next.
         */
        val isHandOver: Boolean = isSeries && notStarted && !meta.playbackFileId.isNullOrBlank() &&
            itemId.isNotEmpty() && pointed != itemId

        val catalogId: String = meta.catalogId.orEmpty().trim().takeIf { it.startsWith("series_") }.orEmpty()

        /** The show's own row, not one of its episodes' (mirrored: the server's copy for another version). */
        val isShowRow: Boolean = isSeries &&
            (mirrored || marked || meta.mediaId.isNullOrBlank() || rawId(meta.mediaId) == own || catalogId == "series_$own")

        /** Every id it gives its show; never empty. */
        val showIds: List<String> = buildList {
            val catalog = rawId(catalogId)
            val named = rawId(meta.mediaId)
            if (catalog.isNotEmpty()) add(catalog)
            if (named.isNotEmpty() && (catalog.isEmpty() || named == own)) add(named)
            if (mirrored || isEmpty()) add(own)
        }
    }

    /** Newest first; at the same moment unfinished before finished, own before mirrored, then list order. */
    private fun newestFirst(rows: List<Row>): List<Row> =
        rows.sortedWith(compareByDescending<Row> { it.at }.thenBy { it.completed }.thenBy { it.mirrored })

    private class HandOver(val row: Row, val key: String, val known: Boolean)

    /** Which show each row belongs to. */
    private class Shows(rows: List<Row>) {
        private val parent = HashMap<String, String>()
        private val titles = HashMap<String, MutableSet<String>>()
        private val titlesOf = HashMap<String, MutableSet<String>>()
        private val episodes = HashMap<String, MutableSet<String>>()

        /** The show's own rows, newest first. */
        val showRows = LinkedHashMap<String, MutableList<Row>>()
        val catalogIds = HashMap<String, String>()
        val handOvers: List<HandOver>

        init {
            val series = rows.filter { it.isSeries && !it.isHandOver }
            for (r in series) {
                for (id in r.showIds) {
                    val root = find(r.showIds.first())
                    val other = find(id)
                    if (other != root) parent[other] = root
                }
            }
            val knownKeys = HashSet<String>()
            for (r in newestFirst(series)) {
                val key = keyOf(r)
                knownKeys.add(key)
                learnTitle(r.title, key)
                for (id in r.episodeIds) learn(episodes, id, key)
                if (r.catalogId.isNotEmpty() && key !in catalogIds) catalogIds[key] = r.catalogId
                if (r.isShowRow) showRows.getOrPut(key) { mutableListOf() }.add(r) else learn(episodes, r.id, key)
            }
            handOvers = newestFirst(rows.filter { it.isHandOver && !it.mirrored }).map { r ->
                val key = showOf(r)
                learnTitle(r.title, key)
                learn(episodes, r.itemId, key)
                learn(episodes, r.pointed, key)
                HandOver(r, key, key in knownKeys)
            }
        }

        fun find(id: String): String {
            var at = id
            var up = parent[at]
            while (up != null) {
                at = up
                up = parent[at]
            }
            return at
        }

        fun keyOf(row: Row): String = find(row.showIds.first())

        private fun learnTitle(title: String, key: String) {
            learn(titles, title, key)
            learn(titlesOf, key, title)
        }

        private fun learn(map: MutableMap<String, MutableSet<String>>, value: String, key: String) {
            if (value.isNotEmpty() && key.isNotEmpty()) map.getOrPut(value) { LinkedHashSet() }.add(key)
        }

        /**
         * A hand-over row does not name its show: it is the one that played the same file, else the one
         * with the same title; never a guess between two (then it is not [HandOver.known]).
         */
        private fun showOf(r: Row): String {
            if (r.catalogId.isNotEmpty()) return find(rawId(r.catalogId))
            val titled = titles[r.title]
            for (id in listOf(r.itemId, r.pointed)) {
                val key = episodes[id]?.singleOrNull() ?: continue
                if (titled?.contains(key) == true || titlesOf[key].isNullOrEmpty()) return key
            }
            return titled?.singleOrNull() ?: "title:${r.title.ifEmpty { r.id }}"
        }
    }

    /** The file (or not-started episode) a row is about. */
    fun pointedId(record: ProgressRecord): String = Row(record).pointed

    /** The row's episode is chosen but not begun. */
    fun isNotStarted(record: ProgressRecord): Boolean = Row(record).notStarted

    /** The show row is at a finished episode: the next one is still to be looked up. */
    fun isEnded(record: ProgressRecord): Boolean = Row(record).ended

    /**
     * The rows as the rule writes them, whichever app wrote them: an older web app's hand-over rows
     * become the finished episode's completed row and a show row at the next episode. A show row whose
     * episode was finished since (the show row could not be written) is `ended`. Everything that reads
     * progress reads these ([UserRepository.progress]); nothing is written back.
     */
    fun currentRows(records: List<ProgressRecord>): List<ProgressRecord> = withEnded(withoutHandOvers(records))

    private fun withEnded(records: List<ProgressRecord>): List<ProgressRecord> {
        val rows = records.map { Row(it) }
        val finished = HashMap<String, Row>()
        for (r in newestFirst(rows).asReversed()) {
            if (!r.completed || !r.isSeries || r.isShowRow) continue
            for (id in r.episodeIds + r.id) finished[id] = r
        }
        if (finished.isEmpty()) return records
        val replaced = HashMap<Row, ProgressRecord>()
        for (own in Shows(rows).showRows.values) {
            val top = own.first()
            if (top.completed || top.ended) continue
            val done = newestFirst(top.episodeIds.mapNotNull { finished[it] }).firstOrNull() ?: continue
            if (done.at <= top.at) continue
            val meta = done.meta.copy(
                title = done.meta.title?.takeIf { it.isNotBlank() } ?: top.meta.title,
                name = done.meta.name?.takeIf { it.isNotBlank() } ?: top.meta.name,
                episodeTitle = done.meta.episodeTitle ?: top.meta.episodeTitle,
                episodeCardId = done.meta.episodeCardId ?: top.meta.episodeCardId,
                seasonId = done.meta.seasonId ?: top.meta.seasonId,
                categoryId = done.meta.categoryId ?: top.meta.categoryId,
                catalogId = done.meta.catalogId ?: top.meta.catalogId,
                screenshot_uri = done.meta.screenshot_uri ?: top.meta.screenshot_uri,
                mediaId = top.meta.mediaId,
                mirrorOf = top.meta.mirrorOf,
                alsoWatched = top.meta.alsoWatched,
                ended = true,
            )
            replaced[top] = top.record.copy(progress = done.record.progress, updatedAt = done.record.updatedAt, meta = meta.toJson())
        }
        return if (replaced.isEmpty()) records else rows.map { replaced[it] ?: it.record }
    }

    private fun withoutHandOvers(records: List<ProgressRecord>): List<ProgressRecord> {
        val rows = records.map { Row(it) }
        if (rows.none { it.isHandOver }) return records
        val shows = Shows(rows)
        val replaced = HashMap<Row, ProgressRecord>()
        val added = mutableListOf<ProgressRecord>()
        val done = HashSet<String>()
        for (h in shows.handOvers) {
            val m = h.row.meta
            val own = shows.showRows[h.key].orEmpty()
            val plain = own.filter { !it.marked }
            val next = h.row.pointed
            val finished = h.row.itemId
            val showId = rawId((plain.firstOrNull { !it.mirrored } ?: plain.firstOrNull())?.id).ifEmpty { h.key }
            val catalogId = if (h.known) shows.catalogIds[h.key] ?: "series_$showId" else null
            if (h.row.id == finished) {
                val meta = ProgressMeta(
                    id = finished, itemId = finished, playbackFileId = finished, mediaId = showId, catalogId = catalogId,
                    type = "series", is_series = 1, title = m.title, name = m.name,
                    seasonId = m.seasonId, categoryId = m.categoryId, timestamp = m.timestamp,
                )
                added += h.row.record.copy(completed = true, meta = meta.toJson())
            }
            if (!done.add(h.key)) continue
            // Only the show's newest says where the viewer is. The show's own row was completed for the
            // same episode right before it; else the show went on since, or was removed.
            if (plain.none { it.completed && it.pointed == finished } || own.first().at > h.row.at) continue
            val pointer = m.copy(
                id = next, itemId = next, playbackFileId = next, episodeCardId = next,
                mediaId = showId, catalogId = catalogId, currentTime = 0.0,
            )
            for (r in plain) {
                replaced[r] = h.row.record.copy(
                    mediaId = r.record.mediaId, progress = 0.0, meta = pointer.copy(mirrorOf = r.meta.mirrorOf).toJson(),
                )
            }
        }
        return rows.filter { !it.isHandOver }.map { replaced[it] ?: it.record } + added
    }

    /** The unfinished show row of each show the viewer is in the middle of. */
    private fun openShows(shows: Shows): Map<String, Row> =
        shows.showRows.mapValues { (_, own) -> own.first() }.filterValues { !it.completed }

    /** Continue Watching: one row per show and per movie, newest activity first. Takes [currentRows]. */
    fun continueRows(records: List<ProgressRecord>): List<ProgressRecord> {
        val rows = records.map { Row(it) }
        val open = openShows(Shows(rows)).values.toHashSet()
        val done = rows.filter { it.completed && !it.isSeries }.mapTo(HashSet()) { it.id }
        val seen = HashSet<String>()
        return newestFirst(rows).filter { isCard(it, open, done, seen) }.map { it.record }
    }

    private fun isCard(r: Row, open: Set<Row>, done: Set<String>, seen: MutableSet<String>): Boolean {
        if (r.isSeries) return r in open
        if (r.completed || r.meta.type == "tv") return false
        val id = listOf(r.meta.id, r.meta.itemId, r.meta.mediaId, r.id).firstOrNull { !it.isNullOrBlank() } ?: return false
        return id !in done && seen.add(id)
    }

    /** Where the viewer is in this show: its row while there is an episode to go on with, else null. */
    fun continueRow(records: List<ProgressRecord>, seriesId: String): ProgressRecord? {
        if (seriesId.isBlank()) return null
        val rows = records.map { Row(it) }
        val shows = Shows(rows)
        return openShows(shows)[shows.find(rawId(seriesId))]?.record
    }

    /** Watched marks and progress, by episode id and by file id. Once finished stays watched. */
    fun episodeStates(records: List<ProgressRecord>): Map<String, EpisodeState> {
        val out = HashMap<String, EpisodeState>()
        for (r in newestFirst(records.map { Row(it) }).asReversed()) {
            val m = r.meta
            if (r.marked || (!r.isSeries && !m.type.isNullOrEmpty()) || r.isHandOver) continue
            for (id in r.alsoWatched) out[id] = EpisodeState(watched = true)
            // A show marked watched before its next episode was begun says nothing about that episode.
            if (r.isShowRow && r.completed && r.position <= STARTED_SEC) continue
            val length = m.duration ?: 0.0
            val percent = m.progressPercent?.takeIf { it > 0 }?.toDouble()
                ?: if (length > 0.0 && r.position > 0.0) r.position / length * 100 else null
            val finished = r.completed || r.ended
            val ids = if (r.isShowRow) r.episodeIds else r.episodeIds + r.id
            for (id in ids.toSet()) {
                out[id] = EpisodeState(
                    watched = finished || m.watched == true || out[id]?.watched == true,
                    percent = if (finished) null else percent,
                )
            }
        }
        return out
    }

    /**
     * Where an episode's file starts, in seconds: its own row, or the show's when that is newer (the
     * file's row is not written while its mark is unknown). 0 = from the start.
     */
    fun savedPosition(records: List<ProgressRecord>, fileId: String): Double {
        val row = newestFirst(records.map { Row(it) }).firstOrNull { r ->
            if (!r.isSeries) r.id == fileId
            else r.pointed == fileId && (r.id == fileId || (r.isShowRow && !r.notStarted && !r.marked))
        }
        return if (row == null || row.completed || row.ended || row.position <= STARTED_SEC) 0.0 else row.position
    }

    /** `meta.alsoWatched` of the show's stored row, which every write of it carries on. */
    fun alsoWatched(records: List<ProgressRecord>, seriesId: String): List<String> =
        records.firstOrNull { it.mediaId == seriesId }?.let { Row(it) }?.takeIf { it.isSeries }?.alsoWatched.orEmpty()

    /**
     * @property remove rows to delete, in this order: the show's own first, for without one no other makes a card.
     * @property write rows to write back finished: they hold a Watched mark.
     */
    data class Removal(val remove: List<String>, val write: List<ProgressRecord>)

    /** What to do with the stored rows when the viewer removes a Continue Watching card (its row's id). */
    fun removalOf(stored: List<ProgressRecord>, cardRowId: String): Removal {
        val card = continueRows(currentRows(stored)).firstOrNull { it.mediaId == cardRowId }?.let { Row(it) }
            ?: return Removal(emptyList(), emptyList())
        val rows = stored.map { Row(it) }
        if (!card.isSeries) {
            // A movie's rows only: a series can have the same id.
            val target = card.meta.id?.takeIf { it.isNotBlank() } ?: cardRowId
            val ids = rows.filter { r ->
                !r.isSeries && (r.id == cardRowId || target in listOf(r.id, r.meta.id, r.meta.itemId, r.meta.mediaId))
            }
            return Removal(ids.map { it.record.mediaId }, emptyList())
        }
        val shows = Shows(rows)
        val key = shows.keyOf(card)
        val handedOver = shows.handOvers.any { it.key == key }
        val inProgress = !card.notStarted && !card.ended
        val own = mutableListOf<String>()
        val files = mutableListOf<String>()
        val write = mutableListOf<ProgressRecord>()
        for (r in rows) {
            if (!r.isSeries || r.isHandOver || r.marked || shows.keyOf(r) != key) continue
            if (r.isShowRow) {
                if (r.completed && !handedOver) continue
                if (r.alsoWatched.isEmpty()) own += r.record.mediaId
                else write += r.record.copy(progress = 0.0, completed = true, meta = r.meta.copy(currentTime = 0.0, ended = null).toJson())
            } else if (inProgress && !r.completed && (r.id == card.pointed || r.pointed == card.pointed)) {
                if (r.meta.watched != true) files += r.record.mediaId
                else write += r.record.copy(
                    progress = r.meta.duration?.takeIf { it > 0 } ?: r.record.progress, completed = true, meta = r.meta.copy(watched = null).toJson(),
                )
            }
        }
        return Removal(own + files, write.map { it.copy(updatedAt = null, backdropPath = null) })
    }
}
