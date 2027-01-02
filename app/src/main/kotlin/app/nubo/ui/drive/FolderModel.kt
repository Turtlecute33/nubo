package app.nubo.ui.drive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.nubo.NuboApp
import app.nubo.app
import app.nubo.data.FolderView
import app.nubo.data.SortBy
import app.nubo.drive.Item
import app.nubo.drive.Listing
import app.nubo.ui.components.userText
import app.nubo.util.Memo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The items of one listing: the cached list at once, then the server's. Reloads when a write changes it. */
@Stable
class FolderModel(private val app: NuboApp, val listing: Listing, private val scope: CoroutineScope) {
    var items by mutableStateOf(app.drive.cached(listing))
        private set
    var refreshing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null
    private var generation = 0

    /**
     * False while the cached list comes from a read of the last minute: Back and a tab change show it and do
     * not read again (review 52). A write removes the list from the cache, so it is read again.
     */
    val stale: Boolean get() = items == null || reads.get(listing.toString()) == null

    /** [pull]: the user asked for it, so a failure shows a message also when the old list stays on the screen. */
    fun refresh(pull: Boolean = false) {
        job?.cancel()
        // The finally block of a cancelled read runs later: only the newest read clears the flag (review 96).
        val mine = ++generation
        refreshing = true
        error = null
        job = scope.launch {
            try {
                items = app.drive.list(listing)
                reads.put(listing.toString(), Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = userText(e)
                if (pull && items != null) app.messenger.show(userText(e))
            } finally {
                if (mine == generation) refreshing = false
            }
        }
    }

    /**
     * Reads again after a change. Changes that come during the read give one more read at its end: with one read for
     * each file of a large upload, each read would stop the one before it.
     */
    suspend fun watch() {
        app.drive.changed.filter { it == null || it == listing }.conflate().collect {
            refresh()
            job?.join()
        }
    }

    private companion object {
        /** The listing text has IDs only, no names or link keys. */
        val reads = Memo<String, Unit>(ttlMs = 60_000, max = 64)
    }
}

@Composable
fun rememberFolder(listing: Listing): FolderModel {
    val app = LocalContext.current.app
    val scope = rememberCoroutineScope()
    val model = remember(listing) { FolderModel(app, listing, scope) }
    LaunchedEffect(model) {
        if (model.stale) model.refresh()
        model.watch()
    }
    return model
}

/** [items] in [view]'s order. The sort runs off the main thread (review 101); null until the first sort ends. */
@Composable
fun rememberSorted(items: List<Item>?, view: FolderView): List<Item>? = produceState<List<Item>?>(null, items, view) {
    value = items?.let { withContext(Dispatchers.Default) { it.sortedFor(view) } }
}.value

/** Folders first, then [view]'s order. Names compare like a person reads them (case-insensitive). */
fun List<Item>.sortedFor(view: FolderView): List<Item> {
    val byName = compareBy<Item, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
    val order: Comparator<Item> = when (view.sort) {
        SortBy.NAME -> byName
        SortBy.MODIFIED -> compareBy<Item> { it.modified }.then(byName)
        SortBy.SIZE -> compareBy<Item> { it.size }.then(byName)
        SortBy.TYPE -> compareBy<Item> { it.name.substringAfterLast('.', "").lowercase() }.then(byName)
    }
    val directed = if (view.descending) order.reversed() else order
    return sortedWith(compareBy<Item> { !it.folder }.then(directed))
}
