package com.portalcast.tv.data.repo

import com.portalcast.tv.data.model.ChannelGroup
import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.Paged

/** One show: its seasons in the provider's order, each with its episodes. */
class FakeSeriesRepository(private val seasons: List<Pair<MediaItem, List<MediaItem>>>) : SeriesRepository {
    override suspend fun groups(): Result<List<ChannelGroup>> = Result.success(emptyList())
    override suspend fun series(category: String, page: Int, search: String?, sort: String?): Result<Paged<MediaItem>> =
        Result.success(Paged())
    override suspend fun seasons(seriesId: String, category: String?): Result<List<MediaItem>> = Result.success(seasons.map { it.first })
    override suspend fun episodes(seriesId: String, seasonId: String, page: Int, category: String?): Result<Paged<MediaItem>> {
        val all = seasons.first { it.first.id == seasonId }.second
        return Result.success(Paged(totalItems = all.size, data = if (page == 1) all else emptyList()))
    }
    override suspend fun resolveEpisodeFile(seriesId: String, seasonId: String, episodeId: String): Result<MediaItem> =
        Result.failure(UnsupportedOperationException("files"))
}
