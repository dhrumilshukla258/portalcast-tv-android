package com.portalcast.tv.data.repo

import com.portalcast.tv.data.FakeSessionSource
import com.portalcast.tv.data.model.UserDto
import com.portalcast.tv.data.net.AppJson
import com.portalcast.tv.data.store.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Answers kept in storage: shown at once after a restart, then checked with the server (DiskCache). */
class StoredCacheTest {
    private fun disk(dir: java.io.File, who: String? = "1@http://server") =
        DiskCache(dir, AppJson, CoroutineScope(Dispatchers.Default), identity = { who })

    @Test
    fun `after a restart the stored answer shows at once and a changed answer replaces it`() = runBlocking {
        val dir = Files.createTempDirectory("pc-store").toFile()
        val ser = ListSerializer(String.serializer())

        // First run: the server's answer is returned and stored.
        val first = KeyedSessionCache<String, List<String>>(null, stored = Stored(disk(dir), "series", "seasons", ser))
        assertEquals(listOf("S1"), first.get("seasons|42") { Result.success(listOf("S1")) }.getOrThrow())

        // "Restart": a new cache over the same folder. The stored copy comes back without waiting
        // for the server, which now has a second season.
        val store = disk(dir)
        val second = KeyedSessionCache<String, List<String>>(null, stored = Stored(store, "series", "seasons", ser))
        // Listening before the check starts (UNDISPATCHED): a check that finishes first would
        // otherwise announce the change before anyone listens (it timed out on a fast CI machine).
        val changed = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { store.updates.first() } }
        var asked = 0
        val shown = second.get("seasons|42") { asked++; Result.success(listOf("S1", "S2")) }.getOrThrow()
        assertEquals(listOf("S1"), shown)

        // The background check stores the new answer and says so; memory now holds it.
        assertEquals("series", changed.await())
        assertEquals(1, asked)
        assertEquals(listOf("S1", "S2"), second.peek("seasons|42"))
        assertEquals(listOf("S1", "S2"), store.read("series", Stored(store, "series", "seasons", ser).key("seasons|42"), ser))
    }

    @Test
    fun `an answer that comes after another account signed in is not kept for them`() = runBlocking {
        val source = FakeSessionSource("http://s", Session("a", "r", 1L, UserDto(id = 1)))
        val store = DiskCache(Files.createTempDirectory("pc-store").toFile(), AppJson, CoroutineScope(Dispatchers.Default),
            identity = { source.session.value?.user?.id?.toString() })
        val ser = ListSerializer(String.serializer())
        val keptOne = Stored(store, "live", "one", ser)
        val one = SessionCache(source, checkAfterMs = 0L, stored = keptOne)
        val keptMany = Stored(store, "live", "many", ser)
        val many = KeyedSessionCache<String, List<String>>(source, stored = keptMany)
        one.get { Result.success(listOf("first")) }

        // Old enough at once: it is checked in the background, and that takes a while.
        val answer = CompletableDeferred<Unit>()
        val oneAsks = CompletableDeferred<Unit>()
        val manyAsks = CompletableDeferred<Unit>()
        one.get { oneAsks.complete(Unit); answer.await(); Result.success(listOf("mine")) }
        val asking = async { many.get("k") { manyAsks.complete(Unit); answer.await(); Result.success(listOf("mine")) } }
        withTimeout(5_000) { oneAsks.await(); manyAsks.await() }
        source.saveSession("b", "r2", UserDto(id = 2))
        assertEquals("asks for themselves", listOf("theirs"), many.get("k") { Result.success(listOf("theirs")) }.getOrThrow())
        answer.complete(Unit)
        asking.await()
        delay(200) // the check in the background ends
        assertEquals(null, one.peek())
        assertEquals(null, store.read("live", keptOne.key(""), ser))
        assertEquals(listOf("theirs"), many.peek("k"))
        assertEquals(listOf("theirs"), store.read("live", keptMany.key("k"), ser))
    }

    @Test
    fun `another account never sees what was stored`() = runBlocking {
        val dir = Files.createTempDirectory("pc-store").toFile()
        val ser = ListSerializer(String.serializer())
        KeyedSessionCache<String, List<String>>(null, stored = Stored(disk(dir, "1@s"), "live", "test", ser)).get("k") { Result.success(listOf("mine")) }
        assertEquals(null, disk(dir, "2@s").read("live", Stored(disk(dir, "2@s"), "live", "test", ser).key("k"), ser))
        assertEquals(null, disk(dir, null).read("live", Stored(disk(dir, null), "live", "test", ser).key("k"), ser))
        assertTrue(dir.listFiles()!!.isNotEmpty())
    }
}
