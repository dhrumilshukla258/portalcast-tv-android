package com.portalcast.tv.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import okhttp3.OkHttpClient

/** Told about every load error; called on the player's own thread. */
fun interface LoadErrorListener {
    /** [code]: the HTTP status, if there was one. [retryDelayMs] is `C.TIME_UNSET` when the error is about to surface as fatal. */
    fun onLoadError(code: Int?, retryDelayMs: Long)
}

/**
 * Builds the one ExoPlayer the player screen uses (plan decision #6).
 *
 * Network goes through [OkHttpDataSource] over the container's `mediaClient`, so
 * the User-Agent and redirect behaviour (live `proxy=0` 302s to the CDN) are the
 * client's, not ExoPlayer's, and no Bearer is ever attached to a stream request.
 * Never hand this factory the `apiClient`.
 */
@OptIn(UnstableApi::class)
class PlayerFactory(
    private val context: Context,
    private val mediaClient: OkHttpClient,
    private val userAgent: String,
) {
    fun create(situation: () -> LoadSituation, listener: LoadErrorListener): ExoPlayer {
        val http = OkHttpDataSource.Factory(mediaClient).setUserAgent(userAgent)
        val dataSource = DefaultDataSource.Factory(context, http)
        val mediaSources = DefaultMediaSourceFactory(dataSource)
            .setLoadErrorHandlingPolicy(PortalcastLoadErrorPolicy(listener, situation = situation))
        // The TV's own decoders first (passthrough to a soundbar keeps working); FFmpeg only for
        // audio the TV cannot decode, such as DTS or TrueHD in local library files.
        val renderers = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        return ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(mediaSources)
            .setLoadControl(DefaultLoadControl.Builder().setTargetBufferBytes(bufferBytes(Runtime.getRuntime().maxMemory())).build())
            .setHandleAudioBecomingNoisy(false)
            .build()
    }

    /** HLS gets an explicit mime type (the proxy URLs have no extension); progressive is sniffed. */
    fun mediaItem(stream: ResolvedStream): MediaItem = MediaItem.Builder()
        .setUri(stream.url)
        .apply { if (stream.isHls) setMimeType(MimeTypes.APPLICATION_M3U8) }
        .build()

    companion object {
        /** What Media3 takes for a stream with picture, sound and subtitles. */
        private const val MEDIA3_BUFFER_BYTES = 144L * 1024 * 1024
        private const val MIN_BUFFER_BYTES = 32L * 1024 * 1024

        /**
         * How much of a stream is loaded ahead, at most: two fifths of the app's heap ([maxHeapBytes]), where
         * ExoPlayer keeps it. Media3's own limit is 144 MB, on a TV that gives an app 192 MB. The 50 s it
         * loads ahead fit up to about 12 Mbit/s there; above that it is fewer seconds. At least 32 MB, but
         * never more than half of a small heap.
         */
        fun bufferBytes(maxHeapBytes: Long): Int =
            maxOf(maxHeapBytes / 5 * 2, minOf(MIN_BUFFER_BYTES, maxHeapBytes / 2)).coerceAtMost(MEDIA3_BUFFER_BYTES).toInt()

        /** The HTTP status buried in a player/loader exception chain, or null when it was not an HTTP failure. */
        fun httpStatusOf(t: Throwable?): Int? =
            generateSequence(t) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()?.responseCode
    }
}

/** What the load policy has to know of the stream being played. */
data class LoadSituation(
    val isLive: Boolean = false,
    /** A picture came. */
    val hasPlayed: Boolean = false,
    /** It stopped and is being opened again: whoever opens it counts the tries ([StreamTries]). */
    val isOpenedAgain: Boolean = false,
)

/**
 * A load that fails is tried again quietly while what is buffered plays on. When it gives up, the error becomes
 * fatal and reaches `Player.Listener.onPlayerError` once the buffer is used up.
 *
 * - 401/403: fatal at once; the screen asks for a new link (contract §5). Trying again would hammer the server
 *   with a dead token.
 * - what ExoPlayer itself never tries again (a file that cannot be read): fatal at once.
 * - before the first picture: the short row of [StreamTries].
 * - after it: the same pauses, but at most [MAX_PAUSE_MS], so that a part is still there when the network is
 *   back; for about a minute.
 * - Live TV, a part that is not there (404): it may come in a moment, so again after 1 and 2 s while the buffer
 *   plays; then fatal, and the channel is opened anew at its live edge.
 */
@OptIn(UnstableApi::class)
class PortalcastLoadErrorPolicy(
    private val listener: LoadErrorListener,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val situation: () -> LoadSituation,
) : DefaultLoadErrorHandlingPolicy() {
    private var failingSince = 0L
    private var lastFailure: Long? = null
    private var missing = 0

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val code = PlayerFactory.httpStatusOf(loadErrorInfo.exception)
        val isFinal = code == 401 || code == 403 || super.getRetryDelayMsFor(loadErrorInfo) == C.TIME_UNSET
        val isPart = loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MEDIA
        val delay = if (isFinal) C.TIME_UNSET else pauseMs(loadErrorInfo.errorCount, code, isPart)
        listener.onLoadError(code, delay)
        return delay
    }

    /** [errorCount] starts at 1 for each playlist and part, and again whenever some of a file came. */
    fun pauseMs(errorCount: Int, code: Int?, isPart: Boolean = false): Long {
        val at = now()
        if (errorCount <= 1) {
            failingSince = at
            missing = 0
        }
        // At once only the first time in a minute: parts that each fail once would be asked for twice without a pause.
        val isFirst = lastFailure?.let { at - it >= StreamTries.STEADY_MS } ?: true
        lastFailure = at
        val s = situation()
        if (s.isOpenedAgain) return C.TIME_UNSET
        if (code == 404) {
            missing++
            if (s.isLive && s.hasPlayed && isPart) return LIVE_PART_PAUSES_MS.getOrNull(missing - 1) ?: C.TIME_UNSET
            if (missing > StreamTries.MISSING_TRIES) return C.TIME_UNSET
        }
        val pause = StreamTries.pauseMs(errorCount - 1, at - failingSince, s.hasPlayed, MAX_PAUSE_MS.takeIf { s.hasPlayed } ?: Long.MAX_VALUE)
            ?: return C.TIME_UNSET
        return if (pause == 0L && !isFirst) 1_000L else pause
    }

    /** More than there ever are in a minute, so that the player does not see an error while there are tries left. */
    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 20

    companion object {
        const val MAX_PAUSE_MS = 5_000L
        private val LIVE_PART_PAUSES_MS = listOf(1_000L, 2_000L)
    }
}
