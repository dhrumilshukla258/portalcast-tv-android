package com.portalcast.tv.data.repo

import com.portalcast.tv.data.model.ChannelGroup
import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.Paged

/** One show: its seasons in the provider's order, each with its episodes. */
class FakeSeriesRepository(
    private val seasons: List<Pair<MediaItem, List<MediaItem>>>,
    private val pageSize: Int = 2,
) : SeriesRepository {
    /** No list loads. */
    var failing = false
    var requests = 0
        private set

    private fun <T> list(value: () -> T): Result<T> {
        requests++
        return if (failing) Result.failure(java.io.IOException("no list")) else Result.success(value())
    }

    override suspend fun groups(): Result<List<ChannelGroup>> = Result.success(emptyList())
    override suspend fun series(category: String, page: Int, search: String?, sort: String?): Result<Paged<MediaItem>> =
        Result.success(Paged())
    override suspend fun seasons(seriesId: String, category: String?): Result<List<MediaItem>> = list { seasons.map { it.first } }
    override suspend fun episodes(seriesId: String, seasonId: String, page: Int, category: String?): Result<Paged<MediaItem>> {
        val all = seasons.first { it.first.id == seasonId }.second
        return list { Paged(totalItems = all.size, data = all.drop((page - 1) * pageSize).take(pageSize)) }
    }
    override suspend fun resolveEpisodeFile(seriesId: String, seasonId: String, episodeId: String): Result<MediaItem> =
        Result.failure(UnsupportedOperationException("files"))
}
