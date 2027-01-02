package app.nubo.ui.share

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.nubo.app
import app.nubo.chat.Contact
import app.nubo.drive.Item
import app.nubo.drive.ShareUser
import app.nubo.ui.Icons
import app.nubo.ui.chat.AddContactDialog
import app.nubo.ui.chat.ContactsModel
import app.nubo.ui.chat.IncomingRequest
import app.nubo.ui.chat.PersonRow
import app.nubo.ui.chat.SentRequest
import app.nubo.ui.components.ConfirmDialog
import app.nubo.ui.components.IconAction
import app.nubo.ui.components.LoadingBox
import app.nubo.ui.components.SectionHeader
import app.nubo.ui.components.SheetAction
import app.nubo.ui.components.userText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Shares one own item with contacts of this account, and lists and removes the users that have it. Filen accepts
 * only contacts (issue 1), so the sheet also sends and answers contact requests. Receivers get read-only access. The
 * writes run in the app scope, so that closing the sheet does not stop a folder share half way.
 */
@Composable
fun ShareSheet(item: Item, onDismiss: () -> Unit) {
    val app = LocalContext.current.app
    val sharing = app.drive.sharing
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val contacts = remember { ContactsModel(app, scope) }
    var users by remember { mutableStateOf<List<ShareUser>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    // The ID of the user whose share or removal runs, or 0 for a contact request.
    var busy by remember { mutableStateOf<Long?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<ShareUser?>(null) }

    LaunchedEffect(item.uuid, attempt) {
        error = null
        launch { contacts.load() }
        try {
            users = sharing.sharedWith(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = userText(e)
        }
    }
    LaunchedEffect(contacts) { app.chats.changed.collect { contacts.load() } }

    /** Runs a write for the user [id] in the app scope, then reads the user list again. Errors show in the sheet. */
    fun write(id: Long, done: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = id
        error = null
        app.scope.launch {
            try {
                block()
                users = sharing.sharedWith(item)
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                app.messenger.show(done)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = userText(e)
                haptics.performHapticFeedback(HapticFeedbackType.Reject)
            } finally {
                busy = null
            }
        }
    }

    fun share(c: Contact) = write(c.person.id, "Shared with ${c.person.name}") { sharing.share(item, c.person.email, c.publicKey) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = expandedSheet()) {
        Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            SheetHeader(item, "Share with Filen users")
            HorizontalDivider()
            (error ?: contacts.error)?.let { text ->
                Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    Text(text, color = MaterialTheme.colorScheme.error)
                    if (users == null || contacts.contacts == null) {
                        FilledTonalButton(onClick = { attempt++ }, modifier = Modifier.padding(top = 8.dp)) { Text("Try again") }
                    }
                }
            }
            val list = users
            val known = contacts.contacts
            if (!list.isNullOrEmpty()) {
                SectionHeader("Shared with", inset = 24.dp)
                list.forEach { user ->
                    ListItem(
                        leadingContent = { Icon(Icons.Person, null) },
                        trailingContent = { IconAction(Icons.PersonRemove, "Stop sharing with ${user.email}", { removing = user }, enabled = busy == null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) { Text(user.email, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) }
                }
            }
            SectionHeader("Your contacts", inset = 24.dp)
            when {
                list == null || known == null -> if (error == null && contacts.error == null) LoadingBox(Modifier.padding(vertical = 24.dp))
                known.isEmpty() -> Text(
                    "You can share only with your Filen contacts. Add a contact; when that person accepts, you can share.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                else -> known.filter { c -> list.none { it.id == c.person.id || it.email.equals(c.person.email, ignoreCase = true) } }.forEach { c ->
                    PersonRow(c.person, Modifier.padding(horizontal = 8.dp)) {
                        if (busy == c.person.id) LoadingIndicator(Modifier.size(32.dp))
                        else FilledTonalButton(onClick = { share(c) }, enabled = busy == null) { Text("Share") }
                    }
                }
            }
            contacts.requests.forEach { r -> if (r.incoming) IncomingRequest(r) { yes -> write(0, if (yes) "Contact added" else "Request denied") { app.chats.answer(r, accept = yes) } } else SentRequest(r) }
            SheetAction(Icons.PersonAdd, "Add a contact", { adding = true })
        }
    }
    if (adding) AddContactDialog({ email -> write(0, "Request sent") { app.chats.request(email) } }, { adding = false })
    removing?.let { user ->
        ConfirmDialog(
            title = "Stop sharing with ${user.email}?",
            text = "This user loses access to ${if (item.folder) "the folder" else "the file"}.",
            confirm = "Stop sharing",
            destructive = true,
            onConfirm = { write(user.id, "Sharing stopped") { sharing.stopSharing(item, user) } },
            onDismiss = { removing = null },
        )
    }
}
