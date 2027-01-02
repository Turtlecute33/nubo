package app.nubo.drive

import app.nubo.api.ApiException
import app.nubo.crypto.Bytes
import app.nubo.crypto.DataKey
import app.nubo.crypto.MetaKey
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.UUID

/**
 * Writes to the own drive (research F-60..F-66), each under the drive-write lock. After a write that puts
 * items into a folder, [Sharing.propagate] adds them to the folder's shares and links (F-53).
 */
class Ops internal constructor(private val drive: Drive) {
    private val api get() = drive.api

    /** [uuid]: the same one for a second try after a lost answer, so that the server knows the folder. */
    suspend fun createFolder(parent: String, name: String, uuid: String = UUID.randomUUID().toString()): Item = drive.guard {
        val clean = NameRules.clean(name)
        val ring = drive.keys()
        val now = System.currentTimeMillis()
        val meta = JSONObject().put("name", clean).put("creation", now).toString()
        val result = drive.lock.write {
            api.post(
                "/v3/dir/create",
                JSONObject().put("uuid", uuid).put("name", ring.encryptMeta(meta)).put("nameHashed", ring.hashName(clean)).put("parent", parent),
            )
        }
        // A folder with this name was there already: the server gives its UUID and makes no new folder.
        val made = result.optString("uuid").ifEmpty { uuid }
        val item = Item(uuid = made, parent = parent, name = clean, folder = true, modified = now, created = now, uploaded = now)
        drive.invalidate(Listing.Dir(parent))
        if (made == uuid) drive.sharing.propagateAfter(parent, listOf(item))
        item
    }

    suspend fun rename(item: Item, name: String): Item = drive.guard {
        val clean = NameRules.clean(name)
        if (clean == item.name) return@guard item
        val ring = drive.keys()
        // Rows of "Shared by me" have no parent: read it, because the name check needs the folder.
        val parent = item.parent.ifEmpty { drive.item(item.uuid, item.folder)?.parent ?: throw IOException("The item is not there any more") }
        val hashed = ring.hashName(clean)
        val renamed = item.copy(name = clean)
        drive.lock.write {
            // Only another item with the same name blocks; a change of letter case is a rename of the same item.
            val clash = api.post(if (item.folder) "/v3/dir/exists" else "/v3/file/exists", JSONObject().put("nameHashed", hashed).put("parent", parent))
            if (clash.optBoolean("exists") && clash.optString("uuid") != item.uuid) throw IOException("An item with this name is in the folder")
            if (item.folder) {
                api.post(
                    "/v3/dir/metadata",
                    JSONObject().put("uuid", item.uuid).put("nameHashed", hashed).put("name", ring.encryptMeta(renamed.metaJson())),
                )
            } else {
                api.post(
                    "/v3/file/metadata",
                    JSONObject().put("uuid", item.uuid).put("name", fieldKey(item).encrypt(clean)).put("nameHashed", hashed)
                        .put("metadata", ring.encryptMeta(renamed.metaJson())),
                )
            }
        }
        drive.invalidate(Listing.Dir(parent), Listing.Recents, Listing.Favorites, Listing.Links, Listing.SharedOut)
        drive.changeOffline(item.uuid) { it.copy(name = clean) }
        drive.sharing.renamedAfter(renamed)
        renamed
    }

    /** Moves [items] into [to]. Items with a name that is in [to] already stay; the count of them is returned. */
    suspend fun move(items: List<Item>, to: String): Int = drive.guard {
        val ring = drive.keys()
        var skipped = 0
        val moved = ArrayList<Item>()
        // An error in the middle: the items before it moved, so the lists and the shares get them (also in the other
        // writes of many items below).
        try {
            drive.lock.write {
                for (item in items) {
                    if (item.parent == to || item.uuid == to) continue
                    val clash = api.post(if (item.folder) "/v3/dir/exists" else "/v3/file/exists", JSONObject().put("nameHashed", ring.hashName(item.name)).put("parent", to))
                    if (clash.optBoolean("exists")) {
                        skipped++
                        continue
                    }
                    api.post(if (item.folder) "/v3/dir/move" else "/v3/file/move", JSONObject().put("uuid", item.uuid).put("to", to))
                    moved += item.copy(parent = to)
                }
            }
        } finally {
            // Recents, Favourites and Links hold the parent too: the next move or rename from there needs the new one.
            val lists = items.map { Listing.Dir(it.parent) } + listOf(Listing.Dir(to), Listing.Recents, Listing.Favorites, Listing.Links, Listing.SharedOut)
            drive.invalidate(*lists.distinct().toTypedArray())
            for (item in moved) drive.changeOffline(item.uuid) { it.copy(parent = to) }
            if (moved.isNotEmpty()) drive.sharing.propagateAfter(to, moved)
        }
        skipped
    }

    /**
     * A name for a new upload of [size] bytes into [parent]: [name] when it is free, null when a file with this
     * name and size is there (the same file, also under one of the next names), else "name (n).ext" with the first
     * free n.
     */
    suspend fun freeName(parent: String, name: String, size: Long): String? = drive.guard {
        val ring = drive.keys()
        suspend fun existing(n: String): String? =
            api.post("/v3/file/exists", JSONObject().put("nameHashed", ring.hashName(n)).put("parent", parent))
                .takeIf { it.optBoolean("exists") }?.optString("uuid")?.takeIf { it.isNotEmpty() && it != "null" }
        for (n in 0..MAX_COPIES) {
            val candidate = numbered(name, if (n == 0) "" else "$n")
            val there = existing(candidate) ?: return@guard candidate
            if (size >= 0 && drive.item(there, folder = false)?.size == size) return@guard null
        }
        numbered(name, Bytes.alnum(8))
    }

    suspend fun trash(items: List<Item>) = drive.guard {
        try {
            drive.lock.write {
                for (item in items) api.post(if (item.folder) "/v3/dir/trash" else "/v3/file/trash", JSONObject().put("uuid", item.uuid))
            }
        } finally {
            drive.invalidate(null)
        }
    }

    /** Puts trashed items back where they were. */
    suspend fun restore(items: List<Item>) = drive.guard {
        val restored = ArrayList<Item>()
        try {
            drive.lock.write {
                for (item in items) {
                    try {
                        api.post(if (item.folder) "/v3/dir/restore" else "/v3/file/restore", JSONObject().put("uuid", item.uuid))
                    } catch (e: ApiException) {
                        if (e.code !in NOT_IN_TRASH) throw e // a second try after an error: it is restored already
                    }
                    restored += item
                }
            }
        } finally {
            drive.invalidate(null)
            // The answer has no parent: read each item again, so that shares and links of its folder get it (F-63).
            for (item in restored) {
                val back = try {
                    drive.item(item.uuid, item.folder)
                } catch (_: ApiException) {
                    null
                } catch (_: IOException) {
                    // No network: each next item would wait for its retries too.
                    drive.warn(Sharing.MISSED)
                    break
                } ?: continue
                drive.sharing.propagateAfter(back.parent, listOf(back))
            }
        }
    }

    suspend fun deleteForever(items: List<Item>) = drive.guard {
        try {
            drive.lock.write {
                for (item in items) {
                    api.post(if (item.folder) "/v3/dir/delete/permanent" else "/v3/file/delete/permanent", JSONObject().put("uuid", item.uuid))
                }
            }
        } finally {
            drive.invalidate(Listing.Trash)
        }
    }

    suspend fun emptyTrash() = drive.guard {
        drive.lock.write { api.post("/v3/trash/empty") }
        drive.invalidate(Listing.Trash)
    }

    suspend fun favorite(items: List<Item>, value: Boolean) = drive.guard {
        try {
            drive.lock.write {
                for (item in items) {
                    api.post(
                        "/v3/item/favorite",
                        JSONObject().put("uuid", item.uuid).put("type", if (item.folder) "folder" else "file").put("value", if (value) 1 else 0),
                    )
                    drive.changeOffline(item.uuid) { it.copy(favorite = value) }
                }
            }
        } finally {
            val lists = items.map { Listing.Dir(it.parent) } + listOf(Listing.Favorites, Listing.Recents, Listing.Links)
            drive.invalidate(*lists.distinct().toTypedArray())
        }
    }

    /** The colour of a folder in all Filen apps (F-66): one of [COLORS]. */
    suspend fun color(folder: Item, color: String) = drive.guard {
        drive.lock.write { api.post("/v3/dir/color", JSONObject().put("uuid", folder.uuid).put("color", color)) }
        drive.invalidate(Listing.Dir(folder.parent), Listing.Favorites, Listing.Links, Listing.SharedOut)
    }

    companion object {
        /** The folder colours that every Filen app knows. */
        val COLORS = listOf("default", "blue", "green", "purple", "red", "gray")
        private const val MAX_COPIES = 50
        private val NOT_IN_TRASH = setOf("file_not_in_trash", "folder_not_in_trash")

        /** "photo.jpg" and "2" give "photo (2).jpg"; an empty [mark] gives [name]. */
        fun numbered(name: String, mark: String): String {
            if (mark.isEmpty()) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return name.substring(0, dot) + " ($mark)" + name.substring(dot)
        }

        /**
         * The key of the per-file name, size and MIME fields (research F-43): `003` with the key bytes for v3
         * files, `002` with the key text for older ones.
         */
        fun fieldKey(item: Item): MetaKey = fieldKey(item.dataKey(), item.version)

        fun fieldKey(key: DataKey, version: Int): MetaKey = if (version >= 3) key else key.asMasterKey()
    }
}

/** Name rules of the official clients (research F-44). */
object NameRules {
    private val FORBIDDEN = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val RESERVED = Regex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$", RegexOption.IGNORE_CASE)

    /** The name in NFC, or an [IOException] with the reason. */
    fun clean(name: String): String {
        val n = Normalizer.normalize(name, Normalizer.Form.NFC)
        val problem = when {
            n.isEmpty() -> "Enter a name"
            n.encodeToByteArray().size > 255 -> "The name is too long"
            n == "." || n == ".." -> "This name is not allowed"
            n.any { it < ' ' || it == '\u007f' } -> "The name has a control character"
            n.any { it in FORBIDDEN } -> "A name cannot contain / \\ : * ? \" < > |"
            n.endsWith('.') || n.endsWith(' ') -> "A name cannot end with a dot or a space"
            n.startsWith(' ') -> "A name cannot start with a space"
            RESERVED.matches(n) -> "This name is reserved"
            else -> null
        }
        if (problem != null) throw IOException(problem)
        return n
    }

    /** Null when [name] is valid, else the reason. For the name dialog. */
    fun problem(name: String): String? = runCatching { clean(name) }.exceptionOrNull()?.message
}
