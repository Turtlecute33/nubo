package app.nubo.drive

import app.nubo.api.Api
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * The cooperative write lock of all Filen clients (research F-57): "drive-write" stops races with the desktop
 * sync of the same account, "notes-write" with the note editors of other devices (N-37). Taken once for any
 * number of writes of this app at the same time, refreshed every 15 s (the server lease is 60 s), and released
 * when the last write ends.
 */
class WriteLock(private val api: Api, private val scope: CoroutineScope, private val resource: String = "drive-write") {
    private val id = UUID.randomUUID().toString()
    private val mutex = Mutex()
    private var holders = 0
    private var refresher: Job? = null

    /** Another client holds the lock for longer than [TRIES] seconds. */
    class Busy : IOException("Another Filen app is writing now. Try again in a minute.")

    /**
     * [write] for the end of an upload: all its data is on the server already, and a failure would send it all again.
     * So it waits for another client up to [PATIENCE] times longer. Other writes of this app get their turn between.
     */
    suspend fun <T> writeAfterUpload(block: suspend () -> T): T {
        repeat(PATIENCE - 1) {
            try {
                return write(block)
            } catch (_: Busy) {
                // The next round waits again.
            }
        }
        return write(block)
    }

    suspend fun <T> write(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            withContext(NonCancellable) { release() }
        }
    }

    private suspend fun acquire(): Unit = mutex.withLock {
        if (holders++ > 0) return@withLock
        try {
            repeat(TRIES) {
                if (call("acquire").optBoolean("acquired")) {
                    refresher = scope.launch {
                        while (isActive) {
                            delay(REFRESH_MS)
                            runCatching { call("refresh") }
                        }
                    }
                    return@withLock
                }
                delay(1_000)
            }
            throw Busy()
        } catch (e: Throwable) {
            holders--
            // A cancel or a lost answer: the server can hold the lock for this app now. Do not keep it for its full lease.
            if (e !is Busy) withContext(NonCancellable) { runCatching { call("release", retry = false) } }
            throw e
        }
    }

    private suspend fun release(): Unit = mutex.withLock {
        if (--holders > 0) return@withLock
        refresher?.cancel()
        refresher = null
        // In the mutex, so that a next acquire cannot reach the server before this release (review 19).
        runCatching { call("release") }
    }

    private suspend fun call(type: String, retry: Boolean = true): JSONObject =
        api.post("/v3/user/lock", JSONObject().put("uuid", id).put("type", type).put("resource", resource), retry)

    private companion object {
        const val TRIES = 30
        const val PATIENCE = 6
        const val REFRESH_MS = 15_000L
    }
}
