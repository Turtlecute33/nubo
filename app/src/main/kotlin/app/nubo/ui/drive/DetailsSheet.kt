package app.nubo.ui.drive

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.nubo.app
import app.nubo.drive.FolderSize
import app.nubo.drive.Item
import app.nubo.drive.Ops
import app.nubo.drive.Source
import app.nubo.ui.Icons
import app.nubo.ui.components.SectionHeader
import app.nubo.ui.components.folderColor
import app.nubo.ui.components.userText
import app.nubo.ui.share.SheetHeader
import app.nubo.util.Format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.NumberFormat

/** What is known of one item: its type, size and times. An own folder also shows what it holds, and its colour. */
@Composable
fun DetailsSheet(item: Item, onDismiss: () -> Unit) {
    val app = LocalContext.current.app
    val own = item.source is Source.Own || item.source is Source.SharedOut
    var holds by remember { mutableStateOf<FolderSize?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var color by remember { mutableStateOf(item.color.ifEmpty { "default" }) }

    if (item.folder && own) LaunchedEffect(item.uuid) {
        try {
            holds = app.drive.folderSize(item.uuid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = userText(e)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            SheetHeader(item.copy(color = color), "Details")
            HorizontalDivider(Modifier.padding(bottom = 8.dp))
            if (item.folder) {
                if (own) {
                    val wait = if (error == null) "…" else "Not known"
                    Detail("Size", holds?.let { Format.size(it.size) } ?: wait)
                    Detail("Contains", holds?.let { plural(it.files, "file") + ", " + plural(it.folders, "folder") } ?: wait)
                }
            } else {
                Detail("Size", "${Format.size(item.size)} (${NumberFormat.getIntegerInstance().format(item.size)} bytes)")
                Detail("Type", item.mime)
                Detail("Changed", Format.dateTime(item.modified))
            }
            Detail("Created", Format.dateTime(item.created))
            Detail("Added to Filen", Format.dateTime(item.uploaded))
            if (item.folder && own) {
                SectionHeader("Colour", inset = 24.dp)
                Row(Modifier.padding(horizontal = 24.dp, vertical = 4.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (name in Ops.COLORS) Swatch(item.copy(color = name), name, name == color) {
                        val old = color
                        color = name
                        error = null
                        // The app scope: closing the sheet does not stop the write.
                        app.scope.launch {
                            try {
                                app.drive.ops.color(item, name)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                color = old
                                error = userText(e)
                            }
                        }
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) }
        }
    }
}

/** One line; nothing when the value is not known. */
@Composable
private fun Detail(label: String, value: String) {
    if (value.isEmpty()) return
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 24.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(2f))
    }
}

/** A folder colour to pick: a 32 dp circle in a 48 dp touch target. */
@Composable
private fun Swatch(folder: Item, name: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).selectable(selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name.replaceFirstChar(Char::uppercase) },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(32.dp).background(folder.folderColor(), CircleShape), contentAlignment = Alignment.Center) {
            if (selected) Icon(Icons.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.surface)
        }
    }
}

private fun plural(n: Long, word: String): String = NumberFormat.getIntegerInstance().format(n) + " " + if (n == 1L) word else word + "s"
