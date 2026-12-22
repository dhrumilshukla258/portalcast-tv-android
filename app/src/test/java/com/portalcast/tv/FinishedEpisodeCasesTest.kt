package com.portalcast.tv

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.Preferences
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.net.AppJson
import com.portalcast.tv.data.repo.FakeSeriesRepository
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.playback.DefaultProgressReporter
import com.portalcast.tv.playback.KeptProgress
import com.portalcast.tv.playback.NextEpisode
import com.portalcast.tv.playback.PlaybackSession
import com.portalcast.tv.playback.Unsent
import com.portalcast.tv.ui.discover.DiscoverViewModel
import com.portalcast.tv.ui.series.SeriesProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.Instant

/**
 * What a viewer sees after watching a show, from the file the web app's tests/sharedCases.test.mjs
 * runs too: each step goes through the real reporter into a store of rows, read by the real readers.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FinishedEpisodeCasesTest {

    private data class Ep(val key: String, val id: String, val file: String, val name: String, val seasonId: String) {
        val item get() = MediaItem(id = id, name = name, seriesNumber = 1)
        fun field(name: String): String? = when (name) { "id" -> id; "file" -> file; "name" -> this.name; else -> null }
    }

    private class Show(json: JsonObject) {
        val id = json.text("id")
        val only = json["only"]?.jsonPrimitive?.boolean == true
        val title = json.text("title")
        private val seasonList = json.getValue("seasons").jsonArray.map { it.jsonObject }
        val episodes = seasonList.flatMap { s ->
            s.getValue("episodes").jsonArray.map { it.jsonObject }.map { Ep(it.text("key"), it.text("id"), it.text("file"), it.text("name"), s.text("id")) }
        }
        val repository = FakeSeriesRepository(
            seasonList.map { s ->
                MediaItem(id = s.text("id"), name = "", seasonNumber = s.getValue("number").jsonPrimitive.int) to
                    episodes.filter { it.seasonId == s.text("id") }.map { it.item }
            },
        )
        fun episode(key: String) = episodes.first { it.key == key }
    }

    /** One viewer's stored rows (the server's store) and the app's steps on them. */
    private class Viewer(
        private val file: JsonObject,
        private val show: Show,
        private val test: TestScope,
        /** It does not keep marks by itself. */
        private val oldServer: Boolean,
        private val clockAheadSec: JsonObject?,
    ) : UserRepository {
        val stored = LinkedHashMap<String, ProgressRecord>()
        /** The rows' clock: the time that passed, and a second for each write. */
        private var written = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        private val clock get() = written + test.testScheduler.currentTime
        private val durationMs = file.getValue("durationSec").jsonPrimitive.long * 1000
        private var fail = JsonObject(emptyMap())
        private val left = HashMap<String, Int>()
        /** The next write takes a while. */
        private var slow = false

        /** One app of this viewer: its reporter, and what it keeps on its device. */
        private inner class App(device: String) : KeptProgress {
            private val rows = kept.getOrPut(device) { mutableListOf() }
            private val aheadMs = (clockAheadSec?.get(device)?.jsonPrimitive?.long ?: 0L) * 1000
            val job = Job(test.coroutineContext[Job])
            val reporter = DefaultProgressReporter(this@Viewer, { true }, CoroutineScope(test.coroutineContext + job), show.repository, this, { clock }) { clock + aheadMs }
            override suspend fun load(): List<Unsent> = rows.toList()
            override fun keep(rows: List<Unsent>) { this.rows.clear(); this.rows.addAll(rows) }
        }
        private val kept = HashMap<String, MutableList<Unsent>>()
        private val apps = HashMap<String, App>()
        private fun app(s: JsonObject) = apps.getOrPut(device(s)) { App(device(s)) }
        private fun device(s: JsonObject) = s["device"]?.jsonPrimitive?.content ?: "a"
        fun close() = apps.values.forEach { it.job.cancel() }

        /** What the step says of the network: a request that fails, or never answers. */
        private suspend fun request(kind: String): Boolean {
            val hangs = left["hang.$kind"] ?: 0
            if (hangs > 0) { left["hang.$kind"] = hangs - 1; delay(15_000); return false }
            if ((fail[kind] as? JsonPrimitive)?.booleanOrNull == true) return false
            val fails = left["fail.$kind"] ?: 0
            if (fails > 0) left["fail.$kind"] = fails - 1
            return fails == 0
        }

        override suspend fun providerKey(): Result<String> = Result.success("stalker_test")
        override suspend fun preferences(forceRefresh: Boolean): Result<Preferences> = Result.success(Preferences())
        override suspend fun updatePreferences(patch: Preferences): Result<Preferences> = Result.success(patch)
        override suspend fun progress(forceRefresh: Boolean): Result<List<ProgressRecord>> =
            if (request("get")) Result.success(rows()) else Result.failure(IOException("no rows"))
        override suspend fun saveProgress(record: ProgressRecord): Result<Unit> {
            if (!request("put")) return Result.failure(IOException("not stored"))
            fail["status"]?.jsonPrimitive?.int?.let { return Result.failure(if (it == 403) ApiError.Forbidden("") else ApiError.Http(it, "")) }
            if (slow) { slow = false; delay(5) }
            put(record)
            return Result.success(Unit)
        }
        override suspend fun deleteProgress(mediaId: String): Result<Unit> { stored.remove(mediaId); return Result.success(Unit) }
        override suspend fun continueWatching(): Result<List<ProgressRecord>> = Result.success(ShowProgress.continueRows(rows()))

        fun rows(): List<ProgressRecord> = ShowProgress.currentRows(stored.values.toList())

        /** PUT /api/user/progress, marks kept as the server keeps them (viewer_writes.rs keep_marks). */
        private fun put(record: ProgressRecord) {
            written += 1000
            val before = stored[record.mediaId]
            val had = before?.parsedMeta
            var meta = record.meta
            if (before != null && !oldServer) {
                val handedOver = had?.type == "series" && before.progress <= 2 && had.itemId == record.mediaId &&
                    !had.playbackFileId.isNullOrEmpty() && had.playbackFileId != had.itemId
                val mark = before.completed || had?.watched == true || handedOver
                if (mark && !record.completed) meta = JsonObject(meta + ("watched" to JsonPrimitive(true)))
                val new = record.parsedMeta
                val card = had?.episodeCardId
                if (mark && card != null && new?.episodeCardId == null && !had.itemId.isNullOrEmpty() && new?.itemId == had.itemId) {
                    meta = JsonObject(meta + ("episodeCardId" to JsonPrimitive(card)))
                }
                val also = had?.alsoWatched.orEmpty()
                if (also.isNotEmpty()) meta = JsonObject(meta + ("alsoWatched" to JsonArray((also + record.parsedMeta?.alsoWatched.orEmpty()).distinct().map { JsonPrimitive(it) })))
            }
            stored[record.mediaId] = record.copy(meta = meta, updatedAt = Instant.ofEpochMilli(clock).toString())
        }

        /** {series}, {title}, {1x2.id}...; {ep.*}, {next.*} and {season} for old rows. */
        fun fill(json: String, ep: Ep? = null, next: Ep? = null): String =
            Regex("""\{(\w+)(?:\.(\w+))?\}""").replace(json) { m ->
                val (name, field) = m.destructured
                when (name) {
                    "series" -> show.id
                    "title" -> show.title
                    "season" -> ep!!.seasonId
                    "ep" -> ep!!.field(field)!!
                    "next" -> next!!.field(field)!!
                    else -> show.episode(name).field(field)!!
                }
            }

        private fun putAll(rows: JsonArray, ep: Ep? = null, next: Ep? = null) =
            AppJson.decodeFromString(ListSerializer(ProgressRecord.serializer()), fill(rows.toString(), ep, next)).forEach { put(it) }

        private fun session(e: Ep) = PlaybackSession.Episode(
            series = MediaItem(id = show.id, name = show.title), seasonId = e.seasonId, episode = e.item, fileId = e.file,
            siblings = show.episodes.filter { it.seasonId == e.seasonId }.take(2).map { it.item }, category = null,
        )

        fun step(s: JsonObject) {
            fail = s["fail"]?.jsonObject ?: JsonObject(emptyMap())
            left.clear()
            for (what in listOf("fail", "hang")) s[what]?.jsonObject?.forEach { (kind, n) -> n.jsonPrimitive.intOrNull?.let { left["$what.$kind"] = it } }
            show.repository.failing = "lookup" in fail
            val quits = s["quits"] != null
            val app = app(s)
            // Told, not waited for: what is stored by the end of the minute is.
            val job = test.launch { run(s, app) }
            test.advanceTimeBy(if (quits) 10_000 else 60_000)
            test.runCurrent()
            if (quits) { app.job.cancel(); apps.remove(device(s)) }
            job.cancel()
            fail = JsonObject(emptyMap())
            left.clear()
            show.repository.failing = false
        }

        private suspend fun run(s: JsonObject, app: App) {
            val ep = s["episode"]?.let { show.episode(it.jsonPrimitive.content) }
            suspend fun save() = app.reporter.flush(session(ep!!), durationMs * s.getValue("percent").jsonPrimitive.int / 100, durationMs)
            when (val what = s.text("do")) {
                "watch" -> {
                    if (s["chosen"] != null) app.reporter.positionChosen(session(ep!!)) else app.reporter.resumePositionMs(session(ep!!))
                    save()
                }
                "on" -> save()
                "finish" -> app.reporter.markCompleted(session(ep!!), durationMs)
                "restart" -> app.reporter.outbox.resume()
                "expired" -> app.reporter.outbox.forget()
                // As AppContainer's onSignOut.
                "signOut" -> { app.reporter.outbox.forget(); app.keep(emptyList()) }
                "notWatched" -> {
                    // DELETE /api/user/watched/<id> (mark_not_watched).
                    val id = "series_${show.id}"
                    stored.remove("watched:$id")
                    stored.values.removeAll { r ->
                        val meta = r.parsedMeta
                        (meta?.catalogId ?: "series_${r.mediaId}") == id || (meta?.type == "series" && meta.mediaId == show.id)
                    }
                }
                "old" -> putAll(
                    file.getValue("oldRows").jsonObject.getValue(s.text("rows")).jsonArray,
                    ep, s["next"]?.let { show.episode(it.jsonPrimitive.content) },
                )
                "together" -> {
                    slow = true
                    coroutineScope {
                        for (x in s.getValue("steps").jsonArray) {
                            launch(start = CoroutineStart.UNDISPATCHED) { run(x.jsonObject, app) }
                            // The next one starts once this app was told, not once it is stored.
                            delay(1)
                        }
                    }
                }
                "lookUp" -> app.reporter.lookUpNext(show.id)
                "write" -> putAll(s.getValue("rows").jsonArray)
                "markWatched" -> markWatched()
                "remove" -> {
                    val card = ShowProgress.continueRows(rows()).first()
                    // As DefaultUserRepository.removeFromContinue.
                    val removal = ShowProgress.removalOf(stored.values.toList(), card.mediaId)
                    removal.remove.forEach { stored.remove(it) }
                    removal.write.forEach { put(it) }
                }
                else -> error("unknown step $what")
            }
        }

        /** The server's PUT /api/user/watched (portalcast-server rust/src/viewer_writes.rs mark_watched). */
        private fun markWatched() {
            val id = "series_${show.id}"
            for (r in stored.values.toList()) {
                val named = r.parsedMeta?.catalogId ?: "series_${r.mediaId}"
                if (!r.completed && named == id) put(r.copy(completed = true))
            }
            val meta = ProgressMeta(catalogId = id, type = "series", title = show.title, markedWatched = true)
            put(ProgressRecord(mediaId = "watched:$id", completed = true, meta = meta.toJson()))
        }
    }

    @Test
    fun `a finished episode keeps its mark and the show goes on with the next one`() = runTest {
        val text = SharedCases::class.java.classLoader!!.getResource("shared-cases/finished-episode.json")!!.readText()
        val file = Json.parseToJsonElement(text).jsonObject
        // Every mismatch of every scenario, told at the end.
        val wrong = mutableListOf<String>()
        for (case in file.getValue("cases").jsonArray.map { it.jsonObject }) {
            val only = case["shows"]?.jsonArray?.map { it.jsonPrimitive.content }
            for (show in file.getValue("shows").jsonArray.map { Show(it.jsonObject) }) {
                if (if (only != null) show.id !in only else show.only) continue
                val name = "${case.text("name")} (${show.title})"
                val viewer = Viewer(file, show, this, case["oldServer"] != null, case["clockAheadSec"]?.jsonObject)
                val before = wrong.size
                fun check(what: String, want: Any?, got: Any?) {
                    if (want != got) wrong += "$name\n    $what: wanted $want, got $got"
                }
                try {
                    for (s in case.getValue("steps").jsonArray) viewer.step(s.jsonObject)
                } finally {
                    viewer.close()
                }
                val rows = viewer.rows()

                val cards = ShowProgress.continueRows(rows)
                val wanted = case.getValue("cards").jsonArray.map { it.jsonObject }.map { c ->
                    val at = c.getValue("atSec").jsonPrimitive.int
                    val id = (c["movie"] ?: c["other"])?.jsonPrimitive?.content
                        ?: show.episode(c.text("episode")).let { if (at > 0) it.file else it.id }
                    id to at
                }
                check("cards", wanted, cards.map { ShowProgress.pointedId(it) to it.progress.toInt() })
                for ((card, want) in cards.zip(case.getValue("cards").jsonArray.map { it.jsonObject })) {
                    val key = want["episode"]?.jsonPrimitive?.content ?: continue
                    val notStarted = want.getValue("atSec").jsonPrimitive.int == 0
                    check("the card's show", show.id, DiscoverViewModel.toContinueEntry(card)!!.target.id)
                    check("not started", notStarted, ShowProgress.isNotStarted(card))
                    check("next one to be looked up", want["ended"]?.jsonPrimitive?.boolean == true, ShowProgress.isEnded(card))
                    // A next episode is played from its file's own row.
                    if (notStarted) check("plays at", want["playsAtSec"]?.jsonPrimitive?.int ?: 0, ShowProgress.savedPosition(rows, show.episode(key).file).toInt())
                }
                case["positions"]?.jsonObject?.forEach { (key, sec) ->
                    check("position of $key", sec.jsonPrimitive.int, ShowProgress.savedPosition(rows, show.episode(key).file).toInt())
                }

                val byFile = case["byFile"]?.jsonPrimitive?.boolean == true
                val fractions = SeriesProgress.episodeFractions(rows)
                val watched = show.episodes.filter { fractions[if (byFile) it.file else it.id] == 1f }.map { it.key }.toSet()
                check("watched", case.getValue("watched").jsonArray.map { it.jsonPrimitive.content }.toSet(), watched)

                val offered = SeriesProgress.findEpisode(SeriesProgress.continueRow(rows, show.id)?.takeIf { !ShowProgress.isEnded(it) }?.parsedMeta, show.episodes.map { it.item })
                val wantedOffer = case.getValue("offered").takeIf { it !is JsonNull }?.let { show.episode(it.jsonPrimitive.content).id }
                check("offered", wantedOffer, offered?.id)

                case["rows"]?.let { want ->
                    val filled = Json.parseToJsonElement(viewer.fill(want.toString())).jsonArray.map { r ->
                        val (id, completed, pointed) = r.jsonArray.map { it.jsonPrimitive }
                        Triple(id.content, completed.boolean, pointed.content)
                    }
                    check("rows", filled.toSet(), viewer.stored.values.map { Triple(it.mediaId, it.completed, ShowProgress.pointedId(it)) }.toSet())
                }
                if (wrong.size > before) wrong += "    stored rows:\n" + viewer.stored.values.joinToString("\n") { "      ${it.mediaId} at ${it.updatedAt}: ${it.progress} s, completed ${it.completed}, ${it.meta}" }
            }
        }
        if (wrong.isNotEmpty()) fail("\n" + wrong.joinToString("\n"))
    }

    @Test
    fun `the next episode in a long season is found within the request limit, or not told`() = runTest {
        val text = SharedCases::class.java.classLoader!!.getResource("shared-cases/finished-episode.json")!!.readText()
        val long = Json.parseToJsonElement(text).jsonObject.getValue("longSeason").jsonObject
        for (c in long.getValue("cases").jsonArray.map { it.jsonObject }) {
            val inOrder = (1..long.getValue("episodes").jsonPrimitive.int).map { MediaItem(id = "e$it", name = "Episode $it. Day $it") }
            val listed = if (c.text("order") == "newest") inOrder.reversed() else inOrder
            val lists = FakeSeriesRepository(listOf(MediaItem(id = "long", name = "Season 1") to listed), long.getValue("pageSize").jsonPrimitive.int)
            val watched = c.getValue("watched").jsonArray.map { "e${it.jsonPrimitive.content}" }
            val next = NextEpisode.find(
                episodeId = "e${c.text("finished")}", episodeTitle = null, seasonId = "long", loaded = emptyList(),
                watched = { it in watched },
                seasons = { lists.seasons("s", null).getOrNull() },
                page = { season, page -> lists.episodes("s", season, page, null).getOrNull() },
            )
            val got = when (next) {
                is NextEpisode.Found -> next.episode.id
                is NextEpisode.None -> null
                is NextEpisode.Unknown -> "unknown"
            }
            val want = c.getValue("next").jsonPrimitive.let { if (it is JsonNull) null else if (it.isString) it.content else "e${it.content}" }
            assertEquals("$c", want, got)
            assertTrue("${lists.requests} requests: $c", lists.requests <= long.getValue("maxRequests").jsonPrimitive.int)
        }
    }

    private companion object {
        fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
    }
}
