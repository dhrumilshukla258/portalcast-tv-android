package com.portalcast.tv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * The cases of a rule the web app shares: one JSON file in resources/shared-cases, the same file as
 * portalcast-webui tests/shared-cases (taken from what this app does; the web's test runs it too).
 */
object SharedCases {
    fun load(file: String): List<JsonObject> {
        val text = SharedCases::class.java.classLoader!!.getResource("shared-cases/$file")!!.readText()
        val cases: JsonArray = Json.parseToJsonElement(text).jsonObject.getValue("cases").jsonArray
        return cases.map { it.jsonObject }
    }
}
