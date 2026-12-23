package com.portalcast.tv.ui.player

import com.portalcast.tv.ui.Copy
import com.portalcast.tv.ui.series.EpisodeInfo
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.portalcast.tv.appContainer
import com.portalcast.tv.data.model.Channel
import com.portalcast.tv.data.model.MediaInfoReport
import com.portalcast.tv.data.model.downloadKey
import com.portalcast.tv.playback.SubtitleCue
import com.portalcast.tv.playback.SubtitleCues
import com.portalcast.tv.playback.SubtitlePrefs
import com.portalcast.tv.data.net.ApiError
import com.portalcast.tv.data.net.UserAgent
import com.portalcast.tv.playback.DefaultProgressReporter
import com.portalcast.tv.playback.LoadSituation
import com.portalcast.tv.playback.PlaybackHolder
import com.portalcast.tv.playback.PlaybackSession
import com.portalcast.tv.playback.PlayerFactory
import com.portalcast.tv.playback.StreamTries
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class PlayerStatus { Loading, Buffering, Playing, Paused, Ended }

data class PlayerUiState(
    val session: PlaybackSession? = null,
    val status: PlayerStatus = PlayerStatus.Loading,
    /** Readable failure for the error panel; null while playback is healthy. */
    val error: String? = null,
    val positionMs: Long = 0L,
    /** Left/Right held: where the bar is being moved to; the player seeks there on release. */
    val scrubMs: Long? = null,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    /** The info overlay / channel banner is shown; auto-hides 4 s after the last key. */
    val overlayVisible: Boolean = true,
    /** A 429 was seen by the load policy and ExoPlayer is backing off. */
    val rateLimited: Boolean = false,
    /** Live: the channel picked with up/down that will load once the 800 ms debounce elapses. */
    val pendingChannel: Channel? = null,
    /** Episode: near its end (nextEpisodeWindowMs) and there is a next one. */
    val showNextEpisode: Boolean = false,
    val nextEpisodeLoading: Boolean = false,
    /** A 401/403 is being handled by re-resolving the stream. */
    val reauthorizing: Boolean = false,
    /** A live stream ended by itself and is opened again in a moment. */
    val reopening: Boolean = false,
    /** What failed is tried again by itself. */
    val retrying: Boolean = false,
    /** What the decoder is actually playing, e.g. "1080p · 23.976 fps · H.264"; null until known. */
    val videoStats: String? = null,
    /** Downloaded-subtitle line on screen now (app-rendered); null = none. */
    val subtitleText: String? = null,
    /** Viewer's timing offset for downloaded subtitles of this title (+ later, − earlier). */
    val subtitleDelayMs: Long = 0L,
    /** Downloaded subtitles are loaded for this title. */
    val externalSubtitles: Boolean = false,
    /** Subtitles side panel; null = closed. */
    val subtitlePanel: SubtitlePanelState? = null,
) {
    val isLive: Boolean get() = session is PlaybackSession.Live
    val nextEpisodeTitle: String? get() = (session as? PlaybackSession.Episode)?.let { s ->
        val ep = s.nextEpisode ?: return@let null
        val index = s.siblings.indexOfFirst { it.id == ep.id }.coerceAtLeast(0)
        "E${EpisodeInfo.number(ep, index)} · ${EpisodeInfo.title(ep, index)}"
    }
}

/**
 * Owns the ExoPlayer for the player route so an Activity recreation does not
 * restart playback. Input arrives through [PlaybackHolder]; the screen only
 * forwards key presses and renders [state].
 *
 * Error handling (contract §5): the load policy makes 401/403 fatal at once;
 * [onPlayerError] then re-resolves exactly once — VOD via
 * `StreamResolver.resolve(forceRefresh = true)` and a seek back to the last
 * position, Live via [liveChannelRefresher] (the caller refetches `/api/v2/channels`
 * and hands back the channel with a fresh `cmd`). A second refusal shows the error
 * panel. Everything else that may pass is tried again: loads quietly inside ExoPlayer
 * (PortalcastLoadErrorPolicy); a stream that ends or gets stuck, and Live TV whose loads are
 * used up, in [openAgain] by the rule of [StreamTries].
 */
class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val container = app.appContainer
    private val resolver = container.streamResolver
    private val reporter = container.progressReporter
    private val seriesRepository = container.seriesRepository
    private val factory = PlayerFactory(app, container.mediaClient, UserAgent.value)

    /** Read on the player's own thread. */
    @Volatile private var situation = LoadSituation()

    val player: ExoPlayer = factory.create({ situation }) { code, delayMs ->
        val isTriedAgain = delayMs != C.TIME_UNSET
        _state.update { it.copy(retrying = isTriedAgain, rateLimited = if (code == 429) isTriedAgain else it.rateLimited) }
    }

    /**
     * Optional: given the channel whose stream answered 401/403, refetch the channel
     * list and return the same channel with a new `cmd` (null = could not). Set by the
     * screen from its caller; without it a live auth failure shows the error panel.
     */
    @Volatile var liveChannelRefresher: (suspend (Channel) -> Channel?)? = null

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _navigateBack = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val navigateBack: SharedFlow<Unit> = _navigateBack.asSharedFlow()

    private var session: PlaybackSession? = null
    private var loadJob: Job? = null
    private var hideOverlayJob: Job? = null
    private var channelSwitchJob: Job? = null
    private var pendingIndex = -1
    /** Where [session] was asked to start, or the viewer went since; null: where the account left it. */
    private var startMs: Long? = null
    private var tries = StreamTries()
    /** Since when the picture stands still; null: it does not. */
    private var stillSince: Long? = null
    /** When Live TV fell behind lately. */
    private val behindAt = ArrayDeque<Long>()
    private var completed = false
    private var exitFlushed = false
    /** The app is off screen (onAppHidden / onAppShown), since [hiddenAt] (elapsed ms). */
    private var hidden = false
    private var hiddenAt = 0L
    private var tickJob: Job? = null
    /** Off screen for [STALE_AFTER_MS]: the player lets go of what it holds. */
    private var letGoJob: Job? = null

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (stillSince == null) stillSince = now()
                    _state.update { if (it.status == PlayerStatus.Loading) it else it.copy(status = PlayerStatus.Buffering) }
                }
                Player.STATE_READY -> {
                    tries.plays(now())
                    stillSince = null
                    situation = situation.copy(hasPlayed = true, isOpenedAgain = false)
                    _state.update {
                        it.copy(
                            status = if (player.playWhenReady) PlayerStatus.Playing else PlayerStatus.Paused,
                            error = null, rateLimited = false, reauthorizing = false, reopening = false, retrying = false,
                        )
                    }
                    scheduleOverlayHide()
                }
                Player.STATE_ENDED -> onEnded()
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (player.playbackState != Player.STATE_READY) return
            _state.update { it.copy(status = if (isPlaying) PlayerStatus.Playing else PlayerStatus.Paused) }
            if (isPlaying) scheduleOverlayHide() else showOverlay(autoHide = false)
        }

        override fun onPlayerError(error: PlaybackException) = handleError(error)

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = onVideoFormat()
        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) = onVideoFormat()
    }

    // ---- subtitles -------------------------------------------------------------------
    // Downloaded (online) subtitles are parsed and drawn by the app so their timing can be
    // moved both ways; built-in tracks are selected in ExoPlayer and drawn by PlayerView.
    private val subtitlePrefs = SubtitlePrefs(app)
    private var cues: List<SubtitleCue> = emptyList()
    private var subtitleJob: Job? = null
    private var subtitleKey: String? = null
    // Kept while this title plays (the popup's own state goes when it closes): reopening it shows
    // the last results, the ones that did not load marked and the one on ticked.
    private var lastResults: List<com.portalcast.tv.data.model.SubtitleResult>? = null
    private var failedSubs: Set<String> = emptySet()
    private var drawn: DrawnSubtitle? = null
    private val activeOnlineKey: String? get() = drawn?.onlineKey
    /** Release name and search language of the online subtitle on, for the "kept" report. */
    private var activeOnlineLabel: String? = null
    private var activeOnlineLang: String? = null

    // The online subtitle kept on (owner 2026-11-04): once it has stayed on for a good part of the
    // title, with its timing left alone for a while, the server is told it is the right file.
    private var keptWatchKey: String? = null
    private var keptWatchMs = 0L
    private var keptDelaySettledMs = 0L
    private var keptReported: Pair<String, Long>? = null

    /** "movie:<id>" / "episode:<id>" for movies and episodes; null for live. */
    private fun titleKey(s: PlaybackSession?): String? = when (s) {
        is PlaybackSession.Movie -> "movie:" + (s.item.catalogId?.removePrefix("movie_") ?: s.item.streamId?.takeIf { it.isNotBlank() } ?: s.item.rawId)
        is PlaybackSession.Episode -> "episode:" + s.episode.id
        else -> null
    }

    private fun resetSubtitlesFor(target: PlaybackSession) {
        subtitleJob?.cancel()
        cues = emptyList()
        val key = titleKey(target)
        subtitleKey = key
        lastResults = null
        failedSubs = emptySet()
        drawn = null
        keptReported = null
        val delay = key?.let { subtitlePrefs.delayMs(it) } ?: 0L
        _state.update { it.copy(subtitleText = null, subtitleDelayMs = delay, externalSubtitles = false, subtitlePanel = null) }
        // Bring back the online subtitle chosen last time for this title.
        val subId = key?.let { subtitlePrefs.subtitleId(it) } ?: return
        viewModelScope.launch { loadOnlineSubtitle(subId, label = null, remember = false) }
    }

    /** Opens the subtitles popup (CC button), or the audio one when [audioOnly] (speaker button). */
    fun openSubtitlePanel(audioOnly: Boolean = false) {
        if (session == null || session is PlaybackSession.Live) return
        hideOverlayJob?.cancel()
        _state.update {
            it.copy(
                overlayVisible = true,
                subtitlePanel = (it.subtitlePanel ?: SubtitlePanelState(language = subtitlePrefs.language, query = defaultSubtitleQuery(),
                    results = lastResults, failed = failedSubs))
                    .copy(audioOnly = audioOnly, embedded = embeddedTracks(), audio = audioTracks())
                    .showing(drawn),
            )
        }
        if (!audioOnly) loadFileSubtitles()
    }

    /**
     * The control row under the progress bar has focus: the overlay stays up (a hide would take
     * the focused button away and leave the remote dead) until the screen hands focus back.
     */
    var controlsActive = false
        set(value) {
            field = value
            if (value) hideOverlayJob?.cancel() else scheduleOverlayHide()
        }

    /** Hides the overlay now (the controls timed out; the screen moved focus back first). */
    fun hideOverlay() {
        hideOverlayJob?.cancel()
        if (player.isPlaying) _state.update { it.copy(overlayVisible = false) }
    }

    /** "English · 5.1 · DTS" for each audio track. */
    private fun audioTracks(): List<TextTrackOption> {
        val out = ArrayList<TextTrackOption>()
        player.currentTracks.groups.forEachIndexed { gi, g ->
            if (g.type != C.TRACK_TYPE_AUDIO) return@forEachIndexed
            for (ti in 0 until g.length) {
                val f = g.getTrackFormat(ti)
                val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }?.let { java.util.Locale(it).displayLanguage }
                val channels = when (f.channelCount) {
                    1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"
                    else -> if (f.channelCount > 0) "${f.channelCount} ch" else null
                }
                val codec = audioCodecName(f.sampleMimeType)
                val label = listOfNotNull(f.label?.takeIf { it.isNotBlank() } ?: lang ?: "Track ${out.size + 1}", channels, codec)
                    .joinToString("  ·  ")
                out += TextTrackOption("$gi:$ti", if (g.isTrackSupported(ti)) label else "$label (not supported)", g.isTrackSelected(ti))
            }
        }
        return out
    }

    private fun audioCodecName(mime: String?): String? = when (mime) {
        androidx.media3.common.MimeTypes.AUDIO_AAC -> "AAC"
        androidx.media3.common.MimeTypes.AUDIO_AC3 -> "Dolby Digital"
        androidx.media3.common.MimeTypes.AUDIO_E_AC3, androidx.media3.common.MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus"
        androidx.media3.common.MimeTypes.AUDIO_TRUEHD -> "TrueHD"
        androidx.media3.common.MimeTypes.AUDIO_DTS, androidx.media3.common.MimeTypes.AUDIO_DTS_HD, androidx.media3.common.MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
        androidx.media3.common.MimeTypes.AUDIO_OPUS -> "Opus"
        androidx.media3.common.MimeTypes.AUDIO_MPEG -> "MP3"
        androidx.media3.common.MimeTypes.AUDIO_FLAC -> "FLAC"
        else -> null
    }

    fun selectAudioTrack(id: String) {
        val (gi, ti) = id.split(":").map { it.toInt() }
        val group = player.currentTracks.groups.getOrNull(gi) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, listOf(ti)))
            .build()
        closeSubtitlePanel()
    }

    fun closeSubtitlePanel() {
        _state.update { it.copy(subtitlePanel = null) }
        scheduleOverlayHide()
    }

    private fun embeddedTracks(): List<TextTrackOption> {
        val out = ArrayList<TextTrackOption>()
        player.currentTracks.groups.forEachIndexed { gi, g ->
            if (g.type != C.TRACK_TYPE_TEXT) return@forEachIndexed
            for (ti in 0 until g.length) {
                val f = g.getTrackFormat(ti)
                val name = f.label?.takeIf { it.isNotBlank() }
                    ?: f.language?.let { java.util.Locale(it).displayLanguage.takeIf { d -> d.isNotBlank() } }
                    ?: "Track ${out.size + 1}"
                out += TextTrackOption("$gi:$ti", name, g.isTrackSelected(ti))
            }
        }
        return out
    }

    fun subtitlesOff() {
        clearOnline()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        closeSubtitlePanel()
    }

    fun selectEmbeddedSubtitle(id: String) {
        val (gi, ti) = id.split(":").map { it.toInt() }
        val group = player.currentTracks.groups.getOrNull(gi) ?: return
        clearOnline()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, listOf(ti)))
            .build()
        closeSubtitlePanel()
    }

    private fun clearOnline() {
        subtitleJob?.cancel()
        cues = emptyList()
        drawn = null
        subtitleKey?.let { subtitlePrefs.setSubtitleId(it, null) }
        _state.update { it.copy(subtitleText = null, externalSubtitles = false) }
    }

    fun cycleSubtitleLanguage() {
        val langs = SubtitlePrefs.LANGUAGES.map { it.first }
        val next = langs[(langs.indexOf(subtitlePrefs.language) + 1).mod(langs.size)]
        subtitlePrefs.language = next
        lastResults = null
        _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(language = next, results = null, message = null)) } ?: st }
    }

    /** The search the panel starts with: "Title (2010)" for a film, "Show S01E02" for an episode. */
    private fun defaultSubtitleQuery(): String = when (val s = session) {
        is PlaybackSession.Movie -> listOfNotNull(s.item.displayTitle, s.item.displayYear?.takeIf { it.isNotBlank() }?.let { "($it)" }).joinToString(" ")
        is PlaybackSession.Episode -> {
            val idx = s.siblings.indexOfFirst { it.id == s.episode.id }.coerceAtLeast(0)
            val ep = EpisodeInfo.number(s.episode, idx)
            buildString {
                append(s.series.displayTitle)
                if (s.seasonNumber != null && ep != null) append(" S%02dE%02d".format(s.seasonNumber, ep))
            }
        }
        else -> ""
    }

    /** The stream playing (its `t` token names the file for the subtitle search and media info). */
    private var streamUrl: String? = null
    private fun streamToken(): String? = streamUrl?.let { runCatching { android.net.Uri.parse(it).getQueryParameter("t") }.getOrNull() }

    /** The subtitle files beside a library video, shown first in the panel. */
    private fun loadFileSubtitles() {
        val url = streamUrl ?: return
        val t = streamToken() ?: return
        // `lib=1`: a Jellyfin file played straight from Jellyfin (it still carries this server's token).
        if (!url.contains("/api/local/") && !Regex("[?&]lib=1(&|$)").containsMatchIn(url)) return
        viewModelScope.launch {
            val files = runCatching { container.api.mediaInfo(t).external }.getOrDefault(emptyList()).filter { it.url.startsWith("/api/") }
            _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(files = files)) } ?: st }
        }
    }

    fun pickFileSubtitle(f: com.portalcast.tv.data.model.FileSubtitle) {
        viewModelScope.launch {
            val text = runCatching { container.api.fetchText(f.url.removePrefix("/")).use { it.string() } }.getOrNull()
            showCues(text, DrawnSubtitle("File · ${f.label}", fileUrl = f.url), rememberId = null)
        }
    }

    /**
     * One press: the top result (made for this file first, Jellyfin's first) is loaded and
     * shown; when it cannot be downloaded the next ones are tried, up to [BEST_MATCH_TRIES]
     * (owner 2026-11-04: OpenSubtitles' downloads failed and each try said "Try another").
     */
    fun addBestMatch() {
        val panel = _state.value.subtitlePanel ?: return
        if (panel.bestBusy || panel.searching || panel.loadingFile != null) return
        // "Finding…" until a file is on or all tries failed (it went back to "Best match" after the
        // search, while the tries were still running).
        _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(bestBusy = true, message = null)) } ?: st }
        viewModelScope.launch {
            val results = runSearch()
            if (results != null) lastResults = results
            _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(results = results,
                message = if (results != null && results.isEmpty()) "Nothing found for this search." else it.message)) } ?: st }
            var loaded = false
            for (r in bestMatchOrder(results.orEmpty(), failedSubs).take(BEST_MATCH_TRIES)) {
                if (loadOnlineSubtitle(r.downloadKey, label = r.releaseName, remember = true, reportFailure = false, keptDelayMs = r.sharedDelay())) { loaded = true; break }
            }
            _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(bestBusy = false,
                message = if (!loaded && !results.isNullOrEmpty())
                    "None of the top matches loaded." + if (st.externalSubtitles) " Your current subtitles stay on." else " Try one from the list."
                else it.message)) } ?: st }
        }
    }

    fun setSubtitleQuery(q: String) {
        _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(query = q.take(200))) } ?: st }
    }

    fun searchOnlineSubtitles() {
        val s = session ?: return
        if (s is PlaybackSession.Live) return
        val typed = _state.value.subtitlePanel?.query?.takeIf { it.isNotBlank() } ?: defaultSubtitleQuery()
        if (parseSubtitleQuery(typed).title.isBlank()) return
        if (_state.value.subtitlePanel?.searching == true) return
        _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(searching = true, message = null)) } ?: st }
        viewModelScope.launch {
            val result = runCatching { searchNow() }
            result.getOrNull()?.let { lastResults = it.results }
            _state.update { st ->
                val p = st.subtitlePanel ?: return@update st
                result.fold(
                    onSuccess = { r ->
                        st.copy(subtitlePanel = p.copy(searching = false, results = r.results,
                            message = if (r.results.isEmpty()) "Nothing found. The server needs an OpenSubtitles API key for online search." else null))
                    },
                    onFailure = { st.copy(subtitlePanel = p.copy(searching = false, message = "Search failed: ${ApiError.from(it).message}")) },
                )
            }
        }
    }

    data class SearchQuery(val title: String, val year: String?, val season: Int?, val episode: Int?)

    private suspend fun searchNow(): com.portalcast.tv.data.model.SubtitleSearchResponse {
        val typed = _state.value.subtitlePanel?.query?.takeIf { it.isNotBlank() } ?: defaultSubtitleQuery()
        val (title, year, season, episode) = parseSubtitleQuery(typed)
        return container.api.searchSubtitles(title, year, season, episode, subtitlePrefs.language, streamToken())
    }

    /** The results, or null when the search failed (the message says why). */
    private suspend fun runSearch(): List<com.portalcast.tv.data.model.SubtitleResult>? =
        runCatching { searchNow().results }.onFailure { e ->
            _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(message = "Search failed: ${ApiError.from(e).message}")) } ?: st }
        }.getOrNull()

    fun pickOnlineSubtitle(r: com.portalcast.tv.data.model.SubtitleResult) {
        // One at a time: the rows stay enabled while a file loads (SubtitlePanel), so presses
        // during a load or Best match's tries are ignored here.
        val p = _state.value.subtitlePanel
        if (p != null && (p.loadingFile != null || p.bestBusy)) return
        viewModelScope.launch { loadOnlineSubtitle(r.downloadKey, label = r.releaseName, remember = true, keptDelayMs = r.sharedDelay()) }
    }

    /** The timing viewers who kept this one on used; null when nobody did. */
    private fun com.portalcast.tv.data.model.SubtitleResult.sharedDelay(): Long? = keptDelayMs.takeIf { kept > 0 }

    /** True when the subtitle was downloaded and is showing. */
    private suspend fun loadOnlineSubtitle(subId: String, label: String?, remember: Boolean, reportFailure: Boolean = true, keptDelayMs: Long? = null): Boolean {
        val lang = subtitlePrefs.language
        _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(loadingFile = subId)) } ?: st }
        val osFileId = subId.removePrefix("os:").takeIf { subId.startsWith("os:") }?.toLongOrNull()
        val text = runCatching { container.api.downloadSubtitle(subId, osFileId).use { it.string() } }.getOrNull()
        if (showCues(text, DrawnSubtitle("Online · ${label ?: "subtitle"}", onlineKey = subId), rememberId = if (remember) subId else null, reportFailure = false)) {
            activeOnlineLabel = label
            activeOnlineLang = lang
            // The timing others settled on, unless this viewer already set one for this title.
            if (keptDelayMs != null && keptDelayMs != 0L && _state.value.subtitleDelayMs == 0L) {
                val d = keptDelayMs.coerceIn(-60_000L, 60_000L)
                _state.update { it.copy(subtitleDelayMs = d) }
                subtitleKey?.let { subtitlePrefs.setDelayMs(it, d) }
            }
            if (subId in failedSubs) {
                failedSubs = failedSubs - subId
                _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(failed = failedSubs)) } ?: st }
            }
            return true
        }
        failedSubs = failedSubs + subId
        _state.update { st -> st.subtitlePanel?.let { p -> st.copy(subtitlePanel = p.copy(failed = failedSubs,
            message = if (reportFailure) subtitleFailureMessage(subId, showing = st.externalSubtitles, otherSources = otherSubtitleSources(p.results, failedSubs))
            else p.message)) } ?: st }
        return false
    }

    /** Draws a downloaded or file subtitle (app-rendered, so its timing can be shifted); false when [text] has none. */
    private fun showCues(text: String?, subtitle: DrawnSubtitle, rememberId: String?, reportFailure: Boolean = true): Boolean {
        val parsed = text?.let { SubtitleCues.parse(it) }.orEmpty()
        if (parsed.isEmpty()) {
            _state.update { st -> st.subtitlePanel?.let { st.copy(subtitlePanel = it.copy(loadingFile = null,
                message = if (reportFailure) "Couldn't load that subtitle. Try another." else it.message)) } ?: st }
            return false
        }
        // Online subtitles replace any built-in track.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        cues = parsed
        drawn = subtitle
        if (rememberId != null) subtitleKey?.let { subtitlePrefs.setSubtitleId(it, rememberId) }
        // Loaded: an earlier failure's message goes.
        _state.update { st ->
            st.copy(externalSubtitles = true,
                subtitlePanel = st.subtitlePanel?.copy(loadingFile = null, message = null)?.showing(subtitle))
        }
        subtitleJob?.cancel()
        subtitleJob = viewModelScope.launch {
            var last: String? = null
            while (isActive) {
                val cue = SubtitleCues.at(cues, player.currentPosition, _state.value.subtitleDelayMs)
                val text = cue?.text
                if (text != last) { last = text; _state.update { it.copy(subtitleText = text) } }
                delay(80)
            }
        }
        return true
    }

    fun adjustSubtitleDelay(deltaMs: Long) {
        val next = (_state.value.subtitleDelayMs + deltaMs).coerceIn(-60_000L, 60_000L)
        _state.update { it.copy(subtitleDelayMs = next) }
        subtitleKey?.let { subtitlePrefs.setDelayMs(it, next) }
        keptDelaySettledMs = 0L
    }

    /** Called each tick: reports the online subtitle kept on (see [keptThresholdMs]). */
    private fun trackKeptSubtitle(dur: Long) {
        val key = activeOnlineKey
        if (key != keptWatchKey) { keptWatchKey = key; keptWatchMs = 0L; keptDelaySettledMs = 0L }
        if (key == null || !player.isPlaying) return
        keptWatchMs += TICK_MS
        keptDelaySettledMs += TICK_MS
        val delay = _state.value.subtitleDelayMs
        if (keptWatchMs < keptThresholdMs(dur) || keptDelaySettledMs < KEPT_DELAY_SETTLED_MS) return
        if (keptReported == key to delay) return
        val t = streamToken() ?: return
        keptReported = key to delay
        val report = com.portalcast.tv.data.model.SubtitleKeptReport(key, activeOnlineLang ?: subtitlePrefs.language, delay, activeOnlineLabel)
        container.appScope.launch { runCatching { container.api.reportSubtitleKept(t, report).close() } }
    }

    fun resetSubtitleDelay() = adjustSubtitleDelay(-_state.value.subtitleDelayMs)

    // ---- measured video quality ------------------------------------------------------
    private var reportedKey: String? = null

    /** Shows what is decoded and reports it once per title so catalog badges are truthful. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun onVideoFormat() {
        val fmt = player.videoFormat ?: return
        val w = fmt.width.takeIf { it > 0 } ?: player.videoSize.width.takeIf { it > 0 } ?: return
        val h = fmt.height.takeIf { it > 0 } ?: player.videoSize.height.takeIf { it > 0 } ?: return
        val fps = fmt.frameRate.takeIf { it > 0f }?.let { Math.round(it * 1000.0) / 1000.0 }
        val codec = VideoStats.codecName(fmt.sampleMimeType, fmt.codecs)
        _state.update { it.copy(videoStats = VideoStats.describe(w, h, fps, codec)) }

        val s = session ?: return
        val (type, id) = when (s) {
            is PlaybackSession.Movie -> "movie" to (s.item.catalogId?.removePrefix("movie_") ?: s.item.streamId?.takeIf { it.isNotBlank() } ?: s.item.rawId)
            is PlaybackSession.Episode -> "episode" to s.episode.id
            is PlaybackSession.Live -> return
        }
        if (id.isBlank()) return
        val key = "$type:$id:${w}x$h:$fps"
        if (key == reportedKey) return
        reportedKey = key
        container.appScope.launch {
            runCatching { container.api.reportMediaInfo(MediaInfoReport(type, id, w, h, fps, codec)).close() }
        }
    }

    init {
        player.addListener(listener)
        startTicking()
    }

    /** Once a second while the app is on screen. */
    private fun startTicking() {
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            while (isActive) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    // ---- entry -----------------------------------------------------------------

    /** Idempotent: a recreated screen calling this with the same session does nothing. */
    fun start(session: PlaybackSession, resumeFromMs: Long?) {
        if (this.session == session && _state.value.error == null) return
        beginSession(session, resumeFromMs, forceRefresh = false)
    }

    private fun beginSession(newSession: PlaybackSession, resumeFromMs: Long?, forceRefresh: Boolean) {
        // With the last title still in the player, its position and length would count for this one.
        player.stop()
        player.clearMediaItems()
        session = newSession
        startMs = resumeFromMs
        completed = false
        tries = StreamTries()
        behindAt.clear()
        situation = LoadSituation(isLive = newSession.isLive)
        exitFlushed = false
        pendingIndex = -1
        channelSwitchJob?.cancel()
        _state.update {
            PlayerUiState(session = newSession, status = PlayerStatus.Loading, overlayVisible = true)
        }
        if (resumeFromMs != null) reporter.positionChosen(newSession)
        load(newSession, resumeFromMs, forceRefresh)
    }

    /** [plays]: false for a stream that failed while the viewer had it paused; opened again, it waits for them. */
    private fun load(target: PlaybackSession, resumeFromMs: Long?, forceRefresh: Boolean, plays: Boolean = true) {
        loadJob?.cancel()
        letGoJob?.cancel()
        _state.update { it.copy(videoStats = null) }
        resetSubtitlesFor(target)
        stillSince = null
        // Now, so that Pause pressed while it opens counts. Not while the app is off screen.
        player.playWhenReady = plays && !hidden
        val askedMs = startMs
        loadJob = viewModelScope.launch {
            val resume = resumeFromMs ?: if (target.isLive) null else reporter.resumePositionMs(target)
            val resolved = resolver.resolve(target, forceRefresh)
            if (session != target) return@launch
            resolved.fold(
                onSuccess = { stream ->
                    streamUrl = stream.url
                    player.setMediaItem(factory.mediaItem(stream))
                    // Moved by the viewer meanwhile: there.
                    val from = if (startMs != askedMs) startMs else resume
                    if (from != null && from > 0) player.seekTo(from)
                    // Live TV off screen waits for onAppShown to start downloading.
                    if (!(hidden && target.isLive)) player.prepare()
                    if (hidden && !target.isLive) letGoLater()
                    _state.update { it.copy(status = PlayerStatus.Loading, error = null) }
                },
                onFailure = { t ->
                    // The server is not there (a restart, the network): it may be in a moment.
                    val isAway = t is ApiError.Network || (t is ApiError.Http && t.code in 502..504)
                    if (isAway) openAgain(target, messageFor(t), resume) else fail(messageFor(t))
                },
            )
        }
    }

    /** [target] stopped or did not open: once more after a pause ([StreamTries]), or [message] when that was enough. */
    private fun openAgain(target: PlaybackSession, message: String, resumeFromMs: Long? = null, status: Int? = null) {
        val pause = tries.failed(now(), status, waitedMs = stillSince?.let { now() - it } ?: 0L) ?: return fail(message)
        situation = situation.copy(isOpenedAgain = true)
        _state.update { it.copy(status = PlayerStatus.Loading, reauthorizing = false, reopening = target.isLive, retrying = true) }
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            delay(pause)
            // Asked now: the viewer may have paused it or moved on the bar meanwhile.
            load(target, placeOf(target) ?: resumeFromMs, forceRefresh = false, plays = player.playWhenReady || hidden)
        }
    }

    /** Where a title is; null for Live TV, and when it never opened. */
    private fun placeOf(s: PlaybackSession): Long? = if (s.isLive) null else player.currentPosition.takeIf { it > 0 } ?: startMs

    private fun now() = android.os.SystemClock.elapsedRealtime()

    // ---- key actions ---------------------------------------------------------------

    fun togglePlayPause() {
        if (playsOrWill()) pause() else play()
    }

    private val isWaiting get() = _state.value.run { error == null && (status == PlayerStatus.Loading || status == PlayerStatus.Buffering) }
    private val isTryingAgain get() = isWaiting && _state.value.run { retrying || reopening }

    /**
     * OK pauses: it plays, or is a title that loads and will. Not Live TV that loads, which nobody means to pause,
     * nor what is being tried again: OK tries at once then ([play]); the Pause key does pause it.
     */
    fun playsOrWill(): Boolean = player.isPlaying || (isWaiting && !isTryingAgain && session?.isLive == false && player.playWhenReady)

    fun play() {
        if (player.playbackState == Player.STATE_IDLE || isTryingAgain) { retry(); return }
        if (player.playbackState == Player.STATE_ENDED) { player.seekTo(0); startMs = 0L }
        player.play()
        showOverlay()
    }

    fun pause() {
        player.pause()
        showOverlay(autoHide = false)
        flushAsync()
    }

    /**
     * The app left the screen (Home on the remote, another app). Nothing plays behind the
     * launcher (owner 2026-11-03): a movie or episode pauses where it is and saves the spot; live
     * TV stops downloading (the provider's connection is freed) and goes back to the live edge on
     * return. A stream still loading stays paused too ([load] checks [hidden]). After [STALE_AFTER_MS]
     * the player also lets go of the decoder, the connection and what it loaded ahead: [onAppShown]
     * asks for the stream again then anyway.
     */
    fun onAppHidden() {
        if (hidden) return
        hidden = true
        hiddenAt = now()
        tickJob?.cancel()
        val s = session ?: return
        if (s.isLive) { player.stop(); return }
        pause()
        letGoLater()
    }

    /** Counted from now, so also for a title opened while the app is off screen. */
    private fun letGoLater() {
        letGoJob?.cancel()
        letGoJob = viewModelScope.launch {
            delay(STALE_AFTER_MS)
            // Keeps the position. One that ended stays ended: stopped, it would count as one to open again.
            if (player.playbackState != Player.STATE_ENDED) player.stop()
        }
    }

    /**
     * Back in the app: playback carries on (owner 2026-11-03: coming back to a player that did
     * not play). After [STALE_AFTER_MS] away the stream is asked for again at the same spot:
     * a provider's link or connection left idle that long often no longer answers, which left
     * a black player. Live TV goes back to the live edge.
     */
    fun onAppShown() {
        if (!hidden) return
        hidden = false
        letGoJob?.cancel()
        startTicking()
        val s = session ?: return
        // Tries made before that say nothing about now.
        tries.reset()
        stillSince = null
        val away = now() - hiddenAt
        if (s.isLive) {
            if (_state.value.error != null || _state.value.reopening) { retry(); return }
            player.seekToDefaultPosition()
            player.prepare()
            player.playWhenReady = true
            return
        }
        if (_state.value.error != null || away > STALE_AFTER_MS || player.playbackState == Player.STATE_IDLE) {
            retry()
        } else {
            player.play()
        }
        showOverlay()
    }

    /** VOD only. */
    fun seekBy(deltaMs: Long) {
        val s = session ?: return
        if (s.isLive) { showOverlay(); return }
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: return
        val target = (player.currentPosition + deltaMs).coerceIn(0L, duration)
        player.seekTo(target)
        startMs = target
        _state.update { it.copy(positionMs = target) }
        showOverlay()
    }

    private var scrubStartMs = 0L
    private var scrubLastMs = 0L

    /**
     * Left/Right held (VOD): the bar moves without seeking, speeding up to a steady top speed
     * that depends on the title's length (scrubStepMs); [scrubRelease] seeks once. Each key repeat used to seek,
     * which rebuffered an IPTV stream at every step.
     */
    fun scrubHeld(forward: Boolean) {
        val s = session ?: return
        if (s.isLive) { showOverlay(); return }
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val from = _state.value.scrubMs
        if (from == null) {
            scrubStartMs = now
            scrubLastMs = now
            _state.update { it.copy(scrubMs = player.currentPosition) }
        } else {
            val delta = scrubStepMs(heldMs = now - scrubStartMs, sinceLastMs = now - scrubLastMs, durationMs = duration)
            scrubLastMs = now
            _state.update { it.copy(scrubMs = (from + if (forward) delta else -delta).coerceIn(0L, duration)) }
        }
        showOverlay()
    }

    /** The held key let go: one seek to where the bar is. False when nothing was being moved. */
    fun scrubRelease(): Boolean {
        val target = _state.value.scrubMs ?: return false
        player.seekTo(target)
        startMs = target
        _state.update { it.copy(scrubMs = null, positionMs = target) }
        showOverlay()
        return true
    }

    /** Live only: step through the session playlist; the switch happens after a pause in key presses (CHANNEL_SWITCH_DEBOUNCE_MS). */
    fun channelStep(delta: Int) {
        val s = session as? PlaybackSession.Live ?: return
        val playlist = s.playlist
        if (playlist.size < 2) { showOverlay(); return }
        val base = if (pendingIndex >= 0) pendingIndex else playlist.indexOfFirst { it.id == s.channel.id }.coerceAtLeast(0)
        pendingIndex = Math.floorMod(base + delta, playlist.size)
        val target = playlist[pendingIndex]
        _state.update { it.copy(pendingChannel = target) }
        showOverlay(autoHide = false)
        channelSwitchJob?.cancel()
        channelSwitchJob = viewModelScope.launch {
            delay(CHANNEL_SWITCH_DEBOUNCE_MS)
            switchToChannel(target, playlist)
        }
    }

    private fun switchToChannel(channel: Channel, playlist: List<Channel>) {
        val next = PlaybackSession.Live(channel, playlist)
        PlaybackHolder.start(next)
        beginSession(next, resumeFromMs = null, forceRefresh = false)
    }

    fun showOverlay(autoHide: Boolean = true) {
        _state.update { it.copy(overlayVisible = true) }
        if (autoHide) scheduleOverlayHide() else hideOverlayJob?.cancel()
    }

    fun toggleOverlay() {
        if (_state.value.overlayVisible) {
            hideOverlayJob?.cancel()
            _state.update { it.copy(overlayVisible = false) }
        } else showOverlay()
    }

    private fun scheduleOverlayHide() {
        hideOverlayJob?.cancel()
        hideOverlayJob = viewModelScope.launch {
            delay(OVERLAY_HIDE_MS)
            if (player.isPlaying && _state.value.pendingChannel == null && !controlsActive) _state.update { it.copy(overlayVisible = false) }
        }
    }

    /** "Next episode" button, or auto-advance on ended. */
    fun playNextEpisode() {
        val s = session as? PlaybackSession.Episode ?: return
        val next = s.nextEpisode ?: return
        if (_state.value.nextEpisodeLoading) return
        _state.update { it.copy(nextEpisodeLoading = true) }
        viewModelScope.launch {
            flushAsync()
            val found = seriesRepository.resolveEpisodeFile(s.series.id, s.seasonId, next.id)
            // The viewer left meanwhile: nothing starts behind them.
            if (exitFlushed) return@launch
            found.fold(
                onSuccess = { file ->
                    val fileId = file.id.ifBlank { next.id }
                    val nextSession = s.copy(episode = next, fileId = fileId)
                    PlaybackHolder.start(nextSession)
                    beginSession(nextSession, resumeFromMs = null, forceRefresh = false)
                },
                onFailure = { t ->
                    _state.update { it.copy(nextEpisodeLoading = false) }
                    fail("Could not load the next episode: ${messageFor(t)}")
                },
            )
        }
    }

    /** Error panel "Try again": re-resolve with a fresh token and continue from the last position. */
    fun retry() {
        val s = session ?: return
        val pos = placeOf(s)
        tries.reset()
        situation = situation.copy(isOpenedAgain = false)
        _state.update { it.copy(error = null, status = PlayerStatus.Loading, rateLimited = false, reopening = false, retrying = false) }
        load(s, pos, forceRefresh = true)
    }

    // ---- another player (playback/ExternalPlayer.kt) ----------------------------------

    /**
     * The stream and where to resume, for another app; null when the stream cannot be resolved. Always a
     * new link: the other app cannot ask for one when the server refuses it.
     */
    suspend fun prepareExternal(target: PlaybackSession, resumeFromMs: Long?): Pair<com.portalcast.tv.playback.ResolvedStream, Long?>? {
        val resume = resumeFromMs ?: if (target.isLive) null else reporter.resumePositionMs(target)
        val fresh = (target as? PlaybackSession.Live)?.let { live -> liveChannelRefresher?.invoke(live.channel)?.let { live.copy(channel = it) } }
        return resolver.resolve(fresh ?: target, forceRefresh = true).getOrNull()?.let { it to resume }
    }

    /** Back from the other app: where it says the viewer stopped is saved, as the built-in player would. */
    fun finishExternal(target: PlaybackSession, r: com.portalcast.tv.playback.ExternalPlayer.Result) {
        if (target.isLive) return
        val pos = r.positionMs ?: return
        val dur = r.durationMs ?: 0L
        container.appScope.launch {
            if (r.completed || (dur > 0 && pos.toDouble() / dur >= DefaultProgressReporter.COMPLETION_FRACTION)) reporter.markCompleted(target, dur)
            else reporter.flush(target, pos, dur)
        }
    }

    /** Back: persist the position (on a scope that outlives this ViewModel) and let the screen pop. */
    fun flushForExit() {
        if (exitFlushed) return
        exitFlushed = true
        val s = session ?: return
        val pos = player.currentPosition
        val dur = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        player.pause()
        if (!s.isLive && !completed) container.appScope.launch { reporter.flush(s, pos, dur) }
    }

    // ---- internals -------------------------------------------------------------------

    private fun tick() {
        val s = session ?: return
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        val buffered = player.bufferedPosition.coerceAtLeast(0L)
        val nearEnd = s is PlaybackSession.Episode && s.nextEpisode != null && dur > 0 && dur - pos <= nextEpisodeWindowMs(dur)
        _state.update {
            it.copy(positionMs = pos, durationMs = dur, bufferedMs = buffered, showNextEpisode = nearEnd, retrying = it.retrying && !player.isPlaying)
        }
        if (player.isPlaying) tries.plays(now())
        if (s.isLive) return
        trackKeptSubtitle(dur)
        if (player.isPlaying) reporter.onProgress(s, pos, dur)
        // Rewound after its end and playing: it is in progress again and can be finished once more.
        if (dur > 0 && completed && player.isPlaying && pos.toDouble() / dur < DefaultProgressReporter.COMPLETION_FRACTION) completed = false
        if (dur > 0 && !completed && pos.toDouble() / dur >= DefaultProgressReporter.COMPLETION_FRACTION) {
            completed = true
            viewModelScope.launch { reporter.markCompleted(s, dur) }
        }
    }

    private fun onEnded() {
        val s = session ?: return
        _state.update { it.copy(status = PlayerStatus.Ended, overlayVisible = true) }
        when (s) {
            is PlaybackSession.Live -> openAgain(s, Copy.Player.KEEPS_STOPPING)
            is PlaybackSession.Movie -> viewModelScope.launch { completeThen { _navigateBack.tryEmit(Unit) } }
            is PlaybackSession.Episode -> viewModelScope.launch {
                completeThen { if (s.nextEpisode != null) playNextEpisode() else _navigateBack.tryEmit(Unit) }
            }
        }
    }

    private suspend fun completeThen(block: () -> Unit) {
        val s = session ?: return
        if (!completed) {
            completed = true
            val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
            // Not waited for: storing it can take a while, and the outbox keeps the order.
            viewModelScope.launch { reporter.markCompleted(s, dur) }
        }
        block()
    }

    internal fun handleError(error: PlaybackException) {
        val s = session ?: return
        val code = PlayerFactory.httpStatusOf(error)
        // Live TV fell behind the server's playlist (slow device, long buffering): back to the live edge, nothing
        // to say. Only when that does not help is it a stream that stops.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            while (behindAt.isNotEmpty() && now() - behindAt.first() >= StreamTries.STEADY_MS) behindAt.removeFirst()
            if (behindAt.size < BEHIND_TRIES) {
                behindAt.addLast(now())
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
        }
        val isLoad = code != null || error.errorCode in LOADS_USED_UP
        if (code != 401 && code != 403 && isLoad && (situation.isOpenedAgain || (s.isLive && tries.hasPlayed))) {
            return openAgain(s, messageFor(error, code), status = code)
        }
        if (!isLoad && error.errorCode in OPENED_AGAIN) {
            return openAgain(s, if (s.isLive) Copy.Player.KEEPS_STOPPING else Copy.Player.NETWORK)
        }
        val pos = placeOf(s)
        val plays = player.playWhenReady || hidden
        if ((code == 401 || code == 403) && tries.mayAskAnew(now())) {
            _state.update { it.copy(reauthorizing = true, status = PlayerStatus.Loading) }
            when (s) {
                is PlaybackSession.Live -> {
                    val refresher = liveChannelRefresher
                    if (refresher == null) { fail("Channel authorization expired (HTTP $code). Reopen the channel."); return }
                    viewModelScope.launch {
                        val fresh = runCatching { refresher(s.channel) }.getOrNull()
                        // Another channel was picked meanwhile: that one plays.
                        if (session != s) return@launch
                        if (fresh?.cmd.isNullOrBlank()) { fail("Channel authorization expired (HTTP $code). Reopen the channel."); return@launch }
                        val playlist = s.playlist.map { if (it.id == fresh!!.id) fresh else it }
                        val next = PlaybackSession.Live(fresh!!, playlist)
                        session = next
                        PlaybackHolder.start(next)
                        _state.update { it.copy(session = next) }
                        load(next, null, forceRefresh = true, plays = plays)
                    }
                }
                else -> load(s, pos, forceRefresh = true, plays = plays)
            }
            return
        }
        fail(messageFor(error, code))
    }

    private fun fail(message: String) {
        channelSwitchJob?.cancel()
        _state.update { it.copy(error = message, status = PlayerStatus.Paused, overlayVisible = true, reauthorizing = false, reopening = false, retrying = false, rateLimited = false, pendingChannel = null, nextEpisodeLoading = false) }
    }

    private fun messageFor(t: Throwable, httpCode: Int? = null): String = when {
        t is ApiError.RateLimited || httpCode == 429 -> Copy.Player.TOO_MANY_REQUESTS
        t is ApiError.Network -> Copy.Player.NETWORK
        httpCode == 401 || httpCode == 403 -> Copy.Player.authExpired(httpCode)
        // The server answers 404 "Failed to fetch stream" / 500 "Failed to generate URL" when the
        // provider no longer serves this title or channel: say so in plain words.
        httpCode == 404 -> if (session is PlaybackSession.Live) Copy.Player.CHANNEL_UNAVAILABLE else Copy.Player.TITLE_UNAVAILABLE
        httpCode != null && httpCode >= 500 -> Copy.Player.providerFailed(httpCode)
        t is ApiError -> t.message ?: "Request failed"
        t is PlaybackException -> when (t.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> Copy.Player.NETWORK
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "The stream could not be parsed"
            else -> t.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase().replaceFirstChar { c -> c.uppercase() }
        }
        else -> t.message ?: "Playback failed"
    }

    private fun flushAsync() {
        val s = session ?: return
        if (s.isLive || completed) return
        val pos = player.currentPosition
        val dur = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        viewModelScope.launch { reporter.flush(s, pos, dur) }
    }

    override fun onCleared() {
        flushForExit()
        player.removeListener(listener)
        player.release()
        super.onCleared()
    }

    companion object {
        const val SEEK_STEP_MS = 10_000L
        /** Away longer than this, the stream is asked for again on return. */
        const val STALE_AFTER_MS = 30_000L
        /** "Best match" tries this many results when the first ones cannot be downloaded. */
        const val BEST_MATCH_TRIES = 5
        const val TICK_MS = 1_000L
        /** A changed timing counts once it has been left alone this long while playing. */
        const val KEPT_DELAY_SETTLED_MS = 60_000L

        /**
         * How long an online subtitle stays on, playing, before it counts as kept: at least a
         * quarter of the title (owner 2026-11-13; it was capped at 10 minutes), never under 3
         * minutes; 10 minutes when the length is unknown, as a quarter cannot be measured then.
         */
        fun keptThresholdMs(durationMs: Long): Long =
            if (durationMs > 0) maxOf(durationMs / 4, 3 * 60_000L) else 10 * 60_000L
        private val EPISODE_RE = Regex("""(?i)\bS(\d{1,4})\s*E(\d{1,4})\b""")
        private val YEAR_RE = Regex("""\((\d{4})\)""")

        /** "Dark S01E02" -> Dark, season 1, episode 2; "Heat (1995)" -> Heat, 1995. */
        fun parseSubtitleQuery(text: String): SearchQuery {
            val ep = EPISODE_RE.find(text)
            val yr = YEAR_RE.find(text)
            var title = text
            listOfNotNull(ep, yr).sortedByDescending { it.range.first }.forEach { title = title.removeRange(it.range) }
            return SearchQuery(
                title.replace(Regex("""\s+"""), " ").trim(),
                yr?.groupValues?.get(1),
                ep?.groupValues?.get(1)?.toIntOrNull(),
                ep?.groupValues?.get(2)?.toIntOrNull(),
            )
        }

        /**
         * Holding Left/Right: the bar starts at 30x and speeds up over 3 s to a top speed that
         * crosses the whole title in about 10 s (at least 120x), then stays there. A 2-hour film
         * tops out at 720x, 12 minutes a second (owner, 2026-10-25: 60x took 2 minutes of holding).
         */
        const val SCRUB_START_SPEED = 30f
        const val SCRUB_MIN_TOP_SPEED = 120f
        const val SCRUB_CROSS_MS = 10_000L
        const val SCRUB_RAMP_MS = 3_000L

        /** Top speed for a title of [durationMs]. */
        fun scrubTopSpeed(durationMs: Long): Float = maxOf(SCRUB_MIN_TOP_SPEED, durationMs.toFloat() / SCRUB_CROSS_MS)

        /** Video time to move for [sinceLastMs] of real time, [heldMs] into the hold. */
        fun scrubStepMs(heldMs: Long, sinceLastMs: Long, durationMs: Long): Long {
            val ramp = (heldMs.toFloat() / SCRUB_RAMP_MS).coerceIn(0f, 1f)
            // Eased in (ramp squared): the first second stays near the start speed, so short holds are precise.
            val speed = SCRUB_START_SPEED + (scrubTopSpeed(durationMs) - SCRUB_START_SPEED) * ramp * ramp
            // A late key repeat (a busy frame) never jumps more than a quarter second's worth.
            return (speed * sinceLastMs.coerceIn(0L, 250L)).toLong()
        }
        const val OVERLAY_HIDE_MS = 4_000L
        /**
         * Up/down tunes this long after the last press (a held key skips the channels between).
         * Each channel that settles opens a stream on the provider, so flipping at a normal pace
         * must not open every one on the way. The web app waits as long (useAppNavigation.ts).
         */
        const val CHANNEL_SWITCH_DEBOUNCE_MS = 800L
        /**
         * How long before the end the "Next episode" button shows: the last 5% of the episode,
         * kept between 30 s and 90 s (22-min sitcom ~66 s, 45-min drama 90 s). Was a flat 5 min,
         * a quarter of a sitcom. Playback still moves on by itself only when the episode ends.
         */
        fun nextEpisodeWindowMs(durationMs: Long): Long = (durationMs / 20).coerceIn(30_000L, 90_000L)
        /** Live TV goes back to the live edge without a word this often in a minute. */
        private const val BEHIND_TRIES = 3
        /** The server was not reached, and the load policy has tried for long enough. */
        private val LOADS_USED_UP = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
        /**
         * Errors a stream can have and still play when it is opened again: a playlist that stands still, Live TV
         * that fell behind, a player that got stuck. What cannot be decoded stays so.
         */
        private val OPENED_AGAIN = setOf(
            PlaybackException.ERROR_CODE_UNSPECIFIED,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )
    }
}
