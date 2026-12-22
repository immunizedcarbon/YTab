@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.app

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import de.ytab.core.*
import de.ytab.playback.*
import de.ytab.youtube.*

class AppContainer(context: Context) {
    val db = LibraryDb.create(context)
    val library = db.library()
    val groups = db.groups()
    val settings = Settings(context, groups)
    val backup = NewPipeBackup(context, db, settings)
    val youtube by lazy { Youtube(context) }
    val playback by lazy { PlaybackDependencies(youtube, db, settings, context) }
}

class YTab : Application(), PlaybackHost, SingletonImageLoader.Factory {
    val container by lazy { AppContainer(this) }
    override val playback
        get() = container.playback

    override fun newImageLoader(context: Context) =
        ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, .15).build() }
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { YoutubeHttp.client })) }
            .build()
}
