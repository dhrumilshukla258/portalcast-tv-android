package com.portalcast.tv.playback

import com.portalcast.tv.data.model.MediaItem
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

    /** It cannot be told: a list did not load, or the episode is not in its season's list. */
    object Unknown : NextEpisode

    companion object {
        /** How many later seasons are looked through for an unwatched episode. */
        private const val MAX_SEASONS_AHEAD = 5

        /**
         * @param loaded the season's episodes at hand, perhaps only some.
         * @param seasons the show's seasons, [episodes] a season's whole list; null when it did not load.
         */
        suspend fun find(
            episodeId: String,
            seasonId: String,
            loaded: List<MediaItem>,
            watched: (String) -> Boolean,
            seasons: suspend () -> List<MediaItem>?,
            episodes: suspend (seasonId: String) -> List<MediaItem>?,
        ): NextEpisode {
            firstUnwatched(loaded, episodeId, watched)?.let { return Found(it, seasonId) }
            if (seasonId.isBlank()) return Unknown
            val whole = episodes(seasonId) ?: return Unknown
            if (whole.none { it.id == episodeId }) return Unknown
            firstUnwatched(whole, episodeId, watched)?.let { return Found(it, seasonId) }
            val numbered = (seasons() ?: return Unknown).mapIndexed { i, season -> season to EpisodeInfo.seasonNumber(season, i) }
            val current = SeasonIds.find(numbered, seasonId) { it.first.id } ?: return Unknown
            val later = numbered.filter { it.second > current.second }.sortedBy { it.second }.take(MAX_SEASONS_AHEAD)
            for ((season, _) in later) {
                val list = episodes(season.id) ?: return Unknown
                firstUnwatched(list, null, watched)?.let { return Found(it, season.id) }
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
    }
}
