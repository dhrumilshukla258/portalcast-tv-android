package com.portalcast.tv.ui.series

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.Preferences
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.repo.FakeSeriesRepository
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.playback.NextLookup
import com.portalcast.tv.playback.PlaybackSession
import com.portalcast.tv.playback.ProgressReporter
import com.portalcast.tv.ui.Copy
import com.portalcast.tv.ui.components.PagedList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** The series page's first focus waits shortly for the viewer's progress. */
@OptIn(ExperimentalCoroutinesApi::class)
class SeriesFocusTest {
    private val dispatcher = StandardTestDispatcher()
    private val episodes = (1..4).map { MediaItem(id = "e$it", name = "Episode $it. Day $it") }
    private val show = FakeSeriesRepository(listOf(MediaItem(id = "sea1", name = "Season 1") to episodes))

    /** Progress answers after [ms]: at episode 3, or not at all. */
    private class SlowUser(private val ms: Long, private val fails: Boolean = false, private val ended: Boolean = false) : UserRepository {
        private val meta = ProgressMeta(
            id = "e3", itemId = "e3", playbackFileId = "e3", mediaId = "s1", seasonId = "sea1",
            type = "series", title = "Show", currentTime = 600.0, duration = 2400.0, ended = true.takeIf { ended },
        )
        override suspend fun providerKey(): Result<String> = Result.success("p")
        override suspend fun preferences(forceRefresh: Boolean): Result<Preferences> = Result.success(Preferences())
        override suspend fun updatePreferences(patch: Preferences): Result<Preferences> = Result.success(patch)
        override suspend fun progress(forceRefresh: Boolean): Result<List<ProgressRecord>> {
            delay(ms)
            return if (fails) Result.failure(java.io.IOException("no rows"))
            else Result.success(listOf(ProgressRecord(mediaId = "s1", progress = 600.0, meta = meta.toJson())))
        }
        override suspend fun saveProgress(record: ProgressRecord): Result<Unit> = Result.success(Unit)
        override suspend fun deleteProgress(mediaId: String): Result<Unit> = Result.success(Unit)
        override suspend fun continueWatching(): Result<List<ProgressRecord>> = Result.success(emptyList())
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `progress that arrives after the episodes still gets the focus`() = runTest(dispatcher) {
        val vm = SeriesDetailViewModel("s1", "*", show, SlowUser(1_000))
        advanceTimeBy(900)
        assertEquals(4, vm.state.value.episodes.items.size)
        assertNull(initialFocusTarget(vm.state.value, null))
        advanceTimeBy(200)
        assertEquals("ep:e3", initialFocusTarget(vm.state.value, null))
    }

    @Test fun `a failed or slow read does not hold the focus for long`() = runTest(dispatcher) {
        val failed = SeriesDetailViewModel("s1", "*", show, SlowUser(500, fails = true))
        advanceTimeBy(600)
        assertEquals("ep:e1", initialFocusTarget(failed.state.value, null))
        val slow = SeriesDetailViewModel("s1", "*", show, SlowUser(20_000))
        advanceTimeBy(SeriesDetailViewModel.PROGRESS_WAIT_MS - 100)
        assertNull(initialFocusTarget(slow.state.value, null))
        advanceTimeBy(200)
        assertEquals("ep:e1", initialFocusTarget(slow.state.value, null))
    }

    /** Looks up nothing but says [next]. */
    private class Lookup(private val next: NextLookup) : ProgressReporter {
        override fun onProgress(session: PlaybackSession, positionMs: Long, durationMs: Long) = Unit
        override suspend fun flush(session: PlaybackSession, positionMs: Long, durationMs: Long) = Unit
        override suspend fun markCompleted(session: PlaybackSession, durationMs: Long) = Unit
        override suspend fun lookUpNext(seriesId: String, loaded: List<MediaItem>): NextLookup = next
        override suspend fun resumePositionMs(session: PlaybackSession): Long? = null
        override fun positionChosen(session: PlaybackSession) = Unit
    }

    @Test fun `after the last finished episode the page says why nothing goes on`() = runTest(dispatcher) {
        for ((next, text) in listOf(NextLookup.Finished to Copy.Continue.ALL_WATCHED, NextLookup.Unknown to Copy.Continue.NEXT_NOT_FOUND)) {
            val vm = SeriesDetailViewModel("s1", "*", show, SlowUser(100, ended = true), progress = Lookup(next))
            advanceTimeBy(1_000)
            assertEquals(text, vm.state.value.nextNotice)
        }
        val going = SeriesDetailViewModel("s1", "*", show, SlowUser(100), progress = Lookup(NextLookup.Finished))
        advanceTimeBy(1_000)
        assertNull(going.state.value.nextNotice)
    }

    @Test fun `back from the player the last episode keeps the focus`() {
        val state = SeriesDetailViewModel.State(
            series = MediaItem(id = "s1"), episodes = PagedList(items = episodes, nextPage = 2, endReached = true),
        )
        assertEquals("ep:e2", initialFocusTarget(state, "e2"))
    }
}
