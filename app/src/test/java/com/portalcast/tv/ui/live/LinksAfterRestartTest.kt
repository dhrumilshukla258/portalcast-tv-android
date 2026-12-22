package com.portalcast.tv.ui.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.portalcast.tv.data.TestStack
import com.portalcast.tv.data.json
import com.portalcast.tv.data.model.Channel
import com.portalcast.tv.data.net.AppJson
import com.portalcast.tv.data.repo.DefaultLiveRepository
import com.portalcast.tv.data.repo.DiskCache
import com.portalcast.tv.data.repo.KeyedSessionCache
import com.portalcast.tv.playback.DefaultStreamResolver
import com.portalcast.tv.playback.PlaybackSession
import com.portalcast.tv.ui.mylist.MyListSection
import com.portalcast.tv.ui.mylist.MyListViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * A channel's link dies when the server restarts. [boot] is the server's start: it is in every link
 * it gives. The player's own part is in PlayerLinksTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinksAfterRestartTest {
    private lateinit var server: MockWebServer
    private lateinit var stack: TestStack
    @Volatile private var boot = "a"
    @Volatile private var groupsWork = true
    @Volatile private var accountWorks = true

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        server = MockWebServer().also { it.start() }
        stack = TestStack(server)
        stack.routes.get("/api/v2/channels") {
            json("""[{"id":"1","name":"One","number":1,"tv_genre_id":"7","cmd":"/live.m3u8?t=$boot-1"},{"id":"2","name":"Two","number":2,"tv_genre_id":"7","cmd":"/live.m3u8?t=$boot-2"}]""")
        }
        stack.routes.get("/api/v2/groups") { if (groupsWork) json("""[{"id":"7","title":"News"}]""") else json("{}", 503) }
        stack.routes.get("/api/user/profile") {
            if (accountWorks) json("""{"id":1,"email":"tv@example.com","preferences":{"favorites":["2"]}}""") else json("{}", 503)
        }
        stack.routes.get("/api/v2/provider-key") { json("""{"providerKey":"p1"}""") }
        stack.routes.get("/api/v2/epg/window") { json("[]") }
    }

    /** What a test started. */
    private val running = mutableListOf<Job>()
    private fun <T : ViewModel> T.untilTheEnd(): T = also { running += it.viewModelScope.coroutineContext.job }

    /** All of it is over before the main thread goes: a guide still being read would come back to none. */
    @After
    fun tearDown() {
        runBlocking { running.forEach { it.cancelAndJoin() } }
        Dispatchers.resetMain()
        server.shutdown()
    }

    private fun waitFor(what: String, isDone: () -> Boolean) {
        repeat(500) {
            if (isDone()) return
            Thread.sleep(10)
        }
        throw AssertionError("never happened: $what")
    }

    private val asked get() = stack.routes.count("GET", "/api/v2/channels")

    @Test
    fun `server restarted, channel pressed, new link plays`() = runBlocking {
        val resolver = DefaultStreamResolver(stack.api, { stack.origin })
        resolver.newestChannel = stack.live::newest
        suspend fun link(channel: Channel) = resolver.resolve(PlaybackSession.Live(channel, listOf(channel))).getOrThrow().url
        // What Live TV, Search, Sports and the player's own list hold.
        val old = stack.live.channels().getOrThrow()
        assertEquals("${stack.origin}/live.m3u8?t=a-1", link(old[0]))

        boot = "b"
        // The first one is refused, so the player asks for the list anew.
        stack.live.channels(forceRefresh = true).getOrThrow()
        assertEquals("${stack.origin}/live.m3u8?t=b-1", link(old[0]))
        assertEquals("the others need no refusal of their own", "${stack.origin}/live.m3u8?t=b-2", link(old[1]))
        assertEquals(2, asked)
    }

    @Test
    fun `a list that cannot be had leaves the last one`() = runBlocking {
        val old = stack.live.channels().getOrThrow()
        stack.routes.get("/api/v2/channels") { json("{}", 503) }
        assertTrue(stack.live.channels(forceRefresh = true).isFailure)
        assertEquals(old, stack.live.channels().getOrThrow())
        assertEquals(old[1], stack.live.newest(old[1]))
        val unknown = Channel(id = "9", cmd = "/live.m3u8?t=a-9")
        assertEquals("one the list does not have stays as it is", unknown, stack.live.newest(unknown))
    }

    @Test
    fun `Live TV takes the new list over when it shows again`() = runBlocking {
        val vm = LiveViewModel(stack.live, stack.users).untilTheEnd()
        waitFor("the list") { vm.state.value.channels.size == 2 }
        assertEquals("/live.m3u8?t=a-2", vm.state.value.visible[1].cmd)
        boot = "b"
        stack.live.channels(forceRefresh = true).getOrThrow()
        vm.refresh()
        waitFor("the new links") { vm.state.value.visible.all { it.cmd.orEmpty().contains("t=b-") } }
        assertEquals(2, asked)
    }

    @Test
    fun `groups that could not be read come when Live TV shows again, and a failure takes nothing away`() = runBlocking {
        groupsWork = false
        val vm = LiveViewModel(stack.live, stack.users).untilTheEnd()
        waitFor("the list") { vm.state.value.channels.size == 2 && vm.state.value.favorites == setOf("2") }
        assertTrue(vm.state.value.groups.none { it.id == "7" })
        groupsWork = true
        vm.refresh()
        waitFor("the groups") { vm.state.value.groups.any { it.id == "7" } }

        // Neither the groups nor the account can be read now.
        groupsWork = false
        accountWorks = false
        stack.users.clearCaches()
        stack.live.clearCaches()
        boot = "b"
        vm.load()
        waitFor("the new links") { vm.state.value.visible.all { it.cmd.orEmpty().contains("t=b-") } }
        assertTrue(vm.state.value.groups.any { it.id == "7" })
        assertEquals(setOf("2"), vm.state.value.favorites)
    }

    @Test
    fun `a list older than ten minutes is shown at once and checked with the server`() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.IO).also { running += it.coroutineContext.job }
        val disk = DiskCache(Files.createTempDirectory("pc-restart").toFile(), AppJson, scope, identity = { "1@${stack.origin}" })
        val live = DefaultLiveRepository(stack.api, stack.users, stack.session, disk) { stack.clock.get() }
        live.channels().getOrThrow()
        boot = "b"
        stack.clock.addAndGet(KeyedSessionCache.DEFAULT_TTL_MS - 1)
        live.channels().getOrThrow()
        assertEquals(1, asked)
        stack.clock.addAndGet(1)
        assertEquals("/live.m3u8?t=a-1", live.channels().getOrThrow()[0].cmd)
        waitFor("the check") { live.newest(Channel(id = "1")).cmd == "/live.m3u8?t=b-1" }
        assertEquals(2, asked)
    }

    @Test
    fun `another provider is noticed within ten minutes`() = runBlocking {
        assertEquals("p1", stack.users.providerKey().getOrThrow())
        stack.routes.get("/api/v2/provider-key") { json("""{"providerKey":"p2"}""") }
        assertEquals("p1", stack.users.providerKey().getOrThrow())
        stack.clock.addAndGet(KeyedSessionCache.DEFAULT_TTL_MS)
        assertEquals("p2", stack.users.providerKey().getOrThrow())
    }

    @Test
    fun `favourites that cannot be read are an error, not an empty list`() {
        accountWorks = false
        val vm = MyListViewModel(stack.discover, stack.live).untilTheEnd()
        vm.select(MyListSection.CHANNELS)
        waitFor("the answer") { !vm.state.value.loading }
        assertNull(vm.state.value.channels)
        assertTrue(vm.state.value.error != null)
        accountWorks = true
        vm.load()
        waitFor("the channels") { vm.state.value.channels?.map { it.id } == listOf("2") }
    }
}
