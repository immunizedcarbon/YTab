@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.*
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import androidx.media3.common.C
import de.ytab.core.Library
import de.ytab.core.Transfer
import de.ytab.youtube.*
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** A cancelled worker may still be closing its files when JobScheduler starts its replacement. */
internal class TransferGate {
    private class Lane(val mutex: Mutex = Mutex(), var users: Int = 0)

    private val lanes = mutableMapOf<Int, Lane>()

    suspend fun run(id: Int, block: suspend () -> Unit) {
        val lane = synchronized(lanes) { lanes.getOrPut(id) { Lane() }.also { it.users++ } }
        try {
            lane.mutex.withLock { block() }
        } finally {
            synchronized(lanes) { if (--lane.users == 0) lanes.remove(id) }
        }
    }
}

private val transfers = TransferGate()

// UI and JobService share one process. Serialize selection and scheduling, not the file copies.
private val requests = Mutex()

private suspend fun <T> manage(block: suspend () -> T) =
    withContext(Dispatchers.IO) { requests.withLock { block() } }

private val rates = MutableStateFlow<Map<Int, Long>>(emptyMap())

/** Bytes per second over the last sampling interval. Never count restored partial files. */
fun downloadRate(id: Int) = rates.map { it[id] }.distinctUntilChanged()

internal data class TransferSample(val bytes: Long, val elapsedMs: Long) {
    fun rateSince(previous: TransferSample): Long {
        val duration = elapsedMs - previous.elapsedMs
        if (duration <= 0 || bytes <= previous.bytes) return 0L
        return (bytes - previous.bytes) * 1000 / duration
    }
}

private val Track.downloadLabel
    get() = label.ifBlank { language.orEmpty() }.ifBlank { null }

class Downloads(private val context: Context, private val db: Library) {
    private val jobs = context.getSystemService(JobScheduler::class.java)

    suspend fun reconcile() = manage {
        // A reboot may remove a user-initiated JobInfo. Retain the partial files for explicit
        // resume.
        for (id in db.unfinished()) {
            val job = db.transfer(id) ?: continue
            if (recover(job).state != "done" && jobs.getPendingJob(id) == null)
                db.updateActive(id, "paused")
        }
    }

    // The process may have stopped between publishing to MediaStore and committing the final size.
    private suspend fun recover(job: Transfer): Transfer {
        val uri = job.uri ?: return job
        if (job.state == "done") return job
        val file = job.copy(state = "done").localFile(context) ?: return job
        db.complete(job.jobId, uri, file.size)
        return job.copy(state = "done", bytes = file.size, total = file.size)
    }

    private suspend fun existing(
        wanted: DownloadVariant,
        tracks: List<Track> = emptyList(),
    ): Transfer? =
        db.variants(wanted.videoId, wanted.audioItag, wanted.videoItag)
            .filter { wanted.matches(it, tracks) }
            .map { recover(it) }
            .preferredDownload { it.localFile(context) != null }

    suspend fun add(streams: Streams, audio: Track, video: Track?): Int = manage {
        require(
            !streams.live && audio in streams.audio && (video == null || video in streams.videoOnly)
        )
        val wanted =
            Transfer(
                videoId = streams.video.id,
                title = streams.video.title,
                audioItag = audio.itag,
                language = audio.edition,
                videoItag = video?.itag,
                height = video?.height,
                audioBitrate = audio.bitrate,
                audioLabel = audio.downloadLabel,
            )
        val job =
            existing(wanted.variant, streams.audio)
                ?: wanted.copy(jobId = db.addTransfer(wanted).toInt())
        if (job.audioBitrate == null)
            db.quality(job.jobId, wanted.height, wanted.audioBitrate, wanted.audioLabel)
        schedule(job)
        job.jobId
    }

    suspend fun resume(id: Int) = manage {
        val job = db.transfer(id) ?: return@manage
        schedule(existing(job.variant) ?: return@manage)
    }

    private suspend fun schedule(job: Transfer) {
        val id = job.jobId
        if (job.state == "queued" || job.state == "running") return
        if (job.state == "done" && job.localFile(context) != null) return
        val request =
            JobInfo.Builder(id, ComponentName(context, TransferService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setUserInitiated(true)
                .build()
        // The requesting row can leave the viewport as soon as its state changes.
        nonCancellable {
            if (db.queue(id) == 0) return@nonCancellable
            if (runCatching { jobs.schedule(request) }.getOrNull() != JobScheduler.RESULT_SUCCESS)
                db.updateActive(id, "failed")
        }
    }

    suspend fun pause(id: Int) = manage {
        jobs.cancel(id)
        nonCancellable { db.updateActive(id, "paused") }
    }

    /** Old installations may still have several scheduled jobs for the same variant. */
    internal suspend fun claim(id: Int): Transfer? = manage {
        val job = db.transfer(id) ?: return@manage null
        if (existing(job.variant)?.jobId != id) {
            db.updateActive(id, "paused")
            return@manage null
        }
        if (db.updateActive(id, "running") == 0) return@manage null
        job
    }
}

class TransferService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val active = mutableMapOf<Int, Job>()
    private val slots = Semaphore(2)
    private val deps
        get() = (application as PlaybackHost).playback

    private val db
        get() = deps.db.library()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.jobId
        val title = getString(R.string.transfer_channel)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel("transfer", title, NotificationManager.IMPORTANCE_LOW)
            )
        val notification =
            Notification.Builder(this, "transfer")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setProgress(0, 0, true)
                .setOngoing(true)
                .build()
        setNotification(params, id + 100, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        val work =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    transfers.run(id) {
                        try {
                            slots.withPermit {
                                val job =
                                    Downloads(this@TransferService, db).claim(id)
                                        ?: return@withPermit
                                withContext(Dispatchers.IO) {
                                    TransferWorker(this@TransferService, deps).run(job)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            ensureActive()
                            db.updateActive(id, "failed")
                        }
                    }
                } finally {
                    if (active.remove(id, coroutineContext.job)) jobFinished(params, false)
                }
            }
        active[id] = work
        work.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params.jobId)?.cancel()
        val retry =
            params.stopReason != JobParameters.STOP_REASON_USER &&
                params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
        // An in-app cancellation is recorded by pause(). Never let a late callback pause a retry.
        if (params.stopReason == JobParameters.STOP_REASON_USER)
            deps.saves.launch {
                transfers.run(params.jobId) {
                    manage {
                        val jobs = getSystemService(JobScheduler::class.java)
                        if (jobs.getPendingJob(params.jobId) == null)
                            db.updateActive(params.jobId, "paused")
                    }
                }
            }
        return retry
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

private class TransferWorker(private val context: Context, private val deps: PlaybackDependencies) {
    private val library = deps.db.library()

    suspend fun run(job: Transfer) {
        val dir = context.noBackupFilesDir.resolve("transfers/${job.jobId}").apply { mkdirs() }
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val (streams, parts) =
                try {
                    val streams = deps.youtube.resolve(job.videoId)
                    require(!streams.live)
                    val audio =
                        requireNotNull(streams.audio.transferAudio(job.audioItag, job.language))
                    val video =
                        job.videoItag?.let { tag -> streams.videoOnly.first { it.itag == tag } }
                    val tracks = listOfNotNull(audio, video)
                    library.quality(job.jobId, video?.height, audio.bitrate, audio.downloadLabel)
                    val total = if (tracks.all { it.length > 0 }) tracks.sumOf { it.length } else 0L
                    var bytes = 0L
                    val parts = tracks.mapIndexed { index, track ->
                        val file = dir.resolve("$index.part")
                        val key = dir.resolve("$index.key")
                        if (
                            !key.exists() ||
                                key.readText() != track.cacheKey ||
                                file.length() > track.length
                        ) {
                            if (file.exists() && !file.delete())
                                throw IOException("Could not discard stale track")
                            key.writeText(track.cacheKey)
                        }
                        if (!file.exists() || file.length() != track.length) {
                            copy(track, file, job.jobId, bytes, total)
                        }
                        bytes += file.length()
                        file
                    }
                    library.progress(job.jobId, bytes, bytes)
                    streams to parts
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    val reason = e.terminalMediaError()
                    if (reason == ErrorKind.Unavailable) library.setUnavailable(job.videoId, true)
                    if (reason != null || ++retries > 2) throw e
                    delay(500L shl retries)
                    continue
                }
            // Publication is local. A full disk must never cause another network attempt.
            currentCoroutineContext().ensureActive()
            publish(streams, parts, job)
            dir.deleteRecursively()
            return
        }
    }

    private suspend fun copy(track: Track, file: File, id: Int, offset: Long, total: Long) =
        coroutineScope {
            val input = deps.cache.factory.createDataSource()
            val buf = ByteArray(128 * 1024)
            val start = file.length()
            val received = AtomicLong(start)
            library.progress(id, offset + start, total)
            // Sample on a timer so slow reads and stalled connections also update the display.
            val timer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var previous = TransferSample(start, SystemClock.elapsedRealtime())
                    while (isActive) {
                        delay(1000)
                        val sample = TransferSample(received.get(), SystemClock.elapsedRealtime())
                        val rate = sample.rateSince(previous)
                        rates.update { it + (id to rate) }
                        if (sample.bytes != previous.bytes)
                            library.progress(id, offset + sample.bytes, total)
                        previous = sample
                    }
                }
            try {
                input.open(track.dataSpec(start))
                file.outputStreamAppend().use { out ->
                    while (true) {
                        ensureActive()
                        val length = input.read(buf, 0, buf.size)
                        ensureActive()
                        if (length == C.RESULT_END_OF_INPUT) break
                        out.write(buf, 0, length)
                        received.addAndGet(length.toLong())
                    }
                }
            } finally {
                nonCancellable {
                    timer.cancelAndJoin()
                    rates.update { it - id }
                }
                input.close()
            }
            if (file.length() == 0L || track.length > 0 && file.length() != track.length)
                throw IOException("Incomplete transfer")
        }

    private fun File.outputStreamAppend() = java.io.FileOutputStream(this, true)

    private suspend fun publish(streams: Streams, parts: List<File>, job: Transfer) {
        val audio = job.videoItag == null
        val extension = if (audio) ".m4a" else ".mp4"
        val values =
            ContentValues().apply {
                put(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    job.title.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").take(110) + extension,
                )
                put(MediaStore.MediaColumns.MIME_TYPE, if (audio) "audio/mp4" else "video/mp4")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/YTab",
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        var pending = true
        try {
            // The pending row is seekable and invisible to other apps. No full-size staging MP4.
            val target = requireNotNull(resolver.openFileDescriptor(uri, "rw"))
            ParcelFileDescriptor.AutoCloseOutputStream(target).use {
                Remuxer.write(streams, parts, it)
            }
            currentCoroutineContext().ensureActive()
            val size =
                requireNotNull(resolver.openFileDescriptor(uri, "r")).use {
                    Remuxer.verify(it.fileDescriptor, parts.size)
                    it.statSize.also { bytes -> check(bytes > 0) }
                }
            manage {
                currentCoroutineContext().ensureActive()
                nonCancellable {
                    // Record the destination before it becomes visible outside YTab.
                    if (library.publishing(job.jobId, uri.toString()) == 0)
                        throw CancellationException("Transfer no longer running")
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    check(resolver.update(uri, values, null, null) == 1)
                    pending = false
                    library.complete(job.jobId, uri.toString(), size)
                }
            }
        } finally {
            if (pending) resolver.delete(uri, null, null)
        }
    }
}
