@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import de.ytab.cast.CastController
import de.ytab.core.LibraryDb
import de.ytab.core.Settings
import de.ytab.youtube.Youtube
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

interface PlaybackHost {
    val playback: PlaybackDependencies
}

class PlaybackDependencies(
    val youtube: Youtube,
    val db: LibraryDb,
    val settings: Settings,
    internal val context: Context,
) {
    internal val files =
        androidx.media3.datasource.DataSource.Factory {
            androidx.media3.datasource.ContentDataSource(context)
        }
    val cache by lazy { MediaCache(context, youtube.dataSourceFactory()) }
    val casting by lazy { CastController(context.applicationContext, cache.factory, youtube.relayClient) }
    val session = MutableStateFlow<Playback?>(null)
    internal val saves = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val progress = WatchProgress(db.library(), saves)
}

class PlaybackService : MediaSessionService() {
    private val dependencies
        get() = (application as PlaybackHost).playback

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var mediaSession: MediaSession
    private lateinit var device: Device
    private lateinit var playback: Playback
    private lateinit var audio: AudioManager
    private val route =
        AudioRoute(
            routed = {
                val devices =
                    try {
                        audio.getAudioDevicesForAttributes(AudioAttributes.DEFAULT.platformAudioAttributes)
                    } catch (_: SecurityException) {
                        // A restricted query must not bypass Media3's noisy-route protection.
                        emptyList()
                    }
                devices.takeIf { it.isNotEmpty() }
                    ?.filter { isListeningOutput(it.type, it.isSink) }
                    ?.mapTo(mutableSetOf()) { it.id }
            },
            connected = {
                audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapTo(mutableSetOf()) { it.id }
            },
            pause = { if (!playback.cast.active) playback.pauseLocal() },
        )
    private val outputs =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) = route.check()

            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
                route.check(removed.filter { it.isSink }.mapTo(mutableSetOf()) { it.id })
            }
        }
    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            private val access = PlaybackNetwork<Network, NetworkCapabilities> { caps ->
                device.updateNetwork(caps)
                if (device.online) playback.networkRestored()
                playback.refreshPreload()
            }

            override fun onAvailable(network: Network) {
                scope.launch { access.available(network) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                scope.launch {
                    access.capabilities(
                        network,
                        caps,
                        suspended = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
                    )
                }
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                scope.launch { access.blocked(network, blocked) }
            }

            override fun onLost(network: Network) {
                scope.launch { access.lost(network) }
            }
        }

    private val savings =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = playback.refreshPreload()
        }

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_ytab_notification)
            }
        )
        device = Device(this)
        val player =
            ExoPlayer.Builder(this)
                .setRenderersFactory(device.renderers())
                .setLoadControl(device.loadControl())
                .setSeekBackIncrementMs(10_000)
                .setSeekForwardIncrementMs(10_000)
                .build()
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
        val endpoint =
            QueuePlayer(
                player,
                { playback.next(autoplay = playback.state.value.wantsPlayback) },
                { play -> playback.setPendingPlay(play) },
                { playback.close() },
            )
        // Keep the transport slots free. Both endpoints already close the session on STOP.
        val close =
            CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setPlayerCommand(Player.COMMAND_STOP)
                .setCustomIconResId(R.drawable.ic_close_player)
                .setDisplayName(getString(R.string.close_player))
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build()
        mediaSession =
            MediaSession.Builder(this, endpoint)
                .setMediaButtonPreferences(listOf(close))
                .apply {
                    packageManager.getLaunchIntentForPackage(packageName)?.let {
                        setSessionActivity(
                            PendingIntent.getActivity(
                                this@PlaybackService,
                                0,
                                it,
                                PendingIntent.FLAG_IMMUTABLE,
                            )
                        )
                    }
                }
                .build()
        audio = getSystemService(AudioManager::class.java)
        // A null handler delivers device changes on the player's main thread.
        audio.registerAudioDeviceCallback(outputs, null)
        playback = Playback(player, dependencies, device, scope, mediaSession, endpoint, route)
        scope.launch {
            playback.state.collect {
                route.watch(it.wantsPlayback, playback.cast.active)
                endpoint.update(it)
            }
        }
        // Observe all app windows together. PiP remains STARTED and rotation skips a false stop.
        scope.launch {
            ProcessLifecycleOwner.get().lifecycle.currentStateFlow.collect { state ->
                playback.setVideoVisible(state.isAtLeast(Lifecycle.State.STARTED))
            }
        }
        dependencies.session.value = playback
        device.network.registerDefaultNetworkCallback(callback)
        registerReceiver(
            savings,
            IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
                addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
            },
            RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) =
        if (controllerInfo.isTrusted || controllerInfo.uid == applicationInfo.uid) mediaSession
        else null

    override fun onDestroy() {
        audio.unregisterAudioDeviceCallback(outputs)
        route.watch(wantsPlayback = false, casting = false)
        unregisterReceiver(savings)
        device.network.unregisterNetworkCallback(callback)
        dependencies.session.value = null
        playback.release()
        scope.cancel()
        mediaSession.release()
        super.onDestroy()
    }
}
