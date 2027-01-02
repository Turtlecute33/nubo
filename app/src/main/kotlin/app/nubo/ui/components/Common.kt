package app.nubo.ui.components

import android.content.Context
import android.content.Intent
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.nubo.api.ApiException
import app.nubo.drive.NameRules
import app.nubo.drive.WriteLock
import app.nubo.net.Transport
import java.io.IOException
import java.security.GeneralSecurityException

/** The one place that turns an exception into text for the user. Never shows names, keys, paths or server text. */
fun userText(e: Throwable): String = when (e) {
    is ApiException -> e.userText
    is GeneralSecurityException -> "The data cannot be decrypted"
    else -> (e as? IOException)?.let(::ownText) ?: "The operation failed (${e.javaClass.simpleName})"
}

/**
 * The app puts its own text in a plain [IOException]. The subclasses of the system (FileNotFoundException, …)
 * and a wrapped cause can hold a path or a URI. The system also puts paths in some plain ones. All these show
 * no text (review 70).
 */
private fun ownText(e: IOException): String? = e.message?.takeIf {
    (e.javaClass == IOException::class.java || e is Transport.TooLarge || e is WriteLock.Busy) &&
        it.length < 80 && it != e.cause?.toString() && !SYSTEM_TEXT.containsMatchIn(it)
}

/** A path ("/data/…") or a URI ("content://…"). */
private val SYSTEM_TEXT = Regex("""(^|\s)/\w|\w:/""")

/** Opens an https [url] in the browser. Nothing happens when the device has no browser. */
fun openLink(context: Context, url: String) {
    if (url.startsWith("https://")) runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
}

/** The keyboard must not learn from the fields in [content] (passwords, 2FA codes). DESIGN §7. */
@Composable
fun PrivateTextInput(content: @Composable () -> Unit) = InterceptPlatformTextInput(
    interceptor = { request, next ->
        next.startInputMethod(
            PlatformTextInputMethodRequest { info ->
                request.createInputConnection(info).also {
                    info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                }
            },
        )
    },
    content = content,
)

/**
 * A field for a password: hidden unless [shown], with no copy or cut, and a keyboard that does not learn. Make [state]
 * with `remember { TextFieldState() }`: the saveable form would put the password into the saved state. Accessibility
 * services get dots too: the secure field of Compose 1.13 gives them the plain password.
 */
@Composable
fun PasswordField(
    state: TextFieldState,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shown: Boolean = false,
    error: Boolean = false,
    support: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    imeAction: ImeAction = ImeAction.Done,
    onGo: (() -> Unit)? = null,
) = PrivateTextInput {
    OutlinedSecureTextField(
        state = state,
        modifier = modifier.semantics { if (!shown) editableText = AnnotatedString("•".repeat(state.text.length)) },
        enabled = enabled,
        label = { Text(label) },
        trailingIcon = trailing,
        supportingText = support?.let { { Text(it) } },
        isError = error,
        inputTransformation = InputTransformation.maxLengthTrim(1024),
        textObfuscationMode = if (shown) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        onKeyboardAction = { default -> if (onGo != null) onGo() else default() },
    )
}

/** The title of a group of list rows. [inset] is the left margin: 16 dp on a screen, 24 dp in a sheet. */
@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, inset: Dp = 16.dp) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.semantics { heading() }.padding(start = inset, end = inset, top = 20.dp, bottom = 6.dp),
    )
}

/**
 * A list row with a switch. The full row is the touch target. [text] is for a state or a condition that the
 * title does not tell; it does not say the title again. [busy] shows a loading indicator in place of the switch.
 */
@Composable
fun Toggle(
    icon: ImageVector,
    title: String,
    text: String?,
    checked: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        leadingContent = { Icon(icon, null) },
        supportingContent = text?.let { { Text(it) } },
        trailingContent = {
            if (busy) LoadingIndicator(Modifier.size(32.dp)) else Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
    ) { Text(title) }
}

/**
 * A list row of a settings screen: an icon, a title and an optional value. [trailing] tells where a tap goes: a
 * chevron for a screen of the app, [app.nubo.ui.Icons.OpenInNew] for the browser, nothing for an action in place.
 * With no [onClick] the row only shows its value.
 */
@Composable
fun SettingRow(icon: ImageVector, title: String, text: String? = null, trailing: ImageVector? = null, onClick: (() -> Unit)? = null) {
    val leading: @Composable () -> Unit = { Icon(icon, null) }
    val supporting: (@Composable () -> Unit)? = text?.let { { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) } }
    val end: (@Composable () -> Unit)? = trailing?.let { { Icon(it, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) } }
    val colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    if (onClick == null) {
        ListItem(leadingContent = leading, supportingContent = supporting, trailingContent = end, colors = colors) { Text(title) }
    } else {
        ListItem(onClick = onClick, leadingContent = leading, supportingContent = supporting, trailingContent = end, colors = colors) { Text(title) }
    }
}

/** A problem that needs the user: a title, one sentence and one button. */
@Composable
fun Notice(title: String, text: String, action: String, onAction: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
fun IconAction(icon: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    IconButton(onClick = onClick, modifier = modifier, enabled = enabled) { Icon(icon, description) }
}

@Composable
fun LoadingBox(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { LoadingIndicator() }
}

/** An icon in a soft expressive shape, a title, a message and an optional button. */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    message: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(96.dp).background(MaterialTheme.colorScheme.secondaryContainer, MaterialShapes.Cookie9Sided.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Spacer(Modifier.height(20.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        if (message != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(20.dp))
            FilledTonalButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
fun ErrorState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) = EmptyState(
    icon = app.nubo.ui.Icons.CloudOff,
    title = "Cannot load",
    message = message,
    actionLabel = "Try again",
    onAction = onRetry,
    modifier = modifier,
)

/** A yes/no question. [destructive] colours the confirm button as an error. */
@Composable
fun ConfirmDialog(
    title: String,
    text: String?,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = text?.let { { Text(it) } },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }) {
                Text(confirm, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * One text field in a dialog: a new folder name, a rename, a note title. The name part before the extension is
 * selected. [problem] gives the reason why the trimmed text is not valid, or null: the rules of Filen for a file name
 * by default. An empty reason only stops the confirm button.
 */
@Composable
fun NameDialog(
    title: String,
    initial: String,
    confirm: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    problem: (String) -> String? = NameRules::problem,
) {
    val stem = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, stem))) }
    val focus = remember { FocusRequester() }
    val name = value.text.trim()
    val bad = problem(name)
    val submit = { if (bad == null) { onDismiss(); onConfirm(name) } }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            // File and folder names are private: the keyboard must not learn them (review 69).
            PrivateTextInput {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    isError = value.text.isNotEmpty() && bad != null,
                    supportingText = bad?.takeIf { value.text.isNotEmpty() && it.isNotEmpty() }?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
        },
        confirmButton = { TextButton(onClick = submit, enabled = bad == null) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** One row of a bottom-sheet menu. [destructive] colours it as an error. */
@Composable
fun SheetAction(icon: ImageVector, label: String, onClick: () -> Unit, destructive: Boolean = false) {
    val color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    ListItem(
        onClick = onClick,
        leadingContent = { Icon(icon, null, tint = color) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.padding(horizontal = 8.dp),
    ) { Text(label, color = color) }
}
