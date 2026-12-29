@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import de.ytab.youtube.Track
import java.util.concurrent.ConcurrentHashMap

// Validation probes can be disabled. Check for an explicit portal on an accessible route.
internal inline fun canRetryPlayback(hasCapability: (Int) -> Boolean) =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        !hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)

/** A new default network reports its capabilities before it reports access for this app. */
internal class PlaybackNetwork<N : Any, C : Any>(private val update: (C?) -> Unit) {
    private var active: N? = null
    private var usable: C? = null
    private var blocked = true

    fun available(network: N) {
        active = network
        usable = null
        blocked = true
        update(null)
    }

    fun capabilities(network: N, capabilities: C, suspended: Boolean) {
        if (network != active) return
        // A cellular network can keep its identity through a temporary loss of signal.
        usable = capabilities.takeUnless { suspended }
        if (!blocked) update(usable)
    }

    fun blocked(network: N, value: Boolean) {
        if (network != active) return
        blocked = value
        update(if (blocked) null else usable)
    }

    fun lost(network: N) {
        if (network != active) return
        active = null
        usable = null
        update(null)
    }
}

internal class Device(private val context: Context) {
    val network = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val memory = context.getSystemService(ActivityManager::class.java)
    private val codecs by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            !it.isEncoder && it.isHardwareAccelerated
        }
    }
    private val decoders = ConcurrentHashMap<String, List<MediaCodecInfo.VideoCapabilities>>()
    private var currentNetwork: NetworkCapabilities? = null

    val online
        get() = currentNetwork?.let { canRetryPlayback(it::hasCapability) } == true

    @Volatile
    var targetSeconds: Int = bufferTarget(currentNetwork)
        private set

    fun updateNetwork(capabilities: NetworkCapabilities?) {
        currentNetwork = capabilities
        targetSeconds = bufferTarget(capabilities)
    }

    private fun bufferTarget(network: NetworkCapabilities?) =
        when {
            memory.isLowRamDevice -> 20
            network?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 30
            (network?.linkDownstreamBandwidthKbps ?: 0) >= 15000 -> 40
            else -> 60
        }

    fun bandwidthEstimate() =
        androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context)
            .bitrateEstimate

    fun loadControl(): LoadControl {
        val maxBytes = (memory.memoryClass / 5).coerceIn(16, 96) * 1024 * 1024
        // Streaming and cached variants use the same thresholds to avoid a reset on handoff.
        return object :
            DefaultLoadControl(
                DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                10_000,
                10_000,
                60_000,
                60_000,
                1000,
                1000,
                2500,
                2500,
                maxBytes,
                false,
                false,
                0,
                false,
            ) {
            override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
                // Keep a first frame ready without buffering a full minute for a paused video.
                val seconds = if (parameters.playWhenReady) targetSeconds else 4
                return parameters.bufferedDurationUs < seconds * 1_000_000L &&
                    super.shouldContinueLoading(parameters)
            }
        }
    }

    fun renderers() =
        DefaultRenderersFactory(context).setEnableDecoderFallback(true).setMediaCodecSelector {
            mime,
            secure,
            tunnel ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunnel).filter {
                mime != MimeTypes.VIDEO_AV1 || it.hardwareAccelerated
            }
        }

    fun preloadAccess(): PreloadAccess {
        val active = currentNetwork ?: return PreloadAccess.Blocked
        if (
            !canRetryPlayback(active::hasCapability) ||
                !active.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                memory.isLowRamDevice ||
                power.isPowerSaveMode ||
                power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
                hot()
        )
            return PreloadAccess.Blocked
        if (active.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            return PreloadAccess.Unmetered
        return if (
            network.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        )
            PreloadAccess.Metered
        else PreloadAccess.Blocked
    }

    fun mayPrefetch() = preloadAccess() == PreloadAccess.Unmetered

    private var nextSample = 0L
    private var throttled = false

    // Thermal headroom is rate limited across all callers in the process.
    fun hot(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now >= nextSample) {
            val headroom = runCatching { power.getThermalHeadroom(0) }.getOrNull()
            throttled = headroom != null && headroom.isFinite() && headroom >= .85f
            nextSample = now + 10_000
        }
        return throttled
    }

    // Android copies codec capabilities on every query. Only dimensions and rate vary by rendition.
    private fun capabilities(mime: String) =
        decoders.computeIfAbsent(mime) {
            codecs.mapNotNull { decoder ->
                if (mime !in decoder.supportedTypes) return@mapNotNull null
                runCatching { decoder.getCapabilitiesForType(mime).videoCapabilities }.getOrNull()
            }
        }

    private fun supported(track: Track): Boolean {
        val mime = MimeTypes.getVideoMediaMimeType(track.codecs) ?: return false
        val height = track.height.coerceAtLeast(144)
        val width = track.width.takeIf { it > 0 } ?: ((height * 16 / 9 + 1) and -2)
        val rate = track.fps.coerceAtLeast(24)
        return capabilities(mime).any { caps ->
            runCatching {
                    if (!caps.areSizeAndRateSupported(width, height, rate.toDouble()))
                        return@runCatching false
                    val points = caps.supportedPerformancePoints
                    if (points.isNullOrEmpty()) return@runCatching true
                    val target = MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, rate)
                    points.any { it.covers(target) }
                }
                .getOrDefault(false)
        }
    }

    fun qualities(tracks: List<Track>): List<Track> {
        val hardware = tracks.filter(::supported)
        val available = hardware.ifEmpty { tracks.filterNot { it.codecs.startsWith("av01") } }
        return available
            .sortedWith(
                compareByDescending<Track> { it.height }
                    .thenByDescending { it.fps }
                    .thenBy {
                        when {
                            it.codecs.startsWith("av01") -> 0
                            it.codecs.startsWith("vp") -> 1
                            else -> 2
                        }
                    }
            )
            .distinctBy { it.height }
    }

    fun ladder(qualities: List<Track>, manual: Int): List<Track> {
        val screen = context.resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) }
        val cap = if (manual > 0) manual else maxOf(screen, 720)
        return qualities.filter { it.height <= cap }.ifEmpty { qualities.takeLast(1) }
    }
}
