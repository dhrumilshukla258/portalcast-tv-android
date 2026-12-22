package com.portalcast.tv.ui.series

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.ui.components.Formatting

/**
 * Progress-row logic for the series detail screen, matching the webui's SeriesOverviewPage; which
 * rows mean what is [ShowProgress]. Pure, JVM-tested.
 */
object SeriesProgress {

    /** Watched fraction per episode id and per file id: 1 for a finished one, also while it is watched again. */
    fun episodeFractions(rows: List<ProgressRecord>): Map<String, Float> {
        val out = HashMap<String, Float>()
        for ((id, state) in ShowProgress.episodeStates(rows)) {
            if (state.watched) out[id] = 1f
            else state.percent?.let { out[id] = (it / 100).toFloat().coerceIn(0f, 1f) }
        }
        return out
    }

    /** The show's row while there is an episode to go on with (in progress, or the next one), else null. */
    fun continueRow(rows: List<ProgressRecord>, seriesId: String): ProgressRecord? = ShowProgress.continueRow(rows, seriesId)

    /** The loaded episode a continue row points at: by the episode's id, then its file's, then by title. */
    fun findEpisode(meta: ProgressMeta?, episodes: List<MediaItem>): MediaItem? {
        if (meta == null) return null
        val ids = listOfNotNull(meta.id, meta.itemId, meta.playbackFileId).filter { it.isNotBlank() }.toSet()
        episodes.firstOrNull { it.id == meta.episodeCardId }?.let { return it }
        episodes.firstOrNull { it.id in ids }?.let { return it }
        val title = meta.episodeTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return episodes.firstOrNull { it.displayTitle.trim().equals(title, ignoreCase = true) }
    }

    /** "Resume S1E3 · 12:34", "Resume <episode title> · 12:34" or "Resume · 12:34". */
    fun resumeLabel(
        meta: ProgressMeta?,
        episode: MediaItem?,
        resumeMs: Long?,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
    ): String {
        val season = seasonNumber ?: episode?.seriesNumber ?: meta?.series_number
        val code = Formatting.episodeCode(season, episodeNumber ?: episode?.episodeNum)
        val what = code ?: meta?.episodeTitle?.trim()?.takeIf { it.isNotEmpty() && it != meta.title }
        val time = resumeMs?.takeIf { it > 0 }?.let { Formatting.clock(it) }
        return listOfNotNull(listOfNotNull("Resume", what).joinToString(" "), time).joinToString(" · ")
    }
}
