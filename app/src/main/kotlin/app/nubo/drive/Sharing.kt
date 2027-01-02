package app.nubo.drive

import app.nubo.api.ApiException
import app.nubo.api.optText
import app.nubo.crypto.Bytes
import app.nubo.crypto.Keyring
import app.nubo.crypto.hex
import app.nubo.drive.Drive.Companion.objects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The state of the public link of one item. [url] holds the key: show it, never log it. */
data class LinkState(
    val enabled: Boolean,
    val linkUuid: String = "",
    val url: String = "",
    val expiration: String = "never",
    val hasPassword: Boolean = false,
) {
    override fun toString() = "LinkState($enabled)"
}

/** A user that an item is shared with. */
data class ShareUser(val id: Long, val email: String)

/**
 * Public links and shares with other Filen users (research F-53, F-72..F-79). A folder share or link holds a
 * copy of the metadata of every item inside, encrypted for the receiver or with the link key: so each new,
 * moved or renamed item must be added there too ([propagate], [renamed]).
 */
class Sharing internal constructor(private val drive: Drive) {
    private val api get() = drive.api

    /**
     * The copies of new items to shares and links run together ([together]); a rename and the removal of a share or a
     * link run alone ([alone]): a removal must not run between the read of the receivers and the copies, or a receiver
     * that the user just removed gets the new items.
     */
    private val changes = Semaphore(TOGETHER)
    private val single = Mutex()

    private suspend fun <T> together(block: suspend () -> T): T = changes.withPermit { block() }

    /**
     * Files run together. A folder runs alone: an upload into it that ends between the read of its tree and its share
     * would be in neither of them.
     */
    private suspend fun <T> copies(items: List<Item>, block: suspend () -> T): T = if (items.any { it.folder }) alone(block) else together(block)

    private suspend fun <T> alone(block: suspend () -> T): T = single.withLock {
        var held = 0
        try {
            while (held < TOGETHER) {
                changes.acquire()
                held++
            }
            block()
        } finally {
            repeat(held) { changes.release() }
        }
    }

    // ---- propagation (F-53) ----

    /**
     * [propagate] after a write that succeeded: a failure here does not make the write fail; the user gets a
     * warning (review 17).
     */
    suspend fun propagateAfter(parent: String, items: List<Item>) = safely { propagate(parent, items) }

    /** [renamed] after a rename that succeeded, with the same rule as [propagateAfter]. */
    suspend fun renamedAfter(item: Item) = safely { renamed(item) }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            drive.warn(MISSED)
        }
    }

    /** Adds [items] (and everything inside the folders among them) to the shares and links of [parent]. */
    suspend fun propagate(parent: String, items: List<Item>) = copies(items) {
        coroutineScope {
            val links = async { api.post("/v3/item/linked", JSONObject().put("uuid", parent)) }
            val shared = async { api.post("/v3/item/shared", JSONObject().put("uuid", parent)) }
            val linkRows = links.await().optJSONArray("links").objects()
            val userRows = shared.await().optJSONArray("users").objects()
            if (linkRows.isEmpty() && userRows.isEmpty()) return@coroutineScope
            val all = withContext(Dispatchers.IO) { items + items.filter { it.folder }.flatMap { drive.tree(it.uuid) } }
            val ring = drive.keys()
            for (link in linkRows) addToLink(link.getString("linkUUID"), link.getString("linkKey"), ring, all, rootParent = null)
            for (user in userRows) shareTo(user.getString("email"), user.getString("publicKey"), all, root = null)
        }
    }

    /** After a rename: the new name goes to every share and link that holds the item. */
    suspend fun renamed(item: Item) = alone {
        coroutineScope {
            val ring = drive.keys()
            val links = async { api.post("/v3/item/linked", JSONObject().put("uuid", item.uuid)) }
            val shared = async { api.post("/v3/item/shared", JSONObject().put("uuid", item.uuid)) }
            val meta = item.metaJson()
            // RSA takes at most 382 bytes (F-27): encrypt for every user before the first call, so that a name too
            // long for a share changes no copy at all (as in [shareTo], review 18).
            val users = shared.await().optJSONArray("users").objects()
                .map { it.optLong("id") to Keyring.encryptFor(it.getString("publicKey"), meta) }
            for (link in links.await().optJSONArray("links").objects()) {
                val key = Links.metaKey(ring.decryptMeta(link.getString("linkKey")))
                api.post(
                    "/v3/item/linked/rename",
                    JSONObject().put("uuid", item.uuid).put("linkUUID", link.getString("linkUUID")).put("metadata", key.encrypt(meta)),
                )
            }
            for ((id, sealed) in users) {
                api.post("/v3/item/shared/rename", JSONObject().put("uuid", item.uuid).put("receiverId", id).put("metadata", sealed))
            }
        }
    }

    // ---- public links, owner side (F-72, F-74) ----

    suspend fun linkState(item: Item): LinkState = drive.guard {
        if (item.folder) {
            val o = api.post("/v3/dir/link/status", JSONObject().put("uuid", item.uuid))
            if (!o.optBoolean("exists")) return@guard LinkState(false)
            val key = drive.keys().decryptMeta(o.getString("key"))
            val uuid = linkUuid(o)
            LinkState(true, uuid, Links.url(true, uuid, key), o.optText("expirationText", "never"), hasPassword(o))
        } else {
            val o = api.post("/v3/file/link/status", JSONObject().put("uuid", item.uuid))
            if (!o.optBoolean("enabled")) return@guard LinkState(false)
            val uuid = linkUuid(o)
            LinkState(true, uuid, Links.url(false, uuid, item.key), o.optText("expirationText", "never"), hasPassword(o))
        }
    }

    /**
     * The link UUID from the server. It goes into the URL before the key: a "%23<key>" in it would make
     * [Links.parse] read a key of the server's choice.
     */
    private fun linkUuid(o: JSONObject): String = o.getString("uuid").takeIf(Decode::isUuid) ?: throw ApiException("bad_answer", 0)

    /** v3 file keys do not fit the link URL (research F-77): no file links for them. */
    fun canLink(item: Item): Boolean = item.folder || item.key.length == 32

    /**
     * Makes or updates the link of [item]. [expiration] is one of [EXPIRATIONS]; an empty [password] means
     * none. A folder link copies the metadata of every item inside for the link key.
     */
    suspend fun setLink(item: Item, expiration: String, password: String?): LinkState = drive.guard {
        require(expiration in EXPIRATIONS)
        if (!canLink(item)) throw IOException("Links for this file are not available")
        val salt = Links.newSalt()
        val hashed = withContext(Dispatchers.Default) { Links.hashPassword(password, salt) }
        val pw = if (password.isNullOrEmpty()) "empty" else "notempty"
        val current = linkState(item)
        if (item.folder) {
            if (current.enabled && item.uuid in halfMade) {
                api.post("/v3/dir/link/remove", JSONObject().put("uuid", item.uuid))
                createFolderLink(item)
            } else if (!current.enabled) {
                createFolderLink(item)
            }
            halfMade -= item.uuid
            api.post(
                "/v3/dir/link/edit",
                JSONObject().put("uuid", item.uuid).put("expiration", expiration).put("password", pw)
                    .put("passwordHashed", hashed).put("salt", salt).put("downloadBtn", true),
            )
        } else {
            val linkUuid = current.linkUuid.ifEmpty { UUID.randomUUID().toString() }
            drive.lock.write {
                api.post(
                    "/v3/file/link/edit",
                    JSONObject().put("uuid", linkUuid).put("fileUUID", item.uuid).put("expiration", expiration)
                        .put("password", pw).put("passwordHashed", hashed).put("salt", salt).put("downloadBtn", true).put("type", "enable"),
                )
            }
        }
        drive.invalidate(Listing.Links)
        linkState(item)
    }

    suspend fun removeLink(item: Item) = drive.guard {
        alone {
            val state = linkState(item)
            if (!state.enabled) return@alone
            drive.lock.write {
                if (item.folder) {
                    api.post("/v3/dir/link/remove", JSONObject().put("uuid", item.uuid))
                } else {
                    api.post(
                        "/v3/file/link/edit",
                        JSONObject().put("uuid", state.linkUuid).put("fileUUID", item.uuid).put("expiration", "never").put("password", "empty")
                            .put("passwordHashed", "empty").put("salt", Links.newSalt()).put("downloadBtn", false).put("type", "disable"),
                    )
                }
            }
        }
        drive.invalidate(Listing.Links)
    }

    /** Folders whose link stopped halfway and could not be removed (no network): the next try makes it again. */
    private val halfMade: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private suspend fun createFolderLink(folder: Item) {
        val ring = drive.keys()
        val linkUuid = UUID.randomUUID().toString()
        val key = if (ring.version >= 3) Bytes.random(32).hex() else Bytes.alnum(32)
        val inside = drive.tree(folder.uuid)
        try {
            drive.lock.write { addToLink(linkUuid, ring.encryptMeta(key), ring, listOf(folder) + inside, rootParent = folder.uuid) }
        } catch (e: Throwable) {
            // A half-made link exists for the server: a second try would keep it, and visitors would miss files.
            halfMade += folder.uuid
            withContext(NonCancellable) { runCatching { api.post("/v3/dir/link/remove", JSONObject().put("uuid", folder.uuid)) } }
                .onSuccess { halfMade -= folder.uuid }
            throw e
        }
    }

    /** Adds [items] to one folder link. The item [rootParent] (the link root) gets the parent "base". */
    private suspend fun addToLink(linkUuid: String, encryptedKey: String, ring: Keyring, items: List<Item>, rootParent: String?) {
        val key = Links.metaKey(ring.decryptMeta(encryptedKey))
        parallel(items) { item ->
            api.post(
                "/v3/dir/link/add",
                JSONObject().put("uuid", item.uuid).put("parent", if (item.uuid == rootParent) "base" else item.parent)
                    .put("linkUUID", linkUuid).put("type", if (item.folder) "folder" else "file")
                    .put("metadata", key.encrypt(item.metaJson())).put("key", encryptedKey).put("expiration", "never"),
            )
        }
    }

    // ---- shares with users (F-78, F-79) ----

    suspend fun sharedWith(item: Item): List<ShareUser> = drive.guard {
        api.post("/v3/item/shared", JSONObject().put("uuid", item.uuid)).optJSONArray("users").objects()
            .map { ShareUser(it.optLong("id"), it.optText("email")) }
    }

    /**
     * Shares [item] (and all inside, for a folder) with a contact of this account, by [email] and [publicKey]. Read
     * only for the receiver. Only contacts, like the official apps: for another address Filen gives the code of an ended
     * session, and for an address with no account even a made-up public key (issue 1, F-78).
     */
    suspend fun share(item: Item, email: String, publicKey: String) = drive.guard {
        val all = if (item.folder) listOf(item) + drive.tree(item.uuid) else listOf(item)
        try {
            shareTo(email, publicKey, all, root = item.uuid)
        } catch (e: ApiException) {
            if (e.sessionEnded && !api.keyRefused()) throw IOException("Filen refused this user. Only your contacts can get shares.", e)
            throw e
        } finally {
            drive.invalidate(Listing.SharedOut)
        }
    }

    suspend fun stopSharing(item: Item, user: ShareUser) = drive.guard {
        alone { api.post("/v3/item/shared/out/remove", JSONObject().put("uuid", item.uuid).put("receiverId", user.id)) }
        drive.invalidate(Listing.SharedOut)
    }

    /** Removes an item that another user shared with me from my list. */
    suspend fun leave(item: Item) = drive.guard {
        api.post("/v3/item/shared/in/remove", JSONObject().put("uuid", item.uuid))
        drive.invalidate(Listing.SharedIn)
    }

    private suspend fun shareTo(email: String, publicKey: String, items: List<Item>, root: String?) {
        // RSA-OAEP-SHA512 with a 4096-bit key takes at most 382 bytes (F-27). Check all before the first call,
        // so that a share never stops halfway (review 18).
        if (items.any { it.metaJson().encodeToByteArray().size > 382 }) throw IOException("A name is too long to share")
        parallel(items) { item ->
            val meta = item.metaJson()
            api.post(
                "/v3/item/share",
                JSONObject().put("uuid", item.uuid).put("parent", if (item.uuid == root) "none" else item.parent).put("email", email)
                    .put("type", if (item.folder) "folder" else "file").put("metadata", Keyring.encryptFor(publicKey, meta)),
            )
        }
    }

    private suspend fun parallel(items: List<Item>, call: suspend (Item) -> Unit) = coroutineScope {
        val gate = Semaphore(PARALLEL)
        items.map { item -> async { gate.withPermit { call(item) } } }.awaitAll()
    }

    private fun hasPassword(o: JSONObject): Boolean {
        val p: Any? = o.opt("password")
        return when (p) {
            is String -> p.isNotEmpty() && p != "empty" && p != "null" && p != EMPTY_HASH
            is Boolean -> p
            else -> false
        }
    }

    companion object {
        val EXPIRATIONS = listOf("never", "1h", "6h", "1d", "3d", "7d", "14d", "30d")
        /** The write worked, but not its copies to shares and links. */
        const val MISSED = "Saved. The shares and links of this folder did not get the change."
        private const val PARALLEL = 6

        /** Files that get their copies to shares and links at the same time: all files of the queue and camera upload. */
        private const val TOGETHER = 8

        /** What older clients send for "no password": the old hash of the text "empty" (research F-76). */
        private val EMPTY_HASH = app.nubo.crypto.Names.v2Hash("empty".encodeToByteArray())
    }
}
