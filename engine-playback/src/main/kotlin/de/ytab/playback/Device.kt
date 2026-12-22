@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import de.ytab.youtube.Track

internal class Device(private val context: Context) {
    val network = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val memory = context.getSystemService(ActivityManager::class.java)
    private val codecs by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            !it.isEncoder && it.isHardwareAccelerated
        }
    }
    private val caps
        get() = network.getNetworkCapabilities(network.activeNetwork)

    val online
        get() = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    @Volatile
    var targetSeconds: Int = bufferTarget(caps)
        private set

    fun updateNetwork(capabilities: NetworkCapabilities) {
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

    fun mayPreloadVideo(): Boolean =
        !memory.isLowRamDevice &&
            !power.isPowerSaveMode &&
            !network.isActiveNetworkMetered &&
            network.restrictBackgroundStatus !=
                ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED &&
            !hot()

    fun hot(): Boolean {
        val headroom = runCatching { power.getThermalHeadroom(0) }.getOrNull()
        return headroom != null && headroom.isFinite() && headroom >= .85f
    }

    private fun supported(track: Track): Boolean {
        val mime = MimeTypes.getVideoMediaMimeType(track.codecs) ?: return false
        val height = track.height.coerceAtLeast(144)
        val width = track.width.takeIf { it > 0 } ?: ((height * 16 / 9 + 1) and -2)
        val rate = track.fps.coerceAtLeast(24)
        return codecs.any { decoder ->
            mime in decoder.supportedTypes &&
                runCatching {
                        val caps =
                            decoder.getCapabilitiesForType(mime).videoCapabilities
                                ?: return@runCatching false
                        val points = caps.supportedPerformancePoints
                        caps.areSizeAndRateSupported(width, height, rate.toDouble()) &&
                            (points.isNullOrEmpty() ||
                                points.any {
                                    it.covers(
                                        MediaCodecInfo.VideoCapabilities.PerformancePoint(
                                            width,
                                            height,
                                            rate,
                                        )
                                    )
                                })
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
