package app.nubo.work

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.AtomicFile
import app.nubo.NuboApp
import app.nubo.api.ApiException
import app.nubo.app
import app.nubo.data.AccountState
import app.nubo.data.CameraUpload
import app.nubo.drive.NameRules
import app.nubo.drive.UploadSource
import app.nubo.util.FileType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Camera upload (DESIGN §9): a job that runs when MediaStore has new photos or videos under DCIM, on the
 * network type that the user allows. It uploads the media added after [CameraUpload.since], in the order
 * they were added, and keeps a mark of the last one, so that each item uploads once. Android removes the
 * GPS position from the files: the app does not ask for media location access.
 */
class CameraJob : JobService() {
    private var work: Job? = null

    /** Why the system stopped the run. Only the time limit counts as a try of the item (review 40). */
    @Volatile
    private var stopReason = JobParameters.STOP_REASON_UNDEFINED

    override fun onStartJob(params: JobParameters): Boolean {
        val a = app
        stopReason = JobParameters.STOP_REASON_UNDEFINED
        work = a.scope.launch {
            var again = false
            var stopped = false
            var more = false
            var active = false
            try {
                // The job can start the process: wait until the settings and the session are read from the disk.
                a.account.state.first { it != AccountState.Loading }
                val settings = a.prefs.value.camera
                val folder = settings.folder
                if (settings.enabled && folder != null && a.account.session != null && allowed(a, settings)) {
                    active = true
                    more = uploadNew(a, settings, folder)
                }
            } catch (e: CancellationException) {
                stopped = true
                throw e
            } catch (e: Exception) {
                // An account or folder problem: tell the user, and try again at the next new photo with no back-off
                // (review 38). A network or server problem: the system runs the job again with back-off.
                val problem = accountProblem(e)
                if (problem != null) {
                    a.notifier.cameraStopped(problem)
                    withContext(Dispatchers.IO) { a.cameraStatus.stopped(problem) }
                } else {
                    again = true
                }
            } finally {
                // After onStopJob the system runs the job again itself: no second schedule here.
                if (!stopped) {
                    jobFinished(params, again)
                    val now = a.prefs.value.camera
                    when {
                        again || !active -> Unit
                        more -> start(a, now)
                        else -> waitForMedia(a, now)
                    }
                }
            }
        }
        return true
    }

    /** The system stops the job (time limit, network lost): run it again later. */
    override fun onStopJob(params: JobParameters): Boolean {
        stopReason = params.stopReason
        work?.cancel()
        return true
    }

    /**
     * Uploads the pending media in order and moves the mark after each one. A file that cannot be read or has
     * a name that Filen refuses is skipped; any other error stops the run (the job runs again later). Returns
     * true when media wait at the end: more than one run takes, or new ones since the start of the run.
     */
    private suspend fun uploadNew(a: NuboApp, settings: CameraUpload, folder: String): Boolean {
        val began = SystemClock.elapsedRealtime()
        val mark = withContext(Dispatchers.IO) { Mark(a, folder, settings.videos) }
        val entries = withContext(Dispatchers.IO) { pending(a, settings, mark).take(MAX_PER_RUN) }
        var good = false
        // The "did not upload" list changed in this run: one notification at the end, with the count then.
        var listed = false
        try {
            for (entry in entries) {
                // A job has about 10 min. Stop before the time limit and run again at once: a time-out would grow
                // the back-off (review 83).
                if (SystemClock.elapsedRealtime() - began > RUN_MS) return true
                // An item that failed or ran out of job time MAX_TRIES times (a very large video) gives way, so
                // that it does not block every later photo (review 8). It is not backed up: the user sees it and
                // can try again.
                if (mark.spent(entry.id)) {
                    skip(a, entry)
                    listed = true
                    withContext(Dispatchers.IO) { mark.finish(entry) }
                    continue
                }
                // A cloud file with this name: the same photo (same size) is skipped, another file gets a free
                // name, because an upload with the same name replaces the cloud file (review 9, F-52).
                val name = a.drive.ops.freeName(folder, entry.name, entry.size)
                if (name == null) {
                    withContext(Dispatchers.IO) { mark.finish(entry) }
                    continue
                }
                val src = UploadSource(name, entry.mime, entry.modified, entry.taken) {
                    try {
                        a.contentResolver.openInputStream(entry.uri) ?: throw Unreadable()
                    } catch (_: FileNotFoundException) {
                        throw Unreadable()
                    } catch (_: SecurityException) {
                        throw Unreadable()
                    }
                }
                if (NameRules.problem(name) == null) {
                    val uploaded = try {
                        // The try counts just before the upload: a stop in freeName is not a try (review 40).
                        withContext(Dispatchers.IO + NonCancellable) { mark.attempt(entry.id) }
                        a.uploader.upload(folder, src) {}
                        true
                    } catch (_: Unreadable) {
                        false // deleted or moved since the query, or no longer readable: nothing to upload
                    } catch (e: CancellationException) {
                        // Wi-Fi lost, "Check now" or a setting change is not the item's fault; the time limit is (a
                        // very large video). After a logout the mark is gone: do not write it again (review 40).
                        if (stopReason != JobParameters.STOP_REASON_TIMEOUT && a.account.session != null) {
                            withContext(Dispatchers.IO + NonCancellable) { mark.refund() }
                        }
                        throw e
                    } catch (e: Exception) {
                        // Only an error of this item counts as a try (review 38).
                        if (!itemError(e)) withContext(Dispatchers.IO + NonCancellable) { mark.refund() }
                        throw e
                    }
                    // The first good upload of a run removes an old "Camera upload stopped" notification.
                    if (uploaded && !good) a.notifier.cameraWorks()
                    if (uploaded) {
                        val uri = entry.uri.toString()
                        listed = listed || uri in a.cameraStatus.state.value.skipped
                        withContext(Dispatchers.IO) { a.cameraStatus.uploaded(uri) }
                    }
                    good = good || uploaded
                } else {
                    skip(a, entry) // a name that Filen refuses
                    listed = true
                }
                withContext(Dispatchers.IO) { mark.finish(entry) }
            }
            return withContext(Dispatchers.IO) { pending(a, settings, mark).isNotEmpty() }
        } finally {
            // After a logout the mark is gone: do not write it again (review 40).
            if (a.account.session != null) withContext(Dispatchers.IO + NonCancellable) { mark.flush() }
            if (listed) {
                val left = a.cameraStatus.state.value.skipped.size
                if (left > 0) a.notifier.cameraSkipped(left) else a.notifier.cameraSkippedDone()
            }
        }
    }

    /** Keeps [entry] in the list of items that did not upload. The run tells the user the count at its end. */
    private suspend fun skip(a: NuboApp, entry: Entry) {
        withContext(Dispatchers.IO) { a.cameraStatus.skipped(entry.uri.toString()) }
    }

    /** A media file that went away between the query and the upload. */
    private class Unreadable : IOException("The file is gone")

    private class Entry(
        val uri: Uri,
        val video: Boolean,
        val id: Long,
        val added: Long,
        val name: String,
        val mime: String,
        val modified: Long,
        val taken: Long,
        val size: Long,
    )

    /**
     * What is done, for one cloud folder (another folder starts empty), with one [Line] for the photos and one for the
     * videos, because the user can turn the videos on later. The tries of the item that runs now are in a second small
     * file. No-backup storage.
     */
    private class Mark(context: Context, private val folder: String, videos: Boolean) {
        /** The newest DATE_ADDED (s) and the IDs done in the last [WINDOW_S] before it. */
        private class Line(var added: Long = 0, val done: HashMap<Long, Long> = HashMap())

        private val file = AtomicFile(File(context.noBackupFilesDir, MARK_FILE))
        private val tryFile = AtomicFile(File(context.noBackupFilesDir, TRY_FILE))
        private var photos = Line()
        private var videos = Line()
        private var tryId = -1L
        private var tries = 0
        private var saved = SystemClock.elapsedRealtime()

        /** True while the file does not have all of this mark. */
        private var dirty = false

        init {
            // The base files, not AtomicFile.readFully: that read can delete the file of a write that runs now (the
            // Camera upload screen reads the mark while the job writes it).
            runCatching {
                val o = JSONObject(file.baseFile.readText())
                if (o.optString("folder") == folder) {
                    photos = read(o, "added", "done")
                    // A file of 0.5.2 or older has one line for both.
                    dirty = !o.has("addedVideos")
                    this.videos = if (!dirty) read(o, "addedVideos", "doneVideos") else if (videos) read(o, "added", "done") else Line()
                }
            }
            runCatching {
                val o = JSONObject(tryFile.baseFile.readText())
                tryId = o.getLong("id")
                tries = o.getInt("tries")
            }
        }

        /** Not after now: one photo from a time with a wrong clock must not hide the next ones for ever. */
        private fun read(o: JSONObject, added: String, done: String) = Line(minOf(o.optLong(added), System.currentTimeMillis() / 1000)).apply {
            o.optJSONObject(done)?.let { d -> d.keys().forEach { k -> this.done[k.toLong()] = d.getLong(k) } }
        }

        private fun line(video: Boolean) = if (video) videos else photos

        /** The time of the newest done photo or video, in seconds. */
        fun added(video: Boolean) = line(video).added

        fun isDone(id: Long, video: Boolean) = id in line(video).done

        /** True when [id] had [MAX_TRIES] tries. */
        fun spent(id: Long) = tryId == id && tries >= MAX_TRIES

        /** Counts a try of [id]. */
        fun attempt(id: Long) {
            tries = if (tryId == id) tries + 1 else 1
            tryId = id
            saveTries()
        }

        fun refund() {
            if (tries > 0) tries--
            saveTries()
        }

        /**
         * [entry] is done. The file gets it at most every [SAVE_MS] and at the end of the run ([flush]): a phone with thousands of photos from one day keeps all their IDs. When a process death loses the
         * last seconds, the next run finds the same names and sizes in the cloud and sends nothing again.
         */
        fun finish(entry: Entry) {
            val line = line(entry.video)
            line.added = maxOf(line.added, entry.added)
            line.done[entry.id] = entry.added
            dirty = true
            if (SystemClock.elapsedRealtime() - saved > SAVE_MS) flush()
        }

        fun flush() {
            if (!dirty) return
            val o = JSONObject().put("folder", folder)
            for ((line, added, done) in listOf(Triple(photos, "added", "done"), Triple(videos, "addedVideos", "doneVideos"))) {
                line.done.values.removeAll { it < line.added - WINDOW_S }
                o.put(added, line.added).put(done, JSONObject().apply { line.done.forEach { (k, v) -> put(k.toString(), v) } })
            }
            write(file, o)
            saved = SystemClock.elapsedRealtime()
            dirty = false
            marks.update { it + 1 }
        }

        private fun saveTries() = write(tryFile, JSONObject().put("id", tryId).put("tries", tries))

        private fun write(to: AtomicFile, o: JSONObject) {
            val out = to.startWrite()
            try {
                out.write(o.toString().encodeToByteArray())
                to.finishWrite(out)
            } catch (e: Exception) {
                to.failWrite(out)
                throw e
            }
        }

        companion object {
            const val WINDOW_S = 24 * 3600L
            const val MAX_TRIES = 3
            const val SAVE_MS = 5_000L
        }
    }

    companion object {
        private const val ID = 2
        private const val MAX_PER_RUN = 200

        /** About 8 min of the 10 min that the system gives a job (review 83). */
        private const val RUN_MS = 8 * 60_000L

        private const val MARK_FILE = "camera-mark.json"
        private const val TRY_FILE = "camera-try.json"

        /**
         * Once at each start of the app, before a job can run: a mark file of 0.5.2 or older gets its line for the
         * videos now, while the setting for the videos is still the one of its last run.
         */
        fun migrate(context: Context, s: CameraUpload) {
            val folder = s.folder ?: return
            runCatching { Mark(context, folder, s.videos).flush() }
        }

        /** Goes up with each write of the mark file: then the count of [waiting] can be another one. */
        val marks = MutableStateFlow(0)

        /**
         * Forgets what is done: after a logout, and when the user turns camera upload on again. "All photos" then means
         * all of them. The files that are in the cloud folder with the same name and size do not upload again.
         */
        fun forget(context: Context) = listOf(MARK_FILE, TRY_FILE).forEach { AtomicFile(File(context.noBackupFilesDir, it)).delete() }

        fun allowed(context: Context, s: CameraUpload): Boolean =
            context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                (!s.videos || context.checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED)

        /**
         * Starts only when no job is there (a boot, an update, a stopped process): at a process start, a new job would
         * stop the job that started the process (review 3).
         */
        fun ensure(context: Context, s: CameraUpload) {
            if (s.enabled && s.folder != null && context.getSystemService(JobScheduler::class.java).getPendingJob(ID) != null) return
            start(context, s)
        }

        /**
         * After a change of the settings or the access: runs as soon as there is an allowed network, for the media that
         * wait already; the run then waits for new media. Cancels when camera upload is off.
         */
        fun start(context: Context, s: CameraUpload) = schedule(context, s) { }

        /** The next run comes with the next media change. */
        private fun waitForMedia(context: Context, s: CameraUpload) = schedule(context, s) {
            val flags = JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
            addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, flags))
            if (s.videos) addTriggerContentUri(JobInfo.TriggerContentUri(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, flags))
            setTriggerContentUpdateDelay(5_000)
            setTriggerContentMaxDelay(60_000)
        }

        private fun schedule(context: Context, s: CameraUpload, trigger: JobInfo.Builder.() -> Unit) {
            if (!s.enabled || s.folder == null) return cancel(context)
            val info = JobInfo.Builder(ID, ComponentName(context, CameraJob::class.java))
                .setRequiredNetworkType(if (s.unmeteredOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .apply(trigger)
                .build()
            runCatching { context.getSystemService(JobScheduler::class.java).schedule(info) }
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(ID)

        /**
         * The count of media that wait for upload, for the Camera upload screen. Off the main thread. It reads the mark
         * with no write, so a run of the job at the same time is safe.
         */
        fun waiting(context: Context, s: CameraUpload): Int {
            val folder = s.folder
            if (!s.enabled || folder == null || !allowed(context, s)) return 0
            return runCatching { pending(context, s, Mark(context, folder, s.videos)).size }.getOrDefault(0)
        }

        /**
         * Media under DCIM that is not done, added after the time when the user turned camera upload on. The query
         * looks back [Mark.WINDOW_S] before the newest done item: a long video is added as pending and appears
         * later with its first time, after newer photos (review 14).
         */
        private fun pending(context: Context, s: CameraUpload, mark: Mark): List<Entry> {
            val collections = buildList {
                add(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) to false)
                if (s.videos) add(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) to true)
            }
            val cols = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.MediaColumns.SIZE,
            )
            val where = "${MediaStore.MediaColumns.DATE_ADDED} >= ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE 'DCIM/%'"
            val out = ArrayList<Entry>()
            for ((collection, video) in collections) {
                val since = maxOf(s.since / 1000, mark.added(video) - Mark.WINDOW_S)
                context.contentResolver.query(collection, cols, where, arrayOf(since.toString()), null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val added = c.getLong(1)
                        if (mark.isDone(id, video)) continue
                        val name = c.getString(2)?.substringAfterLast('/') ?: continue
                        out += Entry(
                            ContentUris.withAppendedId(collection, id), video, id, added, name,
                            c.getString(3) ?: FileType.mime(name), c.getLong(4) * 1000, if (c.isNull(5)) 0 else c.getLong(5),
                            if (c.isNull(6)) -1 else c.getLong(6),
                        )
                    }
                }
            }
            return out.sortedWith(compareBy({ it.added }, { it.id }))
        }
    }
}

private val STORAGE_FULL = setOf("max_storage_reached", "storage_limit_reached")
/** The problem text when the cloud folder is gone: the Camera upload screen then offers another folder. */
internal const val FOLDER_GONE_TEXT = "The camera upload folder is not there any more"

// An upload into a deleted folder gives "parent_folder_not_found" (device test 2026-11-21).
private val FOLDER_GONE = setOf("folder_not_found", "invalid_folder", "parent_folder_not_found")

/**
 * Short text for an error of the account or the cloud folder, not of one item: storage full, folder gone,
 * session ended. Null for other errors. Such an error stops the run with no try counted (review 38).
 */
internal fun accountProblem(e: Throwable): String? = when {
    e !is ApiException -> null
    e.sessionEnded -> "The session ended. Log in again."
    e.code in STORAGE_FULL -> "Your Filen storage is full"
    e.code in FOLDER_GONE -> FOLDER_GONE_TEXT
    else -> null
}

/**
 * True for an error that comes from the item, so that it counts as a try: a refusal of this file by the
 * server. A lost network, a busy server and the errors of [accountProblem] do not count. An error that is not
 * an API error is not the item's fault either: before review 34, such an error (a bug) skipped every photo
 * (review 38).
 */
internal fun itemError(e: Throwable): Boolean =
    e is ApiException && accountProblem(e) == null && e.http < 500 && e.http != 429 && e.code != "rate_limited" && e.code != "internal_error"
