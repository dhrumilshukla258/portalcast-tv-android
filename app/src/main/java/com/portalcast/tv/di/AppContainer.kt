package com.portalcast.tv.di

import com.portalcast.tv.ui.components.IptvStatus
import java.io.File
import okhttp3.Cache
import android.app.Application
import com.portalcast.tv.BuildConfig
import com.portalcast.tv.data.net.AnswerVersions
import com.portalcast.tv.data.net.ApiService
import com.portalcast.tv.data.net.AppJson
import com.portalcast.tv.data.net.AuthInterceptor
import com.portalcast.tv.data.net.DynamicBaseUrlInterceptor
import com.portalcast.tv.data.net.TokenAuthenticator
import com.portalcast.tv.data.net.TokenRefresher
import com.portalcast.tv.data.repo.AuthRepository
import com.portalcast.tv.data.repo.DefaultAuthRepository
import com.portalcast.tv.data.repo.DefaultDiscoverRepository
import com.portalcast.tv.data.repo.DefaultLiveRepository
import com.portalcast.tv.data.repo.DefaultSeriesRepository
import com.portalcast.tv.data.repo.DefaultUserRepository
import com.portalcast.tv.data.repo.DefaultVodRepository
import com.portalcast.tv.data.repo.DiscoverRepository
import com.portalcast.tv.data.repo.LiveRepository
import com.portalcast.tv.data.repo.SeriesRepository
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.data.repo.VodRepository
import com.portalcast.tv.data.store.LocalPrefs
import com.portalcast.tv.data.store.SessionStore
import com.portalcast.tv.data.net.ServerClock
import com.portalcast.tv.data.store.UnsentProgress
import com.portalcast.tv.playback.DefaultProgressReporter
import com.portalcast.tv.playback.DefaultStreamResolver
import com.portalcast.tv.playback.ProgressReporter
import com.portalcast.tv.playback.StreamResolver
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.create
import java.util.concurrent.TimeUnit

/**
 * Manual dependency graph (plan decision #3). One instance per process, owned by
 * [com.portalcast.tv.PortalcastApp]. Order matters: stores → refresher → clients → api → repos.
 */
class AppContainer(app: Application) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val sessionStore = SessionStore(app, appScope)
    val localPrefs = LocalPrefs(app)
    /**
     * Server answers kept across restarts (data/repo/DiskCache.kt): pages opened before show at
     * once, then are checked with the server. Per user and server.
     */
    val pageStore = com.portalcast.tv.data.repo.DiskCache(
        java.io.File(app.filesDir, "page-cache"),
        com.portalcast.tv.data.net.AppJson,
        appScope,
        identity = { sessionStore.session.value?.user?.id?.let { "$it@${sessionStore.serverUrl.value}" } },
    )

    /** The last Home seen, shown at once on a cold start (ui/discover/HomeSnapshot.kt). */
    val homeSnapshots = com.portalcast.tv.ui.discover.HomeSnapshotStore(java.io.File(app.filesDir, "home-snapshots"), identity = { sessionStore.session.value?.user?.id?.let { "$it@${sessionStore.serverUrl.value}" } })
        .also { store ->
            // Signed out (or a new server): the saved Home and pages go, so the next viewer never
            // sees them.
            appScope.launch {
                var hadSession = false
                sessionStore.session.collect { s -> if (s != null) hadSession = true else if (hadSession) { store.clear(); pageStore.clear(); hadSession = false } }
            }
        }

    /** No interceptors: used by the refresher and by anything that must never trigger auth. */
    val bareClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    val tokenRefresher = TokenRefresher(sessionStore, bareClient)

    /**
     * JSON client. Redirects are NOT followed so the cold-cache 302 on the list
     * routes is observable (contract §3). Logging is BASIC only: HEADERS would
     * print the Bearer token and BODY would print credentials.
     */
    val apiClient: OkHttpClient = bareClient.newBuilder()
        // Answers the server marks cacheable (ETag + max-age: categories, filters, details,
        // Discover rows) are kept on disk: reused without asking within max-age, then
        // revalidated (an unchanged answer is a bodyless 304), and kept across app restarts.
        .cache(Cache(File(app.cacheDir, "http-api"), 50L * 1024 * 1024))
        // The IPTV status rides on every network answer (X-IPTV): no polling while in use.
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            response.header("X-IPTV")?.let { IptvStatus.report(it) }
            AnswerVersions.report(response)
            ServerClock.report(response)
            response
        }
        // Catalog reads carry the server's answer version (v=): cached for a year at that address.
        .addInterceptor { chain -> chain.proceed(AnswerVersions.pin(chain.request())) }
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(DynamicBaseUrlInterceptor(sessionStore))
        .addInterceptor(AuthInterceptor(sessionStore, tokenRefresher))
        .authenticator(TokenAuthenticator(tokenRefresher))
        .apply {
            if (BuildConfig.DEBUG) addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
        }
        .build()

    /**
     * Client for media (ExoPlayer) and images (Coil): follows redirects (live `proxy=0`
     * returns a 302 to the CDN) and sends no Bearer (stream URLs carry their own token).
     */
    val mediaClient: OkHttpClient = bareClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", com.portalcast.tv.data.net.UserAgent.value).build())
        }
        .build()

    val api: ApiService = Retrofit.Builder()
        .baseUrl(PLACEHOLDER_BASE_URL)
        .client(apiClient)
        .addConverterFactory(AppJson.asConverterFactory("application/json".toMediaType()))
        .build()
        .create()

    private val defaultAuthRepository = DefaultAuthRepository(api, sessionStore)
    val authRepository: AuthRepository = defaultAuthRepository
    private val defaultUserRepository = DefaultUserRepository(api, sessionStore)
    val userRepository: UserRepository = defaultUserRepository
    val liveRepository: LiveRepository = DefaultLiveRepository(api, userRepository, sessionStore, disk = pageStore)
    val vodRepository: VodRepository = DefaultVodRepository(api, sessionStore, disk = pageStore)
    val seriesRepository: SeriesRepository = DefaultSeriesRepository(api, sessionStore, disk = pageStore)
    val discoverRepository: DiscoverRepository = DefaultDiscoverRepository(api, vodRepository, seriesRepository, sessionStore, disk = pageStore)

    // ---- playback (Phase 1c) ----------------------------------------------------

    /** movie-link resolution + per-session URL cache; live plays `channel.cmd`. */
    val streamResolver: StreamResolver = DefaultStreamResolver(api, sessionStore).also { r ->
        r.directLive = { localPrefs.directLiveStreams.first() }
        r.newestChannel = liveRepository::newest
    }

    /** Contract 6.2 progress rows: 30 s cadence, two rows per episode, never for live. */
    /** The viewer's theme: this TV's last one, then the account's (ui/theme/ThemeSync.kt). */
    val themeSync = com.portalcast.tv.ui.theme.ThemeSync(localPrefs, authRepository, userRepository)
    private val unsentProgress = UnsentProgress(File(app.filesDir, "unsent-progress"), appScope) {
        sessionStore.session.value?.user?.id?.let { "$it@${sessionStore.serverUrl.value}" }
    }
    val progressReporter: ProgressReporter =
        DefaultProgressReporter(userRepository, sessionStore, seriesRepository, unsentProgress, appScope).also { r ->
            // Nothing on its way may be kept again after this.
            defaultAuthRepository.onSignOut = { r.outbox.forget(); unsentProgress.clear() }
            defaultUserRepository.beforeRemoval = r.outbox::settle
            // Each viewer's own: what the last run could not store goes out at their next start.
            appScope.launch {
                sessionStore.session.map { it?.user?.id }.distinctUntilChanged().collectLatest { id ->
                    if (id == null) r.outbox.forget() else r.outbox.resume()
                }
            }
        }

    companion object {
        /** Never actually contacted; [DynamicBaseUrlInterceptor] rewrites every request. */
        const val PLACEHOLDER_BASE_URL = "http://placeholder.invalid/"
    }
}
