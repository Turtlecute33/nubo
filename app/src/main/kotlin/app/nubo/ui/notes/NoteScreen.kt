package app.nubo.ui.notes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.nubo.NuboApp
import app.nubo.api.ApiException
import app.nubo.app
import app.nubo.notes.Check
import app.nubo.notes.Note
import app.nubo.notes.NoteConflict
import app.nubo.notes.NoteContent
import app.nubo.notes.NoteText
import app.nubo.notes.NoteType
import app.nubo.ui.Icons
import app.nubo.ui.act
import app.nubo.ui.components.ErrorState
import app.nubo.ui.components.IconAction
import app.nubo.ui.components.LoadingBox
import app.nubo.ui.components.NameDialog
import app.nubo.ui.components.PrivateTextInput
import app.nubo.ui.components.userText
import app.nubo.ui.nav.LocalNav
import app.nubo.ui.viewer.textBlocks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One checklist row in the editor. */
@Stable
internal class CheckRow(val id: Long, text: String, done: Boolean) {
    val field = TextFieldState(text)
    var done by mutableStateOf(done)
}

internal enum class SaveState { IDLE, SAVING, SAVED, FAILED }

/**
 * The open note: its content, the edits, and the saves. A save runs a short time after the last edit, when the
 * app goes to the background, and when the editor closes. Saves run in the app scope, one at a time. [NoteEditors]
 * keeps the editor until its text is on the server. DESIGN §12.
 */
@Stable
internal class NoteEditor(private val app: NuboApp, private val uuid: String) {
    var note by mutableStateOf(app.notes.find(uuid))
        private set

    /** The type of the loaded content; the list can be older. */
    var type by mutableStateOf<NoteType?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var state by mutableStateOf(SaveState.IDLE)
        private set

    val body = TextFieldState()
    val rows = mutableStateListOf<CheckRow>()

    /** The row that gets the focus next. */
    var focus by mutableStateOf<Long?>(null)

    /** Rich text and unknown types, read only: the text only, in blocks for a lazy list. */
    var blocks by mutableStateOf<List<String>>(emptyList())
        private set

    /** True while the text of the editor changes for another reason than the user: a conflict or a new type. */
    private var busy by mutableStateOf(false)

    /** The screens that show this editor: 0 or 1, and 2 for a moment in a rotation. */
    private var screens = 0

    /** The server text that the edits start from: a save stops when the server has other text (N-69). */
    private var base = ""

    /** [current] right after the load or the last save: a save runs only when the text is different. */
    private var clean = ""

    /** The texts of the last saves with no good answer: the server can have one of them (then it is no conflict). */
    private var sent = emptyList<String>()

    /** True after a save, until the list of notes knows it. */
    private var announce = false
    private val saves = Mutex()

    /** True while a save waits for [saves]. */
    private var waiting = false
    private var nextId = 0L

    val editable: Boolean get() = loaded && !busy && note?.editable == true && type in NoteType.writable

    suspend fun load() {
        error = null
        try {
            val n = note ?: app.notes.list().firstOrNull { it.uuid == uuid }?.also { note = it } ?: throw ApiException("file_not_found", 404)
            show(app.notes.content(n))
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = userText(e)
        }
    }

    /** Reads the note flags and title again after a menu action; a new type loads the content again. */
    suspend fun watch(): Nothing = app.notes.changed.collect {
        val n = runCatching { app.notes.list().firstOrNull { it.uuid == uuid } }.getOrNull() ?: return@collect
        note = n
        if (loaded && n.type != type) saves.withLock {
            // The edits first: they then find the new type, which is a conflict, and go to a new note.
            push()
            if (n.type != type && state != SaveState.FAILED) runCatching { replace { show(app.notes.content(n)) } }
        }
    }

    /** Runs [block], which puts another text into the editor. The user cannot type meanwhile. */
    private suspend fun replace(block: suspend () -> Unit) {
        busy = true
        try {
            block()
        } finally {
            busy = false
        }
    }

    /** The content in the server format of [type]. */
    fun current(): String = when (type) {
        NoteType.CHECKLIST -> NoteText.writeChecklist(rows.map { Check(it.field.text.toString().replace('\n', ' '), it.done) })
        NoteType.TEXT, NoteType.MD, NoteType.CODE -> body.text.toString()
        else -> clean // read only
    }

    fun open() {
        screens++
        // An editor that waited for its save: the list can have a new title or a new state of the note.
        app.notes.find(uuid)?.let { note = it }
    }

    /** The screen goes away: the last save, and then the editor. */
    fun close() {
        screens--
        save()
    }

    /** After each edit: "Saved" is not true any more. */
    fun edited() {
        if (state == SaveState.SAVED && current() != clean) state = SaveState.IDLE
    }

    fun save() {
        // A save that waits for its turn takes the newest text: one is enough.
        if (waiting) return
        waiting = true
        app.scope.launch {
            saves.withLock {
                waiting = false
                push()
            }
            // With no screen, the editor goes when the server has its text. The text tells this, not [state]: the next
            // save can run already. After a failed save, the editor and its text wait for the user.
            if (screens == 0 && (!loaded || current() == clean)) {
                if (announce) app.notes.announce()
                announce = false
                NoteEditors.remove(uuid, this@NoteEditor)
            }
        }
    }

    /** Saves the edits first, so that the type change converts the newest text. */
    fun changeType(to: NoteType) {
        app.scope.launch {
            saves.withLock {
                push()
                val n = note ?: return@withLock
                if (state == SaveState.FAILED) return@withLock
                try {
                    replace {
                        app.notes.changeType(n, to)
                        note = n.copy(type = to)
                        show(app.notes.content(n))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.messenger.show(userText(e))
                }
            }
        }
    }

    fun addRow(after: CheckRow?) {
        val at = after?.let { rows.indexOf(it) + 1 } ?: rows.size
        val row = CheckRow(nextId++, "", false)
        rows.add(at.coerceIn(0, rows.size), row)
        focus = row.id
    }

    fun removeRow(row: CheckRow) {
        rows.remove(row)
        if (rows.isEmpty()) addRow(null)
    }

    private suspend fun show(c: NoteContent) {
        val to = c.type ?: note?.type
        // Not on the main thread: a note can have a million characters.
        val checks = if (to == NoteType.CHECKLIST) withContext(Dispatchers.Default) { NoteText.rows(c.text) } else emptyList()
        val parts = if (to in NoteType.writable) emptyList() else withContext(Dispatchers.Default) { textBlocks(if (to == NoteType.RICH) NoteText.plain(c.text) else c.text) }
        type = to
        base = c.text
        sent = emptyList()
        blocks = parts
        clean = c.text
        if (to == NoteType.CHECKLIST) {
            rows.clear()
            checks.forEach { rows += CheckRow(nextId++, it.text, it.done) }
        } else if (to in NoteType.writable) {
            body.setTextAndPlaceCursorAtEnd(c.text)
        }
        clean = current()
        if (state == SaveState.FAILED) state = SaveState.IDLE
    }

    private suspend fun push() {
        val n = note ?: return
        val t = type ?: return
        if (!editable) return
        val text = current()
        if (text == clean) {
            // The user took the edit back that did not save.
            if (state == SaveState.FAILED) state = SaveState.IDLE
            return
        }
        state = SaveState.SAVING
        val known = (sent + base).toSet()
        sent = (sent + text).distinct().takeLast(4)
        try {
            app.notes.save(n, t, text, known)
            sent = emptyList()
            base = text
            clean = text
            announce = true
            state = if (current() == clean) SaveState.SAVED else SaveState.IDLE
        } catch (c: NoteConflict) {
            // Keep both (N-69): this text goes to a new note, and the editor shows the text of the other device. The
            // text now, with what the user typed during the save.
            try {
                replace {
                    app.notes.create(NoteText.cut(n.title.ifBlank { "Untitled" }, 240) + " (conflict)", t, current())
                    show(c.remote)
                }
                state = SaveState.SAVED
                app.messenger.show("The note changed on another device. Your text is in a new note.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = SaveState.FAILED
                app.messenger.show(userText(e))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state = SaveState.FAILED
            app.messenger.show(userText(e))
        }
    }
}

/**
 * The editors of the open notes, and of the notes whose text did not get to the server yet: a rotation, the app lock or
 * Back must not lose it. In memory only, like all note text (DESIGN §6). Main thread.
 */
internal object NoteEditors {
    private val map = HashMap<String, NoteEditor>()

    fun get(app: NuboApp, uuid: String): NoteEditor = map.getOrPut(uuid) { NoteEditor(app, uuid) }

    fun remove(uuid: String, editor: NoteEditor) {
        map.remove(uuid, editor)
    }

    /** At logout. */
    fun clear() = map.clear()
}

/** A note: text, Markdown and code in one text field; a checklist as rows; rich text read-only. */
@Composable
fun NoteScreen(uuid: String) {
    val app = LocalContext.current.app
    val nav = LocalNav.current
    val editor = remember(uuid) { NoteEditors.get(app, uuid) }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    LaunchedEffect(editor) { if (!editor.loaded) editor.load() }
    LaunchedEffect(editor) {
        snapshotFlow { editor.current() }.collectLatest {
            editor.edited()
            delay(SAVE_DELAY_MS)
            editor.save()
        }
    }
    LaunchedEffect(editor) { editor.watch() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { editor.save() }
    DisposableEffect(editor) {
        editor.open()
        onDispose { editor.close() }
    }
    val note = editor.note

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val canRename = note != null && note.canWrite && note.key != null && !note.trash
                    Column(Modifier.clickable(enabled = canRename, onClickLabel = "Rename") { renaming = true }) {
                        Text(note?.label.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        status(editor, note)?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                },
                navigationIcon = { IconAction(Icons.ArrowBack, "Back", nav::back) },
                actions = {
                    if (editor.state == SaveState.FAILED) IconAction(Icons.Replay, "Save again", { editor.save() })
                    if (note != null) IconAction(Icons.MoreVert, "More", { editor.save(); menu = true })
                },
            )
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).imePadding()) {
            when {
                !editor.loaded && editor.error != null -> ErrorState(editor.error.orEmpty(), { app.scope.launch { editor.load() } }, Modifier.fillMaxSize())
                !editor.loaded -> LoadingBox(Modifier.fillMaxSize())
                editor.type == NoteType.CHECKLIST -> Checklist(editor)
                editor.type == NoteType.TEXT || editor.type == NoteType.MD || editor.type == NoteType.CODE -> TextBody(editor)
                else -> ReadOnly(editor.blocks)
            }
        }
    }
    if (menu && note != null) NoteMenu(note, onOpen = null, onDeleted = nav::back, changeType = editor::changeType) { menu = false }
    if (renaming && note != null) {
        NameDialog("Rename note", note.title, "Rename", { t -> app.act { app.notes.rename(note, t) } }, { renaming = false }, problem = { if (validTitle(it)) null else "" })
    }
}

private fun status(editor: NoteEditor, note: Note?): String? = when {
    note == null || !editor.loaded -> null
    editor.state == SaveState.SAVING -> "Saving…"
    editor.state == SaveState.FAILED -> "Not saved"
    note.trash -> "In the trash · read only"
    !note.canWrite -> "Read only"
    editor.type == NoteType.RICH -> "Rich text · read only"
    editor.type == null -> "Read only"
    editor.state == SaveState.SAVED -> "Saved"
    else -> editor.type?.label
}

@Composable
private fun TextBody(editor: NoteEditor) {
    val code = editor.type == NoteType.CODE
    val colors = MaterialTheme.colorScheme
    val style = if (code) MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyLarge
    // Note text is private: the keyboard must not learn it (DESIGN §7).
    PrivateTextInput {
        BasicTextField(
            state = editor.body,
            readOnly = !editor.editable,
            textStyle = style.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(
                capitalization = if (code) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
                autoCorrectEnabled = !code,
            ),
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
            decorator = { inner ->
                Box {
                    if (editor.body.text.isEmpty() && editor.editable) Text("Write here", style = style, color = colors.onSurfaceVariant)
                    inner()
                }
            },
        )
    }
}

@Composable
private fun Checklist(editor: NoteEditor) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp)) {
        items(editor.rows, key = { it.id }) { row -> CheckItem(editor, row, Modifier.animateItem()) }
        if (editor.editable) {
            item(key = "add") {
                Row(
                    Modifier.fillMaxWidth().clickable(onClickLabel = "Add item") { editor.addRow(null) }.padding(horizontal = 24.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Add, null, tint = MaterialTheme.colorScheme.primary)
                    Text("Add item", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 20.dp))
                }
            }
        }
    }
}

@Composable
private fun CheckItem(editor: NoteEditor, row: CheckRow, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(editor.focus) {
        if (editor.focus == row.id) {
            focus.requestFocus()
            editor.focus = null
        }
    }
    val style: TextStyle = MaterialTheme.typography.bodyLarge.let {
        if (row.done) it.copy(color = colors.onSurfaceVariant, textDecoration = TextDecoration.LineThrough) else it.copy(color = colors.onSurface)
    }
    Row(modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = row.done, onCheckedChange = if (editor.editable) ({ row.done = it }) else null)
        PrivateTextInput {
            BasicTextField(
                state = row.field,
                readOnly = !editor.editable,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = style,
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                onKeyboardAction = { editor.addRow(row) },
                modifier = Modifier.weight(1f).padding(vertical = 12.dp).focusRequester(focus),
            )
        }
        if (editor.editable) IconAction(Icons.Close, "Remove item", { editor.removeRow(row) })
    }
}

/** Rich text and unknown types: the text only, never the HTML (N-93). The top bar tells that the note is read only. */
@Composable
private fun ReadOnly(blocks: List<String>) {
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)) {
            items(blocks.size, key = { it }) { Text(blocks[it], style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

/** The time after the last edit before a save (DESIGN §12). */
private const val SAVE_DELAY_MS = 1_500L
