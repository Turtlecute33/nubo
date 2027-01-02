package app.nubo.ui.search

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nubo.app
import app.nubo.drive.Item
import app.nubo.drive.Listing
import app.nubo.drive.Tree
import app.nubo.ui.Icons
import app.nubo.ui.components.EmptyState
import app.nubo.ui.components.ErrorState
import app.nubo.ui.components.IconAction
import app.nubo.ui.components.ItemRow
import app.nubo.ui.components.LoadingBox
import app.nubo.ui.components.PrivateTextInput
import app.nubo.ui.components.userText
import app.nubo.ui.drive.ItemActionsHost
import app.nubo.ui.drive.rememberItemActions
import app.nubo.ui.nav.LocalNav
import app.nubo.ui.nav.Route
import app.nubo.ui.nav.Tab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Search by name in the whole drive. The names are encrypted on the server, so the app reads the full tree
 * once (one request) and searches on the phone. No search term leaves the phone (research F-68, F-91). The last
 * read shows at once (also from the disk after a restart) and an old one is read again behind it (review P-03).
 */
@Composable
fun SearchScreen(id: Long) {
    val app = LocalContext.current.app
    val nav = LocalNav.current
    val actions = rememberItemActions()
    val offline by app.offline.uuids.collectAsStateWithLifecycle()
    // The route has only the entry number; the text stays in memory (reviews 25, 47).
    val entry = remember(id) { SearchEntries[id] }
    var tree by remember { mutableStateOf<Tree?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    // Pull to refresh: a new value reads the tree again, also when it is fresh.
    var pulls by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    val query = entry.query
    val changes = SearchEntries.changes
    // While a new tree is folded, the last index shows: a refresh does not blank the results.
    val index = SearchEntries.index

    DisposableEffect(id) {
        // A result that opens on top keeps the text; Back or a jump to the tab root removes it.
        onDispose { if (Tab.entries.none { Route.Search(id) in nav.stack(it) }) SearchEntries.remove(id) }
    }
    LaunchedEffect(Unit) { if (entry.query.isEmpty()) focus.requestFocus() }
    LaunchedEffect(error, pulls) {
        if (error != null) return@LaunchedEffect
        val root = app.account.session?.baseFolder ?: return@LaunchedEffect
        // Another device can change the drive: an old tree shows at once and is read again behind it.
        val old = tree ?: app.drive.cachedTree(root)?.also { tree = it }
        if (pulls == 0 && old != null && app.drive.fresh(old, TREE_MAX_AGE_MS)) return@LaunchedEffect
        refreshing = true
        try {
            tree = app.drive.readTree(root)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed refresh keeps the old results; only a pull tells it.
            if (old == null) error = userText(e) else if (pulls > 0) app.messenger.show(userText(e))
        } finally {
            // A pull during a read cancels it: the next read has set the flag again (review 96).
            if (isActive) refreshing = false
        }
    }
    // The names fold once for each tree, not for each key press (review 101).
    LaunchedEffect(tree) {
        val read = tree ?: return@LaunchedEffect
        if (SearchEntries.index?.items !== read.items) SearchEntries.index = withContext(Dispatchers.Default) { SearchIndex.of(read.items) }
        // A tree that is older than the last change does not have it yet.
        if (app.drive.fresh(read, Long.MAX_VALUE)) SearchEntries.changes = emptyMap()
    }
    // A new key press cancels this search, and the search stops soon after (review 101).
    LaunchedEffect(query, index) {
        if (index == null) return@LaunchedEffect
        if (query.isBlank()) {
            entry.hits = null
            return@LaunchedEffect
        }
        delay(150)
        entry.hits = withContext(Dispatchers.Default) { index.find(query, MAX_RESULTS) }
    }

    // A change of a result shows at once. The tree is old then, and the next search reads it again: a large tree is too
    // much to read after each change.
    actions.onChanged = { uuid, item -> SearchEntries.changes += uuid to item }
    val hits = remember(entry.hits, changes, index) {
        entry.hits?.mapNotNull { h -> if (h.item.uuid !in changes) h else changes[h.item.uuid]?.let { Hit(it, index?.path(it.parent) ?: h.path) } }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Icons.ArrowBack, "Back", nav::back)
            PrivateTextInput {
                TextField(
                    value = query,
                    onValueChange = { entry.query = it.take(200) },
                    placeholder = { Text("Search in Drive") },
                    singleLine = true,
                    shape = CircleShape,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    trailingIcon = { if (query.isNotEmpty()) IconAction(Icons.Close, "Clear", { entry.query = "" }) },
                    colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                    modifier = Modifier.weight(1f).focusRequester(focus),
                )
            }
        }
        // The last results stay above the keyboard (review 92). The tab bar hides while the keyboard shows, so
        // this box reaches the bottom of the screen and pads for the whole keyboard.
        val pull = rememberPullToRefreshState()
        val showRefresh = refreshing && index != null
        PullToRefreshBox(
            isRefreshing = showRefresh,
            onRefresh = { pulls++ },
            state = pull,
            modifier = Modifier.fillMaxSize().imePadding(),
            indicator = { PullToRefreshDefaults.LoadingIndicator(state = pull, isRefreshing = showRefresh, modifier = Modifier.align(Alignment.TopCenter)) },
        ) {
            when {
                error != null -> ErrorState(error.orEmpty(), { error = null; tree = null }, Modifier.fillMaxSize())
                // No spinner while the user types the first letters: the index from the disk is ready in a moment.
                index == null && query.isBlank() ->
                    EmptyState(Icons.Search, "Search by name", Modifier.fillMaxSize(), message = if (tree == null && refreshing) "Reading your drive…" else null)
                index == null -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    LoadingBox(Modifier.padding(top = 48.dp))
                    Text("Reading your drive…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
                }
                // The empty states scroll, so that pull to refresh works there too (review 91).
                query.isBlank() -> EmptyState(Icons.Search, "Search by name", Modifier.fillMaxSize().verticalScroll(rememberScrollState()))
                hits == null -> Unit // The first search runs (a moment): not "No results" yet.
                hits.isEmpty() -> EmptyState(Icons.Search, "No results", Modifier.fillMaxSize().verticalScroll(rememberScrollState()))
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                    items(hits.size, key = { hits[it].item.uuid }) { i ->
                        val hit = hits[i]
                        val item = hit.item
                        ItemRow(
                            item,
                            onClick = {
                                if (item.folder) nav.go(Route.Folder(Listing.Dir(item.uuid), item.name)) else actions.open(item, hits.map { it.item })
                            },
                            onMore = { actions.menu = item },
                            offline = item.uuid in offline,
                            subtitle = hit.path,
                        )
                    }
                }
            }
        }
    }
    ItemActionsHost(actions, Listing.Recents)
}

/** What one search entry keeps while it is in a back stack. Memory only. */
@Stable
internal class SearchEntry {
    var query by mutableStateOf("")

    /** Null until the first search for [query] ends. */
    var hits by mutableStateOf<List<Hit>?>(null)
}

/**
 * The search entries by number, on the main thread. The saved state holds only the number, so no search text
 * goes into it (review 25), and the text stays while a result is open on top (review 47). Each search of a back stack
 * has its own entry. Logout clears all.
 */
internal object SearchEntries {
    private var next = 1L
    private val entries = object : LinkedHashMap<Long, SearchEntry>() {
        // An entry that left its stack while it did not show (a tab reset) is not removed: keep only a few.
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, SearchEntry>) = size > MAX_ENTRIES
    }

    /** The folded names of the last search tree, for all entries. */
    var index by mutableStateOf<SearchIndex?>(null)

    /** The results that changed after the last tree read, by UUID; null for an item that is gone. */
    var changes by mutableStateOf<Map<String, Item?>>(emptyMap())

    fun new(): Long = next++

    fun clear() {
        entries.clear()
        index = null
        changes = emptyMap()
    }

    operator fun get(id: Long): SearchEntry = entries.getOrPut(id) { SearchEntry() }

    fun remove(id: Long) {
        entries.remove(id)
    }

    private const val MAX_ENTRIES = 4
}

private const val MAX_RESULTS = 300

/** A search tree older than this is read again when a search opens. */
private const val TREE_MAX_AGE_MS = 60_000L
