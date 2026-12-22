package com.portalcast.tv.playback

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.Paged
import com.portalcast.tv.ui.series.EpisodeInfo
import com.portalcast.tv.ui.series.SeasonIds

/**
 * The episode a show goes on with once one is finished: the next one not watched yet, in its season,
 * else in the seasons after it (Specials never follow a season). The web app's findNextEpisode
 * (src/utils/showProgress.ts); cases in shared-cases/finished-episode.json.
 */
sealed interface NextEpisode {
    data class Found(val episode: MediaItem, val seasonId: String) : NextEpisode

    /** That was the last one. */
    object None : NextEpisode

    /**
     * It cannot be told: a list did not load, the episode is not in its season's list, or finding out
     * takes more than [MAX_REQUESTS] lists.
     */
    object Unknown : NextEpisode

    companion object {
        /** How many later seasons are looked through for an unwatched episode. */
        private const val MAX_SEASONS_AHEAD = 5

        /** How many lists one lookup may ask for. */
        const val MAX_REQUESTS = 20

        /**
         * Lists are read a page at a time, only as far as needed.
         *
         * @param episodeTitle finds the finished episode when its row only names a file.
         * @param loaded the season's episodes at hand, perhaps only some.
         * @param seasons the show's seasons, [page] a page of a season's list; null when it did not load.
         */
        suspend fun find(
            episodeId: String,
            episodeTitle: String?,
            seasonId: String,
            loaded: List<MediaItem>,
            watched: (String) -> Boolean,
            seasons: suspend () -> List<MediaItem>?,
            page: suspend (seasonId: String, page: Int) -> Paged<MediaItem>?,
        ): NextEpisode {
            idIn(loaded, episodeId, episodeTitle)?.let { firstUnwatched(loaded, it, watched) }?.let { return Found(it, seasonId) }
            if (seasonId.isBlank()) return Unknown
            var left = MAX_REQUESTS

            /** The season's first unwatched episode ([after]: after the finished one), or [None]. */
            suspend fun search(season: String, after: Boolean): NextEpisode {
                var all = emptyList<MediaItem>()
                val seen = HashSet<String>()
                var n = 1
                while (left > 0) {
                    left--
                    val got = page(season, n++) ?: return Unknown
                    val fresh = got.data.filter { seen.add(it.id) }
                    all = all + fresh
                    val total = got.totalItems ?: 0
                    val whole = fresh.isEmpty() || (total > 0 && all.size >= total)
                    val at = if (after) idIn(all, episodeId, episodeTitle) else null
                    if (after && at == null) {
                        if (whole) return Unknown
                        continue
                    }
                    val found = firstUnwatched(all, at, watched)
                    if (found != null && (after || whole || beginsAtFirst(all))) return Found(found, season)
                    // Newest first, everything after the finished one was listed before it.
                    if (found == null && (whole || (after && listedNewestFirst(all)))) return None
                }
                return Unknown
            }

            val following = search(seasonId, after = true)
            if (following !is None) return following
            if (left-- <= 0) return Unknown
            val numbered = (seasons() ?: return Unknown).mapIndexed { i, season -> season to EpisodeInfo.seasonNumber(season, i) }
            val current = SeasonIds.find(numbered, seasonId) { it.first.id } ?: return Unknown
            val later = numbered.filter { it.second > current.second }.sortedBy { it.second }.take(MAX_SEASONS_AHEAD)
            for ((season, _) in later) {
                val first = search(season.id, after = false)
                if (first !is None) return first
            }
            return None
        }

        /** The first episode after [afterId] (of all when null) the viewer has not watched. */
        private fun firstUnwatched(episodes: List<MediaItem>, afterId: String?, watched: (String) -> Boolean): MediaItem? {
            val ordered = EpisodeInfo.sortEpisodes(episodes)
            val from = if (afterId == null) 0 else ordered.indexOfFirst { it.id == afterId } + 1
            if (afterId != null && from == 0) return null
            return ordered.drop(from).firstOrNull { !watched(it.id) }
        }

        private fun listedNewestFirst(list: List<MediaItem>): Boolean =
            list.size > 1 && EpisodeInfo.number(list.first(), 0) > EpisodeInfo.number(list.last(), list.size - 1)

        /** The list holds the season's beginning: episode 1, and what follows it. */
        private fun beginsAtFirst(list: List<MediaItem>): Boolean =
            list.isNotEmpty() && !listedNewestFirst(list) && EpisodeInfo.number(EpisodeInfo.sortEpisodes(list).first(), 0) == 1

        /** The finished episode's id in a list: its own, else by its title. */
        private fun idIn(list: List<MediaItem>, episodeId: String, title: String?): String? {
            if (list.any { it.id == episodeId }) return episodeId
            val wanted = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return list.filter { it.displayTitle.trim().equals(wanted, ignoreCase = true) }.singleOrNull()?.id
        }
    }
}
