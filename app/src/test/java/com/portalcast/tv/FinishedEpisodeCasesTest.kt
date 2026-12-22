package com.portalcast.tv

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.Preferences
import com.portalcast.tv.data.model.ProgressMeta
import com.portalcast.tv.data.model.ProgressRecord
import com.portalcast.tv.data.net.AppJson
import com.portalcast.tv.data.repo.FakeSeriesRepository
import com.portalcast.tv.data.repo.ShowProgress
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.playback.DefaultProgressReporter
import com.portalcast.tv.playback.PlaybackSession
import com.portalcast.tv.ui.discover.DiscoverViewModel
import com.portalcast.tv.ui.series.SeriesProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * What a viewer sees after watching a show, from the file the web app's tests/sharedCases.test.mjs
 * runs too: each step goes through the real reporter into a store of rows, read by the real readers.
 */
class FinishedEpisodeCasesTest {

    private data class Ep(val key: String, val id: String, val file: String, val name: String, val seasonId: String) {
        val item get() = MediaItem(id = id, name = name, seriesNumber = 1)
        fun field(name: String): String? = when (name) { "id" -> id; "file" -> file; "name" -> this.name; else -> null }
    }

    private class Show(json: JsonObject) {
        val id = json.text("id")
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
    private class Viewer(private val file: JsonObject, private val show: Show, scope: CoroutineScope) : UserRepository {
        val stored = LinkedHashMap<String, ProgressRecord>()
        private var clock = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        private val durationMs = file.getValue("durationSec").jsonPrimitive.long * 1000
        private val makeReporter = { DefaultProgressReporter(this, { true }, scope, show.repository) { clock } }

        override suspend fun providerKey(): Result<String> = Result.success("stalker_test")
        override suspend fun preferences(forceRefresh: Boolean): Result<Preferences> = Result.success(Preferences())
        override suspend fun updatePreferences(patch: Preferences): Result<Preferences> = Result.success(patch)
        override suspend fun progress(forceRefresh: Boolean): Result<List<ProgressRecord>> = Result.success(rows())
        override suspend fun saveProgress(record: ProgressRecord): Result<Unit> { put(record); return Result.success(Unit) }
        override suspend fun deleteProgress(mediaId: String): Result<Unit> { stored.remove(mediaId); return Result.success(Unit) }
        override suspend fun continueWatching(): Result<List<ProgressRecord>> = Result.success(ShowProgress.continueRows(rows()))

        fun rows(): List<ProgressRecord> = ShowProgress.currentRows(stored.values.toList())

        private fun put(record: ProgressRecord) {
            clock += 60_000
            stored[record.mediaId] = record.copy(updatedAt = Instant.ofEpochMilli(clock).toString())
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

        suspend fun step(s: JsonObject) {
            val ep = s["episode"]?.let { show.episode(it.jsonPrimitive.content) }
            when (val what = s.text("do")) {
                "watch" -> makeReporter().flush(session(ep!!), durationMs * s.getValue("percent").jsonPrimitive.int / 100, durationMs)
                "finish" -> makeReporter().markCompleted(session(ep!!), durationMs)
                "old" -> putAll(
                    file.getValue("oldRows").jsonObject.getValue(s.text("rows")).jsonArray,
                    ep, s["next"]?.let { show.episode(it.jsonPrimitive.content) },
                )
                "write" -> putAll(s.getValue("rows").jsonArray)
                "markWatched" -> markWatched()
                "remove" -> {
                    val card = ShowProgress.continueRows(rows()).first()
                    ShowProgress.rowsToRemove(stored.values.toList(), card.mediaId).forEach { stored.remove(it) }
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
        for (case in file.getValue("cases").jsonArray.map { it.jsonObject }) {
            for (show in file.getValue("shows").jsonArray.map { Show(it.jsonObject) }) {
                val name = "${case.text("name")} (${show.title})"
                val viewer = Viewer(file, show, this)
                for (s in case.getValue("steps").jsonArray) viewer.step(s.jsonObject)
                val rows = viewer.rows()

                val cards = ShowProgress.continueRows(rows)
                val wanted = case.getValue("cards").jsonArray.map { it.jsonObject }.map { c ->
                    val at = c.getValue("atSec").jsonPrimitive.int
                    val id = c["movie"]?.jsonPrimitive?.content
                        ?: show.episode(c.text("episode")).let { if (at > 0) it.file else it.id }
                    id to at
                }
                assertEquals("cards: $name", wanted, cards.map { ShowProgress.pointedId(it) to it.progress.toInt() })
                for (card in cards) {
                    val entry = DiscoverViewModel.toContinueEntry(card)!!
                    if (entry.isSeries) {
                        assertEquals("the card's show: $name", show.id, entry.target.id)
                        assertEquals("not started: $name", card.progress == 0.0, ShowProgress.isNotStarted(card))
                    }
                }

                val byFile = case["byFile"]?.jsonPrimitive?.boolean == true
                val fractions = SeriesProgress.episodeFractions(rows)
                val watched = show.episodes.filter { fractions[if (byFile) it.file else it.id] == 1f }.map { it.key }.toSet()
                assertEquals("watched: $name", case.getValue("watched").jsonArray.map { it.jsonPrimitive.content }.toSet(), watched)

                val offered = SeriesProgress.findEpisode(SeriesProgress.continueRow(rows, show.id)?.parsedMeta, show.episodes.map { it.item })
                val wantedOffer = case.getValue("offered").takeIf { it !is JsonNull }?.let { show.episode(it.jsonPrimitive.content).id }
                assertEquals("offered: $name", wantedOffer, offered?.id)

                case["rows"]?.let { want ->
                    val filled = Json.parseToJsonElement(viewer.fill(want.toString())).jsonArray.map { r ->
                        val (id, completed, pointed) = r.jsonArray.map { it.jsonPrimitive }
                        Triple(id.content, completed.boolean, pointed.content)
                    }
                    assertEquals("rows: $name", filled.toSet(), viewer.stored.values.map { Triple(it.mediaId, it.completed, ShowProgress.pointedId(it)) }.toSet())
                }
            }
        }
    }

    private companion object {
        fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
    }
}
