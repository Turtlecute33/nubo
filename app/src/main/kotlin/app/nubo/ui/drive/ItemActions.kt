package app.nubo.ui.drive

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nubo.NuboApp
import app.nubo.app
import app.nubo.drive.Item
import app.nubo.drive.Listing
import app.nubo.drive.Source
import app.nubo.media.OpenWith
import app.nubo.ui.Icons
import app.nubo.ui.act
import app.nubo.ui.components.ConfirmDialog
import app.nubo.ui.components.ItemThumb
import app.nubo.ui.components.NameDialog
import app.nubo.ui.components.SheetAction
import app.nubo.ui.components.subtitle
import app.nubo.ui.nav.LocalNav
import app.nubo.ui.nav.Navigator
import app.nubo.ui.nav.Route
import app.nubo.ui.share.LinkSheet
import app.nubo.ui.share.ShareSheet
import app.nubo.ui.viewer.Viewers
import app.nubo.util.Debounce
import java.io.IOException

/** What the item menu and the selection bar can do, and the dialogs and sheets they open. One per screen. */
@Stable
class ItemActions(private val app: NuboApp, private val nav: Navigator, private val context: Context) {
    var menu by mutableStateOf<Item?>(null)
    var renaming by mutableStateOf<Item?>(null)
    var moving by mutableStateOf<List<Item>>(emptyList())
    var trashing by mutableStateOf<List<Item>>(emptyList())
    var deleting by mutableStateOf<List<Item>>(emptyList())
    var linking by mutableStateOf<Item?>(null)
    var sharing by mutableStateOf<Item?>(null)
    var leaving by mutableStateOf<Item?>(null)
    var details by mutableStateOf<Item?>(null)

    /** For a screen that does not follow the listings (search): each item after its change, or null when it is gone. */
    var onChanged: (uuid: String, item: Item?) -> Unit = { _, _ -> }
    private val chooser = Debounce()

    /**
     * Opens a file: an in-app viewer for the types it shows, else another app. Folders are the caller's.
     * A double tap opens one viewer ([Navigator.go]) and one chooser only (review 89).
     */
    fun open(item: Item, siblings: List<Item>) {
        if (Viewers.viewable(item)) {
            val (session, index) = Viewers.open(siblings, item)
            nav.go(Route.Viewer(session, index))
        } else if (chooser.pass()) {
            OpenWith.open(context, item)
        }
    }

    fun download(items: List<Item>) {
        app.transfers.download(items)
        app.messenger.show(if (items.size == 1) "Saving to Download/Nubo" else "Saving ${items.size} items to Download/Nubo")
    }

    fun offline(items: List<Item>) = app.transfers.keepOffline(items)

    fun removeOffline(items: List<Item>) = run {
        items.forEach { app.offline.remove(it.uuid) }
        app.drive.invalidate(Listing.Offline)
    }

    fun favorite(items: List<Item>, value: Boolean) = run {
        app.drive.ops.favorite(items, value)
        items.forEach { onChanged(it.uuid, it.copy(favorite = value)) }
    }

    fun rename(item: Item, name: String) = run { onChanged(item.uuid, app.drive.ops.rename(item, name)) }

    /** Opens the folder that holds [item]: from search, Recents, Favourites, … */
    fun showFolder(item: Item) {
        val from = nav.current
        run {
            val name = if (item.parent == app.drive.root) "Drive" else app.drive.item(item.parent, folder = true)?.name ?: throw IOException("The folder is not there any more")
            // The user can be on another screen when the name comes.
            if (nav.current == from) nav.go(Route.Folder(Listing.Dir(item.parent), name))
        }
    }

    fun move(items: List<Item>, to: String) = run {
        val skipped = app.drive.ops.move(items, to)
        if (skipped == 0) items.forEach { onChanged(it.uuid, it.copy(parent = to)) }
        if (skipped > 0) app.messenger.show("$skipped ${if (skipped == 1) "item has" else "items have"} a name that is in that folder")
    }

    fun trash(items: List<Item>) = run(
        done = if (items.size == 1) "Moved to trash" else "${items.size} items moved to trash",
        undo = {
            app.drive.ops.restore(items)
            items.forEach { onChanged(it.uuid, it) }
        },
    ) {
        app.drive.ops.trash(items)
        items.forEach { onChanged(it.uuid, null) }
    }

    fun restore(items: List<Item>) = run(done = "Restored") { app.drive.ops.restore(items) }

    fun deleteForever(items: List<Item>) = run(done = "Deleted") { app.drive.ops.deleteForever(items) }

    fun leave(item: Item) = run { app.drive.sharing.leave(item) }

    fun run(done: String? = null, undo: (suspend () -> Unit)? = null, block: suspend () -> Unit) = app.act(done, undo, block)
}

@Composable
fun rememberItemActions(): ItemActions {
    val context = LocalContext.current
    val nav = LocalNav.current
    return remember { ItemActions(context.app, nav, context) }
}

/**
 * The item menu (a bottom sheet) and every dialog of [actions]. [listing] decides which actions show. [onConfirmed]:
 * the user confirmed a write of the selected items.
 */
@Composable
fun ItemActionsHost(actions: ItemActions, listing: Listing, onConfirmed: () -> Unit = {}) {
    val app = LocalContext.current.app
    val offline by app.offline.uuids.collectAsStateWithLifecycle()
    actions.menu?.let { item ->
        ItemMenu(item, listing, item.uuid in offline, actions) { actions.menu = null }
    }
    actions.renaming?.let { item ->
        NameDialog(if (item.folder) "Rename folder" else "Rename file", item.name, "Rename", { actions.rename(item, it) }, { actions.renaming = null })
    }
    if (actions.moving.isNotEmpty()) {
        val items = actions.moving
        FolderPicker(
            title = if (items.size == 1) "Move “${items[0].name}”" else "Move ${items.size} items",
            confirm = "Move here",
            exclude = items.filter { it.folder }.map { it.uuid }.toSet(),
            onPick = { uuid, _ -> actions.move(items, uuid); onConfirmed() },
            onDismiss = { actions.moving = emptyList() },
        )
    }
    if (actions.trashing.isNotEmpty()) {
        val items = actions.trashing
        ConfirmDialog(
            title = if (items.size == 1) "Move “${items[0].name}” to the trash?" else "Move ${items.size} items to the trash?",
            text = "You can restore items from the trash.",
            confirm = "Move to trash",
            onConfirm = { actions.trash(items); onConfirmed() },
            onDismiss = { actions.trashing = emptyList() },
        )
    }
    if (actions.deleting.isNotEmpty()) {
        val items = actions.deleting
        ConfirmDialog(
            title = if (items.size == 1) "Delete “${items[0].name}” for ever?" else "Delete ${items.size} items for ever?",
            text = "This cannot be undone.",
            confirm = "Delete",
            destructive = true,
            onConfirm = { actions.deleteForever(items); onConfirmed() },
            onDismiss = { actions.deleting = emptyList() },
        )
    }
    actions.leaving?.let { item ->
        // There is no undo: only the owner can share the item again (review 55).
        ConfirmDialog(
            title = "Remove “${item.name}” from your shared items?",
            text = "You lose access to it. Only the owner can share it with you again.",
            confirm = "Remove",
            destructive = true,
            onConfirm = { actions.leave(item) },
            onDismiss = { actions.leaving = null },
        )
    }
    actions.details?.let { DetailsSheet(it) { actions.details = null } }
    actions.linking?.let { LinkSheet(it) { actions.linking = null } }
    actions.sharing?.let { ShareSheet(it) { actions.sharing = null } }
}

@Composable
private fun ItemMenu(item: Item, listing: Listing, offline: Boolean, a: ItemActions, close: () -> Unit) {
    val context = LocalContext.current
    val own = item.source is Source.Own || item.source is Source.SharedOut
    val trash = listing == Listing.Trash
    val loggedIn = context.app.account.session != null
    fun act(block: () -> Unit) = { close(); block() }
    ModalBottomSheet(onDismissRequest = close) {
        Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState())) {
            Row(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                ItemThumb(item, size = 48.dp)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                    Text(item.subtitle(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            HorizontalDivider()
            when {
                trash -> {
                    SheetAction(Icons.SettingsBackupRestore, "Restore", act { a.restore(listOf(item)) })
                    if (!item.folder) SheetAction(Icons.Download, "Download", act { a.download(listOf(item)) })
                    SheetAction(Icons.DeleteForever, "Delete for ever", act { a.deleting = listOf(item) }, destructive = true)
                }
                else -> {
                    if (!item.folder) SheetAction(Icons.OpenInNew, "Open with", act { OpenWith.open(context, item) })
                    if (!item.folder) SheetAction(Icons.Share, "Send a copy", act { OpenWith.share(context, listOf(item)) })
                    // A folder downloads through the own-drive tree; shared and link folders open to download files.
                    if (!item.folder || own) SheetAction(Icons.Download, "Download", act { a.download(listOf(item)) })
                    if (!item.folder && loggedIn && listing != Listing.Offline) {
                        if (offline) SheetAction(Icons.OfflinePinFill, "Remove offline copy", act { a.removeOffline(listOf(item)) })
                        else SheetAction(Icons.OfflinePin, "Keep offline", act { a.offline(listOf(item)) })
                    }
                    if (listing == Listing.Offline) SheetAction(Icons.OfflinePinFill, "Remove offline copy", act { a.removeOffline(listOf(item)) })
                    if (own) {
                        SheetAction(Icons.Link, "Public link", act { a.linking = item })
                        SheetAction(Icons.Group, "Share with Filen users", act { a.sharing = item })
                        SheetAction(if (item.favorite) Icons.StarFill else Icons.Star, if (item.favorite) "Remove from favourites" else "Add to favourites", act { a.favorite(listOf(item), !item.favorite) })
                        SheetAction(Icons.DriveFileRenameOutline, "Rename", act { a.renaming = item })
                        SheetAction(Icons.DriveFileMove, "Move", act { a.moving = listOf(item) })
                    }
                    if (own && item.parent.isNotEmpty() && listing !is Listing.Dir) SheetAction(Icons.Folder, "Show in folder", act { a.showFolder(item) })
                    SheetAction(Icons.Info, "Details", act { a.details = item })
                    if (own) {
                        SheetAction(Icons.Delete, "Move to trash", act { a.trashing = listOf(item) }, destructive = true)
                    }
                    if (item.source is Source.SharedIn && listing == Listing.SharedIn) {
                        SheetAction(Icons.Logout, "Remove from my shared items", act { a.leaving = item }, destructive = true)
                    }
                }
            }
        }
    }
}

