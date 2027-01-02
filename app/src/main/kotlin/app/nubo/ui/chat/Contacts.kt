package app.nubo.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.nubo.NuboApp
import app.nubo.chat.Contact
import app.nubo.chat.ContactRequest
import app.nubo.chat.Person
import app.nubo.ui.components.NameDialog
import app.nubo.ui.components.userText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The contacts and the contact requests, for "New chat" and for a share with other Filen users. */
@Stable
class ContactsModel(private val app: NuboApp, private val scope: CoroutineScope) {
    var contacts by mutableStateOf<List<Contact>?>(null)
        private set
    var requests by mutableStateOf<List<ContactRequest>>(emptyList())
        private set
    var refreshing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun refresh() {
        scope.launch { load() }
    }

    suspend fun load() {
        refreshing = true
        error = null
        try {
            contacts = app.chats.contacts()
            requests = app.chats.requests()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = userText(e)
        }
        refreshing = false
    }
}

/** A person: the nickname with the email under it, or only the email. */
@Composable
internal fun PersonRow(person: Person, modifier: Modifier = Modifier, support: String? = null, trailing: (@Composable () -> Unit)? = null) {
    val second = support ?: person.email.takeIf { person.nick.isNotBlank() }
    ListItem(
        modifier = modifier,
        leadingContent = { Initial(person.name, 40.dp) },
        supportingContent = second?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        trailingContent = trailing,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(person.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** A request of another user, with its answers. */
@Composable
internal fun IncomingRequest(r: ContactRequest, onAnswer: (accept: Boolean) -> Unit) {
    PersonRow(r.person) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { onAnswer(false) }) { Text("Deny") }
            FilledTonalButton(onClick = { onAnswer(true) }) { Text("Accept") }
        }
    }
}

/** A request that waits for the answer of the other user. */
@Composable
internal fun SentRequest(r: ContactRequest) = PersonRow(r.person, support = "Waits for an answer")

/** Asks for the email of a Filen account. [onSend] gets it in lower case. */
@Composable
internal fun AddContactDialog(onSend: (email: String) -> Unit, onDismiss: () -> Unit) = NameDialog(
    "Add a contact",
    "",
    "Send request",
    { onSend(it.lowercase()) },
    onDismiss,
    problem = { if (it.length in 3..255 && '@' in it && it.none(Char::isWhitespace)) null else "" },
)
