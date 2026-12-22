package com.portalcast.tv.playback

import com.portalcast.tv.data.model.Preferences
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.repo.UserRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two titles on their way at once, as the web app's tests/progressWriter.test.mjs. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProgressOutboxTest {
    /** Always fails on the row "bad". */
    private class Server : UserRepository {
        val stored = LinkedHashMap<String, ProgressRecord>()
        override suspend fun providerKey(): Result<String> = Result.success("p")
        override suspend fun preferences(forceRefresh: Boolean): Result<Preferences> = Result.success(Preferences())
        override suspend fun updatePreferences(patch: Preferences): Result<Preferences> = Result.success(patch)
        override suspend fun progress(forceRefresh: Boolean): Result<List<ProgressRecord>> = Result.success(stored.values.toList())
        override suspend fun saveProgress(record: ProgressRecord): Result<Unit> {
            if (record.mediaId == "bad") return Result.failure(ApiError.Http(500, ""))
            stored[record.mediaId] = record
            return Result.success(Unit)
        }
        override suspend fun deleteProgress(mediaId: String): Result<Unit> = Result.success(Unit)
        override suspend fun continueWatching(): Result<List<ProgressRecord>> = progress()
    }

    private fun row(id: String) =
        ProgressRecord(mediaId = id, progress = 600.0, meta = ProgressMeta(id = id, mediaId = id, type = "movie", title = id).toJson())

    private val server = Server()
    private fun TestScope.outbox(job: Job, kept: KeptProgress? = null) =
        ProgressOutbox(server, CoroutineScope(coroutineContext + job), kept) { 0L }

    @Test
    fun `a row the server always fails on holds up its own title only`() = runTest {
        val job = Job()
        val outbox = outbox(job)
        outbox.put(listOf(row("bad")))
        runCurrent()
        // Before the next try of the bad one.
        outbox.put(listOf(row("good")))
        runCurrent()
        assertEquals(setOf("good"), server.stored.keys)
        assertTrue(outbox.stored("good"))
        assertTrue(outbox.settle("good"))
        val bad = async { outbox.settle("bad") }
        advanceTimeBy(2_000)
        assertFalse(bad.await())
        job.cancel()
    }

    @Test
    fun `another viewer's rows are not sent`() = runTest {
        val job = Job()
        val outbox = outbox(job, object : KeptProgress {
            override suspend fun load(): List<Unsent> = emptyList()
            override fun keep(rows: List<Unsent>) = Unit
        })
        outbox.put(listOf(row("first viewer")))
        outbox.resume()
        runCurrent()
        assertTrue(server.stored.isEmpty())
        job.cancel()
    }
}
