package de.ytab.app

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import de.ytab.playback.PlaybackService

class MainActivity : ComponentActivity() {
    private val vm: MainModel by viewModels()
    private var pip by mutableStateOf(false)
    private val connection by lazy {
        MediaController.Builder(
                this,
                SessionToken(this, ComponentName(this, PlaybackService::class.java)),
            )
            .buildAsync()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        connection
        if (savedInstanceState == null) handle(intent)
        setContent {
            val options by vm.options.collectAsStateWithLifecycle()
            YTabTheme(options.theme) { Home(vm, pip, ::popup) }
        }
    }

    private fun handle(intent: Intent) {
        val link =
            when (intent.action) {
                Intent.ACTION_VIEW -> intent.dataString
                Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                else -> null
            }
        if (link != null) vm.acceptLink(link)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun popup() {
        val preview = vm.preview
        val portrait = preview?.portrait ?: (vm.session.value?.state?.value?.portrait == true)
        val ratio = if (portrait) Rational(9, 16) else Rational(16, 9)
        val params = PictureInPictureParams.Builder().setAspectRatio(ratio).build()
        if (runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)) {
            vm.full = false
            vm.expanded = true
            if (preview != null) vm.startPreview(preview) else vm.session.value?.mode(false)
        } else vm.message = getString(R.string.popup_unavailable)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pip = isInPictureInPictureMode
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean =
        vm.castPicker.volumeKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean =
        vm.castPicker.volumeKey(event) || super.onKeyUp(keyCode, event)

    override fun onDestroy() {
        MediaController.releaseFuture(connection)
        super.onDestroy()
    }
}
