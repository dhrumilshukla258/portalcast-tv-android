package com.portalcast.tv

import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.ui.discover.VariantLabels
import com.portalcast.tv.ui.player.PlayerViewModel
import com.portalcast.tv.ui.series.EpisodeInfo
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test

/** Rules shared with the web app, run from the same JSON files the web's tests/sharedCases.test.mjs runs. */
class SharedCasesTest {

    @Test fun variantLabels() {
        for (c in SharedCases.load("variant-labels.json")) {
            val label = (c.getValue("label") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            val got = VariantLabels.parse(label)
            assertEquals("primary of $label", c.getValue("primary").jsonPrimitive.content, got.primary)
            val chips = c.getValue("chips").jsonArray.map { it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1].jsonPrimitive.content }
            assertEquals("chips of $label", chips, got.chips.map { it.text to it.kind.name.lowercase() })
        }
    }

    @Test fun scrubSpeed() {
        for (c in SharedCases.load("scrub-speed.json")) {
            val got = PlayerViewModel.scrubStepMs(
                heldMs = c.getValue("heldMs").jsonPrimitive.long,
                sinceLastMs = c.getValue("sinceLastMs").jsonPrimitive.long,
                durationMs = c.getValue("durationMs").jsonPrimitive.long,
            )
            assertEquals(c.getValue("name").jsonPrimitive.content, c.getValue("stepMs").jsonPrimitive.long, got)
        }
    }

    @Test fun episodeOrder() {
        for (c in SharedCases.load("episode-order.json")) {
            val episodes = c.getValue("episodes").jsonArray.map {
                val e = it as kotlinx.serialization.json.JsonObject
                val name = e.getValue("name").jsonPrimitive.content
                MediaItem(id = name, name = name, episodeNum = (e["episodeNum"] as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.int)
            }
            val order = c.getValue("order").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(c.getValue("name").jsonPrimitive.content, order, EpisodeInfo.sortEpisodes(episodes).map { it.name })
        }
    }
}
