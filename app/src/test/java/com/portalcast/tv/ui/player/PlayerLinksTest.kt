package com.portalcast.tv.ui.player

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.portalcast.tv.PortalcastApp
import com.portalcast.tv.data.Routes
import com.portalcast.tv.data.fakeJwt
import com.portalcast.tv.data.json
import com.portalcast.tv.data.model.Channel
import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.data.model.UserDto
import com.portalcast.tv.data.query
import com.portalcast.tv.data.unauthorized
import com.portalcast.tv.playback.PlaybackSession
import com.portalcast.tv.ui.Copy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The player and links the server no longer takes: the real player and app container against a MockWebServer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class PlayerLinksTest {
    private lateinit var server: MockWebServer
    private lateinit var routes: Routes
    private lateinit var app: PortalcastApp
    private lateinit var vm: PlayerViewModel
    private val store = ViewModelStore()

    @Before
    fun setUp() {
        server = MockWebServer()
        routes = Routes().also { server.dispatcher = it }
        server.start()
        app = RuntimeEnvironment.getApplication() as PortalcastApp
        waitFor("the stored session is read") { app.container.sessionStore.isLoaded.value }
        runBlocking {
            app.container.sessionStore.setServerUrl(server.url("/").toString().trimEnd('/'))
            app.container.sessionStore.saveSession(fakeJwt(System.currentTimeMillis() / 1000 + 86_400), "refresh-1", UserDto(id = 1, email = "tv@example.com"))
        }
        routes.get("/api/user/progress") { json("[]") }
        // A playlist and a film that never come: the player keeps waiting at its place.
        routes.get("/live.m3u8") { r -> if (r.query("t").orEmpty().startsWith("old")) unauthorized() else silence() }
        routes.get("/api/proxy") { silence() }
        // Not getInstance(app): that one keeps the first test's app, and with it its server.
        vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[PlayerViewModel::class.java]
    }

    @After
    fun tearDown() {
        // The player is released, then what the app does beside its screens ends.
        store.clear()
        shadowOf(Looper.getMainLooper()).idle()
        runBlocking { app.container.appScope.coroutineContext.job.cancelAndJoin() }
        server.shutdown()
    }

    private fun silence(): MockResponse = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

    /** The app's and the player's clocks stand still unless they are moved. */
    private fun waitFor(what: String, isDone: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < end) {
            if (isDone()) return
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
        throw AssertionError("never happened: $what; ${vm.state.value.status}, ${vm.state.value.error}")
    }

    private fun tuned(token: String) = routes.requests("GET", "/live.m3u8").any { it.query("t") == token }

    private val channels = listOf(Channel(id = "1", name = "One", cmd = "/live.m3u8?t=old1"), Channel(id = "2", name = "Two", cmd = "/live.m3u8?t=other2"))
    private val episodes = listOf(MediaItem(id = "e1", name = "First"), MediaItem(id = "e2", name = "Second"))
    private val episode = PlaybackSession.Episode(MediaItem(id = "s1", name = "The Show"), "sea1", episodes[0], "f1", episodes, null, 1)

    @Test
    fun `server restarted, channel pressed, new link plays`() {
        vm.liveChannelRefresher = { it.copy(cmd = "/live.m3u8?t=new1") }
        vm.start(PlaybackSession.Live(channels[0], channels), null)
        waitFor("the new link is played") { tuned("new1") }
        assertEquals("/live.m3u8?t=new1", (vm.state.value.session as PlaybackSession.Live).playlist[0].cmd)
        assertEquals(null, vm.state.value.error)
    }

    @Test
    fun `a channel picked while the last one's new link is on its way stays`() {
        val answer = CompletableDeferred<Channel?>()
        var isAsked = false
        vm.liveChannelRefresher = { isAsked = true; answer.await() }
        vm.start(PlaybackSession.Live(channels[0], channels), null)
        waitFor("a new link is asked for") { isAsked }
        vm.channelStep(1)
        waitFor("the second channel is played") { tuned("other2") }
        answer.complete(channels[0].copy(cmd = "/live.m3u8?t=new1"))
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertEquals("2", (vm.state.value.session as PlaybackSession.Live).channel.id)
        assertTrue(!tuned("new1"))
    }

    @Test
    fun `a paused stream that gets a new link stays paused`() {
        val pressed = CountDownLatch(1)
        routes.get("/live.m3u8") { r -> if (r.query("t") == "old1") { pressed.await(10, TimeUnit.SECONDS); unauthorized() } else silence() }
        vm.liveChannelRefresher = { it.copy(cmd = "/live.m3u8?t=new1") }
        vm.start(PlaybackSession.Live(channels[0], channels), null)
        waitFor("it loads") { tuned("old1") && vm.player.playWhenReady }
        vm.pause()
        pressed.countDown()
        waitFor("the new link is played") { tuned("new1") }
        assertFalse(vm.player.playWhenReady)
        vm.togglePlayPause()
        assertTrue(vm.player.playWhenReady)
    }

    @Test
    fun `the next episode has nothing of the last one's place, also when its link comes late`() {
        routes.get("/api/v2/movie-link") { r -> if (r.query("itemId") == "e1") json("""{"js":{"cmd":"/api/proxy?t=1"}}""") else json("{}", 404) }
        routes.get("/api/v2/movies") { json("""{"data":[{"id":"f2"}]}""") }
        vm.start(episode, 1_300_000)
        waitFor("the first episode is opened") { routes.count("GET", "/api/proxy") > 0 }
        assertEquals(1_300_000L, vm.player.currentPosition)

        vm.playNextEpisode()
        waitFor("the next one has no link yet") { vm.state.value.error != null }
        assertEquals("e2", (vm.state.value.session as PlaybackSession.Episode).episode.id)
        assertEquals(0L, vm.player.currentPosition)
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=2"}}""") }
        vm.retry()
        waitFor("Retry opens it") { routes.requests("GET", "/api/proxy").any { it.query("t") == "2" } }
        assertEquals("from its beginning", 0L, vm.player.currentPosition)
    }

    @Test
    fun `the next episode does not start after the viewer left`() {
        val left = CountDownLatch(1)
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=1"}}""") }
        routes.get("/api/v2/movies") { left.await(10, TimeUnit.SECONDS); json("""{"data":[{"id":"f2"}]}""") }
        vm.start(episode, 0)
        waitFor("the first episode is opened") { routes.count("GET", "/api/proxy") > 0 }
        vm.playNextEpisode()
        waitFor("the next one is asked for") { routes.count("GET", "/api/v2/movies") > 0 }
        vm.flushForExit()
        left.countDown()
        repeat(40) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertEquals("e1", (vm.state.value.session as PlaybackSession.Episode).episode.id)
        assertFalse(vm.player.playWhenReady)
    }

    @Test
    fun `Retry keeps the start that was asked for`() {
        routes.get("/api/user/progress") { json("""[{"mediaId":"m1","progress":600,"completed":false,"meta":{}}]""") }
        routes.get("/api/v2/movie-link") { json("{}", 404) }
        vm.start(PlaybackSession.Movie(MediaItem(id = "m1", name = "The Film"), "f1", null), 0)
        waitFor("no link") { vm.state.value.error != null }
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=1"}}""") }
        vm.retry()
        waitFor("the film is opened") { routes.count("GET", "/api/proxy") > 0 }
        assertEquals("from the beginning, not the saved place", 0L, vm.player.currentPosition)
    }

    @Test
    fun `off screen for long the player lets go, and is back at its place`() {
        var links = 0
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=${++links}"}}""") }
        vm.start(PlaybackSession.Movie(MediaItem(id = "m1", name = "The Film"), "f1", null), 1_300_000)
        waitFor("the film is opened") { routes.count("GET", "/api/proxy") > 0 }

        vm.onAppHidden()
        assertTrue("a short look elsewhere keeps it", vm.player.playbackState != Player.STATE_IDLE)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PlayerViewModel.STALE_AFTER_MS + 1_000))
        assertEquals(Player.STATE_IDLE, vm.player.playbackState)
        assertEquals(1_300_000L, vm.player.currentPosition)

        vm.onAppShown()
        waitFor("a new link is played") { routes.requests("GET", "/api/proxy").any { it.query("t") == "2" } }
        assertEquals(1_300_000L, vm.player.currentPosition)
        assertTrue(vm.player.playWhenReady)
    }

    @Test
    fun `a film that ended stays ended off screen`() {
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=1"}}""") }
        vm.start(PlaybackSession.Movie(MediaItem(id = "m1", name = "The Film"), "f1", null), 0)
        waitFor("the film is opened") { routes.count("GET", "/api/proxy") > 0 }
        vm.onAppHidden()
        vm.player.clearMediaItems() // nothing left to play: ended
        assertEquals(Player.STATE_ENDED, vm.player.playbackState)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PlayerViewModel.STALE_AFTER_MS + 1_000))
        assertEquals(Player.STATE_ENDED, vm.player.playbackState)
    }

    @Test
    fun `an episode opened off screen is let go too`() {
        routes.get("/api/v2/movie-link") { r -> json("""{"js":{"cmd":"/api/proxy?t=${r.query("itemId")}"}}""") }
        routes.get("/api/v2/movies") { json("""{"data":[{"id":"f2"}]}""") }
        vm.start(episode, 0)
        waitFor("the first episode is opened") { routes.count("GET", "/api/proxy") > 0 }
        vm.onAppHidden()
        val away = Duration.ofMillis(PlayerViewModel.STALE_AFTER_MS + 1_000)
        shadowOf(Looper.getMainLooper()).idleFor(away)
        vm.playNextEpisode()
        waitFor("the next one is opened") { routes.requests("GET", "/api/proxy").any { it.query("t") == "e2" } }
        assertTrue(vm.player.playbackState != Player.STATE_IDLE)
        shadowOf(Looper.getMainLooper()).idleFor(away)
        assertEquals(Player.STATE_IDLE, vm.player.playbackState)
    }

    /** What happens after each opening of the channel, until the player gives up; how often it was opened. */
    private fun openedUntilItGivesUp(afterEach: () -> Unit = {}): Int {
        vm.start(PlaybackSession.Live(channels[1], channels), null)
        val opened = { routes.count("GET", "/live.m3u8") }
        var seen = 0
        var movedMs = 0L
        while (vm.state.value.error == null) {
            if (opened() > seen) { seen = opened(); afterEach() }
            assertTrue("opened $seen times and still trying", movedMs < 180_000)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            movedMs += 250
            Thread.sleep(10)
        }
        assertTrue("it gave up after $movedMs ms", movedMs > 5_000)
        return opened()
    }

    @Test
    fun `a channel that ends each time is opened a few times, then says so`() {
        // Nothing left to play: ended.
        val opened = openedUntilItGivesUp { vm.player.clearMediaItems() }
        assertEquals("no picture ever came", 6, opened)
        assertEquals(Copy.Player.KEEPS_STOPPING, vm.state.value.error)
        vm.retry()
        waitFor("Try again opens it") { routes.count("GET", "/live.m3u8") > opened }
        assertEquals(null, vm.state.value.error)
    }

    @Test
    fun `a channel the server cannot start is asked for a few times, then says so`() {
        routes.get("/live.m3u8") { json("{}", 500) }
        val opened = openedUntilItGivesUp()
        assertEquals(6, opened)
        assertEquals(Copy.Player.providerFailed(500), vm.state.value.error)
    }

    private val film = PlaybackSession.Movie(MediaItem(id = "m1", name = "The Film"), "f1", null)
    private val filmOpened get() = routes.count("GET", "/api/proxy")

    private fun startFilm(atMs: Long) {
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=1"}}""") }
        vm.start(film, atMs)
        waitFor("the film is opened") { filmOpened >= 1 }
    }

    /** The player says that it got stuck. */
    private fun stop(code: Int = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) = vm.handleError(PlaybackException("stopped", null, code))

    @Test
    fun `a film the server cannot start is given up soon`() {
        routes.get("/api/proxy") { json("{}", 500) }
        startFilm(0)
        var movedMs = 0L
        while (vm.state.value.error == null && movedMs < 60_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            movedMs += 250
            Thread.sleep(10)
        }
        assertEquals(Copy.Player.providerFailed(500), vm.state.value.error)
        assertEquals(6, filmOpened)
    }

    @Test
    fun `behind the live window it goes to the live edge without a word, unless that does not help`() {
        vm.start(PlaybackSession.Live(channels[1], channels), null)
        waitFor("it is opened") { tuned("other2") }
        repeat(3) {
            stop(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)
            assertFalse(vm.state.value.reopening)
        }
        stop(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)
        assertTrue(vm.state.value.reopening)
    }

    @Test
    fun `Pause and a new place count while a film is waited for`() {
        startFilm(1_300_000)
        stop()
        waitFor("at once the first time") { filmOpened == 2 }
        stop()
        assertTrue(vm.state.value.retrying)
        vm.pause()
        vm.player.seekTo(1_400_000)
        waitFor("it is opened again") { filmOpened == 3 }
        assertFalse("paused", vm.player.playWhenReady)
        assertEquals(1_400_000L, vm.player.currentPosition)
        // Another failure does not start it.
        stop()
        waitFor("and again") { filmOpened == 4 }
        assertFalse("still paused", vm.player.playWhenReady)
        vm.togglePlayPause()
        assertTrue(vm.player.playWhenReady)
    }

    @Test
    fun `OK does not pause a channel that loads, and tries at once what is tried again`() {
        vm.start(PlaybackSession.Live(channels[1], channels), null)
        waitFor("it is opened") { tuned("other2") }
        vm.togglePlayPause()
        assertTrue("still to play", vm.player.playWhenReady)
        val opened = { routes.count("GET", "/live.m3u8") }
        // Until the pause is a long one.
        repeat(4) { val n = opened(); stop(); waitFor("opened again") { opened() > n } }
        val before = opened()
        stop()
        assertTrue(vm.state.value.reopening)
        val pressedAt = android.os.SystemClock.elapsedRealtime()
        vm.togglePlayPause()
        waitFor("at once") { opened() > before }
        assertTrue(vm.player.playWhenReady)
        assertTrue("not after 10 s", android.os.SystemClock.elapsedRealtime() - pressedAt < 9_000)
    }

    @Test
    fun `OK pauses a film that loads, but tries at once one that is tried again`() {
        startFilm(1_300_000)
        vm.togglePlayPause()
        assertFalse(vm.player.playWhenReady)
        vm.togglePlayPause()
        stop()
        waitFor("opened again") { filmOpened == 2 }
        stop()
        vm.togglePlayPause()
        assertTrue(vm.player.playWhenReady)
        waitFor("tried again") { filmOpened == 3 }
        assertEquals(1_300_000L, vm.player.currentPosition)
    }

    @Test
    fun `a film's link is asked for again while the server is away`() {
        var asked = 0
        routes.get("/api/v2/movie-link") { if (++asked < 3) json("{}", 503) else json("""{"js":{"cmd":"/api/proxy?t=1"}}""") }
        vm.start(PlaybackSession.Movie(MediaItem(id = "m1", name = "The Film"), "f1", null), 1_300_000)
        waitFor("the film is opened") { routes.count("GET", "/api/proxy") > 0 }
        assertEquals(1_300_000L, vm.player.currentPosition)
        assertEquals(null, vm.state.value.error)
    }

    @Test
    fun `another app always gets a new link`() = runBlocking {
        vm.liveChannelRefresher = { it.copy(cmd = "/live.m3u8?t=new1") }
        val live = vm.prepareExternal(PlaybackSession.Live(channels[0], channels), null)
        assertTrue(live!!.first.url.endsWith("/live.m3u8?t=new1"))
        var links = 0
        routes.get("/api/v2/movie-link") { json("""{"js":{"cmd":"/api/proxy?t=${++links}"}}""") }
        val film = PlaybackSession.Movie(MediaItem(id = "m1", name = "The Film"), "f1", null)
        vm.prepareExternal(film, 0)
        assertTrue(vm.prepareExternal(film, 0)!!.first.url.endsWith("/api/proxy?t=2"))
    }
}
