package app.nubo.transfer

import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.Immutable
import app.nubo.NuboApp
import app.nubo.drive.Item
import app.nubo.drive.Listing
import app.nubo.drive.Ops
import app.nubo.drive.UploadSource
import app.nubo.ui.components.userText
import app.nubo.util.FileType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class Transfer(
    val id: Long,
    val kind: Kind,
    val name: String,
    val size: Long,
    val done: Long = 0,
    val state: State = State.QUEUED,
    val error: String? = null,
    val speed: Long = 0,
) {
    enum class Kind { UPLOAD, DOWNLOAD, OFFLINE }
    enum class State { QUEUED, RUNNING, DONE, FAILED, CANCELED }

    val active: Boolean get() = state == State.QUEUED || state == State.RUNNING
    val progress: Float get() = if (size <= 0) (if (state == State.DONE) 1f else 0f) else (done.toFloat() / size).coerceIn(0f, 1f)
}

/** The sum of the transfers since the queue was last empty, for the floating pill and the notification. */
@Immutable
data class Summary(
    /** Files that wait or run, and the uploads of them. */
    val active: Int,
    val uploads: Int,
    /** Bytes of the files that wait, run or are done: a done file must not make the progress go back. */
    val done: Long,
    val size: Long,
    val speed: Long,
) {
    val progress: Float get() = if (size <= 0) 0f else (done.toFloat() / size).coerceIn(0f, 1f)

    companion object {
        /** [first]: the ID of the first transfer since the queue was last empty. */
        fun of(list: List<Transfer>, first: Long): Summary {
            val active = list.filter { it.active }
            val batch = list.filter { it.active || it.state == Transfer.State.DONE && it.id >= first }
            return Summary(
                active.size, active.count { it.kind == Transfer.Kind.UPLOAD },
                batch.sumOf { it.done }, batch.sumOf { it.size.coerceAtLeast(0) }, active.sumOf { it.speed },
            )
        }
    }
}

/**
 * The queue of uploads, downloads and offline copies, [PARALLEL] files at a time. Tasks live in memory: a
 * killed process forgets them. [TransferJob] keeps the process running while the queue is not empty.
 * Downloads go to Download/Nubo through MediaStore: no storage permission. DESIGN §6.
 */
class Transfers(private val app: NuboApp) {
    private val online get() = app.online
    private val next = AtomicLong(1)
    private val gate = Semaphore(PARALLEL)
    private val jobs = HashMap<Long, Job>()
    private val retries = HashMap<Long, () -> Unit>()

    /** The ID of the first transfer since the queue was last empty. */
    private var first = 1L

    /**
     * The loops that queue tasks: the reads of picked or shared URIs (review 77) and the listings of folders to
     * download. [cancelAll] stops them too, or they would queue tasks after a logout. Main thread only.
     */
    private val intake = ArrayList<Job>()

    /** True while more tasks can come: [TransferJob] must not end, although the queue is empty for a moment. */
    val preparing: Boolean get() = intake.any { it.isActive }

    private fun prepare(block: suspend () -> Unit) {
        intake.removeAll { it.isCompleted }
        intake += app.scope.launch { block() }
        TransferJob.ensure(app)
    }

    /**
     * Deletes the pending Download rows that a process death left (review 75). Once for each process, before the
     * first download: a row of this process is never pending at that time.
     */
    private val sweep by lazy {
        app.scope.async(Dispatchers.IO) {
            runCatching {
                val resolver = app.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                // With no storage permission, the query sees only the rows of this app.
                val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY) }
                resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c ->
                    while (c.moveToNext()) resolver.delete(ContentUris.withAppendedId(collection, c.getLong(0)), null, null)
                }
            }
        }
    }

    private val _list = MutableStateFlow<List<Transfer>>(emptyList())
    val list: StateFlow<List<Transfer>> = _list.asStateFlow()

    fun summary(list: List<Transfer>): Summary = Summary.of(list, first)

    /**
     * Uploads content URIs that the user picked or shared into the folder [parent]. A file replaces the cloud file with
     * its name, like in the Filen apps, except with [keepBoth], and except a second file with the same name in [uris].
     */
    fun upload(parent: String, uris: List<Uri>, keepBoth: Boolean = false) {
        val resolver = app.contentResolver
        // The provider queries can be slow (a cloud document provider): off the main thread.
        prepare {
            val names = HashSet<String>()
            for (uri in uris) {
                // The read grant ends with the activity that got the URI, often before a queued upload starts. The
                // file is opened here, while the grant is alive, and stays open until the task ends (review 56).
                val held = AtomicReference<ParcelFileDescriptor?>()
                val (meta, type) = try {
                    withContext(Dispatchers.IO) {
                        held.set(runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull())
                        runCatching { describe(uri) }.getOrNull() to runCatching { resolver.getType(uri) }.getOrNull()
                    }
                } catch (e: CancellationException) {
                    runCatching { held.getAndSet(null)?.close() }
                    throw e
                }
                val given = meta?.name ?: "File"
                // Filen compares names with no letter case. Two picked folders can each have a "photo.jpg".
                val name = generateSequence(0) { it + 1 }.map { Ops.numbered(given, if (it == 0) "" else "$it") }.first { names.add(it.lowercase()) }
                val size = meta?.size ?: -1
                val open = { reopen(held) ?: resolver.openInputStream(uri) ?: throw IOException("The file cannot be read") }
                val mime = type ?: FileType.mime(name)
                val id = start(
                    Task(Transfer.Kind.UPLOAD, name, size) { report ->
                        // No free name: the same file is in the folder already.
                        val free = if (keepBoth || name != given) app.drive.ops.freeName(parent, name, size) else name
                        if (free != null) app.uploader.upload(parent, UploadSource(free, mime, meta?.modified ?: 0, meta?.taken ?: 0, open), report)
                    },
                )
                // A task that ends with no read (cancel, a failure before the read) closes the file.
                val close = { runCatching { held.getAndSet(null)?.close() } }
                val job = jobs[id]
                if (job != null) job.invokeOnCompletion { close() } else close()
            }
        }
    }

    /**
     * The open file of [held] from its start, for each run of a task. A pipe has no start to go back to: it is for one
     * run. Null when there is no open file.
     */
    private fun reopen(held: AtomicReference<ParcelFileDescriptor?>): InputStream? {
        val fd = held.get() ?: return null
        val seekable = runCatching { Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET) }.isSuccess
        return ParcelFileDescriptor.AutoCloseInputStream(if (seekable) fd.dup() else held.getAndSet(null) ?: return null)
    }

    /**
     * Uploads a folder that the user picked ([tree], from the system folder picker) into [parent], with its
     * subfolders: the same folders are made in the drive (a folder with the same name is used again), and each
     * file goes into the queue. A file that is in the drive with the same name, size and time is not sent again:
     * after a stop (the queue is not kept over a process death), a second pick of the folder uploads only what is
     * missing. A queued upload can start after the activity is gone, so the app holds the grant of the tree until
     * the last of these uploads ends. DESIGN §6.
     */
    fun uploadTree(parent: String, tree: Uri) {
        val resolver = app.contentResolver
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val held = runCatching { resolver.takePersistableUriPermission(tree, read) }.isSuccess
        prepare {
            val ids = ArrayList<Long>()
            var same = 0
            // The folders that Filen refused (a name that ends with a dot), and the reason of the last one.
            var refused = 0
            var reason = ""
            try {
                val rootId = DocumentsContract.getTreeDocumentId(tree)
                val rootName = withContext(Dispatchers.IO) { children(DocumentsContract.buildDocumentUriUsingTree(tree, rootId)).firstOrNull()?.name } ?: "Folder"
                val root = folder(parent, rootName)
                val todo = ArrayDeque(listOf(PickedDir(rootId, root, 0, online.steady { app.drive.list(Listing.Dir(root)) })))
                while (todo.isNotEmpty()) {
                    val (docId, cloud, depth, there) = todo.removeFirst()
                    val (dirs, files) = withContext(Dispatchers.IO) { children(DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)) }.partition { it.dir }
                    val missing = withContext(Dispatchers.Default) {
                        val byName = there.filter { !it.folder }.associateBy { it.name }
                        files.filter { c ->
                            val old = byName[Normalizer.normalize(c.name, Normalizer.Form.NFC)]
                            c.modified <= 0 || old == null || old.size != c.size || old.modified != c.modified
                        }
                    }
                    same += files.size - missing.size
                    ids += start(
                        missing.map { c ->
                            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, c.id)
                            val src = UploadSource(c.name, c.mime.ifEmpty { FileType.mime(c.name) }, c.modified, 0) {
                                resolver.openInputStream(uri) ?: throw IOException("The file cannot be read")
                            }
                            Task(Transfer.Kind.UPLOAD, c.name, c.size) { report -> app.uploader.upload(cloud, src, report) }
                        },
                    )
                    for (c in dirs) {
                        if (depth >= MAX_DEPTH) break
                        // One folder that fails does not stop the others.
                        try {
                            val sub = folder(cloud, c.name)
                            // Only a folder that was there has content; a new one is empty.
                            val inSub = if (there.any { it.folder && it.uuid == sub }) online.steady { app.drive.list(Listing.Dir(sub)) } else emptyList()
                            todo += PickedDir(c.id, sub, depth + 1, inSub)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            refused++
                            reason = userText(e)
                        }
                    }
                }
                fun files(n: Int) = if (n == 1) "1 file" else "$n files"
                app.messenger.show(
                    when {
                        refused > 0 -> "${if (refused == 1) "1 folder" else "$refused folders"} of “$rootName” did not upload: $reason"
                        ids.isNotEmpty() && same > 0 -> "Uploading ${files(ids.size)} from “$rootName”. ${files(same)} ${if (same == 1) "is" else "are"} in the drive already"
                        ids.isNotEmpty() -> "Uploading ${files(ids.size)} from “$rootName”"
                        same > 0 -> "All files of “$rootName” are in the drive already"
                        else -> "“$rootName” has no files: only its folders were made"
                    },
                )
                ids.mapNotNull { jobs[it] }.joinAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.messenger.show(userText(e))
                ids.mapNotNull { jobs[it] }.joinAll()
            } finally {
                if (held) runCatching { resolver.releasePersistableUriPermission(tree, read) }
            }
        }
    }

    private suspend fun folder(parent: String, name: String): String {
        val uuid = UUID.randomUUID().toString()
        return online.steady { app.drive.ops.createFolder(parent, name, uuid).uuid }
    }

    /** A folder of a picked folder: its document ID, the cloud folder that gets its content, the depth, the cloud items there. */
    private data class PickedDir(val doc: String, val cloud: String, val depth: Int, val there: List<Item>)

    /** One entry of a picked folder. */
    private class Child(val id: String, val name: String, val mime: String, val dir: Boolean, val size: Long, val modified: Long)

    /** The rows of a document query: one document, or the children of a folder. */
    private fun children(uri: Uri): List<Child> {
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = ArrayList<Child>()
        app.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1)?.substringAfterLast('/')?.take(255)?.takeIf { it.isNotBlank() } ?: continue
                val mime = c.getString(2).orEmpty()
                out += Child(
                    id, name, mime, mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    if (c.isNull(3)) -1 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4),
                )
            }
        }
        return out
    }

    /** Saves files (and the files inside folders) to Download/Nubo, with the folder structure. */
    fun download(items: List<Item>) {
        start(items.filter { !it.folder }.map { save(it, "") })
        for (item in items.filter { it.folder }) prepare {
            try {
                val tree = online.steady { app.drive.tree(item.uuid) }
                start(
                    withContext(Dispatchers.Default) {
                        val folders = tree.filter { it.folder }.associateBy { it.uuid } + (item.uuid to item)
                        tree.filter { !it.folder }.map { save(it, path(it.parent, folders, item.uuid, item.name)) }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.messenger.show(userText(e))
            }
        }
    }

    /** Keeps files on the phone (encrypted chunks, see [app.nubo.offline.Offline]). */
    fun keepOffline(items: List<Item>) {
        start(
            items.filter { !it.folder }.map { item ->
                Task(Transfer.Kind.OFFLINE, item.name, item.size) { report ->
                    app.offline.add(item, { i -> app.api.downloadChunk(item.region, item.bucket, item.uuid, i) }) { n -> report(minOf(item.size, n.toLong() * CHUNK)) }
                    app.drive.invalidate(Listing.Offline)
                }
            },
        )
    }

    fun cancel(id: Long) {
        jobs.remove(id)?.cancel()
        set(id) { if (it.active) it.copy(state = Transfer.State.CANCELED, speed = 0) else it }
    }

    fun retry(id: Long) {
        val again = retries.remove(id) ?: return
        _list.update { l -> l.filterNot { it.id == id } }
        again()
    }

    fun retryFailed() = _list.value.filter { it.state == Transfer.State.FAILED }.forEach { retry(it.id) }

    fun clearFinished() = _list.update { l -> l.filter { it.active }.also { kept -> retries.keys.retainAll(kept.map { it.id }.toSet()) } }

    fun cancelAll() {
        // Copies first: on Main.immediate a cancelled task can run its finally (jobs.remove) inside cancel(),
        // which would change the map under the loop.
        val stopped = intake + jobs.values
        intake.clear()
        jobs.clear()
        retries.clear()
        stopped.forEach { it.cancel() }
        _list.value = emptyList()
    }

    /** The task that saves [item] to Download/Nubo, in the subfolder [folder]. */
    private fun save(item: Item, folder: String) =
        Task(Transfer.Kind.DOWNLOAD, item.name, item.size) { report ->
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
                put(MediaStore.MediaColumns.MIME_TYPE, item.mime.ifEmpty { FileType.mime(item.name) })
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Nubo" + if (folder.isEmpty()) "" else "/$folder")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            sweep.await()
            var uri: Uri? = null
            try {
                // NonCancellable, and the row goes into a variable at once: a cancel during the insert must not
                // lose the URI of a pending row (review 75).
                withContext(Dispatchers.IO + NonCancellable) { uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
                val row = uri ?: throw IOException("Cannot write to Downloads")
                withContext(Dispatchers.IO) {
                    (resolver.openOutputStream(row, "w") ?: throw IOException("Cannot write to Downloads")).use { out ->
                        app.content.write(item, out) { report(it) }
                    }
                    resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                }
            } catch (e: Throwable) {
                uri?.let { row -> withContext(Dispatchers.IO + NonCancellable) { runCatching { resolver.delete(row, null, null) } } }
                throw e
            }
        }

    /** One entry of the queue. [work] gets a progress callback (bytes done); it can run more than one time. */
    private class Task(val kind: Transfer.Kind, val name: String, val size: Long, val work: suspend (report: (Long) -> Unit) -> Unit)

    private fun start(task: Task): Long = start(listOf(task)).first()

    /**
     * Queues [tasks], with one change of the list: a folder can have thousands of files. Returns their IDs. Progress
     * updates go to the list at most every [TICK_MS], so that a fast link does not flood the UI.
     */
    private fun start(tasks: List<Task>): List<Long> {
        if (tasks.isEmpty()) return emptyList()
        val added = tasks.map { Transfer(next.getAndIncrement(), it.kind, it.name, it.size) }
        if (_list.value.none { it.active }) first = added.first().id
        _list.update { it + added }
        TransferJob.ensure(app)
        for ((t, task) in added.zip(tasks)) {
            retries[t.id] = { start(task) }
            jobs[t.id] = app.scope.launch { run(t.id, task) }
        }
        return added.map { it.id }
    }

    private suspend fun run(id: Long, task: Task) {
        try {
            gate.withPermit {
                // A lost network does not fail the queue: the file waits and starts again.
                online.steady(onWait = { set(id) { it.copy(state = Transfer.State.QUEUED, done = 0, speed = 0) } }) {
                    set(id) { it.copy(state = Transfer.State.RUNNING) }
                    val began = SystemClock.elapsedRealtime()
                    var last = 0L
                    task.work { done ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= TICK_MS) {
                            last = now
                            val speed = if (now > began) done * 1000 / (now - began) else 0
                            set(id) { it.copy(done = done, speed = speed) }
                        }
                    }
                }
            }
            set(id) { it.copy(state = Transfer.State.DONE, done = if (it.size > 0) it.size else it.done, speed = 0) }
            retries.remove(id)
        } catch (e: CancellationException) {
            set(id) { if (it.active) it.copy(state = Transfer.State.CANCELED, speed = 0) else it }
        } catch (e: Exception) {
            set(id) { it.copy(state = Transfer.State.FAILED, error = userText(e), speed = 0) }
        } finally {
            jobs.remove(id)
        }
    }

    private fun set(id: Long, change: (Transfer) -> Transfer) = _list.update { l -> l.map { if (it.id == id) change(it) else it } }

    private class Described(val name: String?, val size: Long, val modified: Long, val taken: Long)

    /** Name, size, change time and, for a photo, the time it was taken, of a content URI. Only these columns are read. */
    private fun describe(uri: Uri): Described {
        val cols = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        var name: String? = null
        var size = -1L
        app.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)?.substringAfterLast('/')?.take(255)
                size = if (c.isNull(1)) -1 else c.getLong(1)
            }
        }
        return Described(name, size, time(uri, DocumentsContract.Document.COLUMN_LAST_MODIFIED), time(uri, MediaStore.MediaColumns.DATE_TAKEN))
    }

    /** One time column in ms, or 0. Documents have a change time, photos of a gallery or the photo picker a capture time. */
    private fun time(uri: Uri, column: String): Long = runCatching {
        app.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
    }.getOrNull() ?: 0L

    private fun path(parent: String, folders: Map<String, Item>, root: String, rootName: String): String {
        val parts = ArrayList<String>()
        var at: String? = parent
        var guard = 0
        while (at != null && at != root && guard++ < 64) {
            val f = folders[at] ?: break
            parts += f.name
            at = f.parent
        }
        return (listOf(rootName) + parts.reversed()).joinToString("/")
    }

    companion object {
        /** Files at a time. With many small files, the calls for each file set the speed, not the chunks. */
        const val PARALLEL = 4

        /** Folders deeper than this in a picked folder are not uploaded. */
        private const val MAX_DEPTH = 64
        private const val TICK_MS = 250L
        private const val CHUNK = 1024L * 1024
    }
}
