package app.nubo.data

import app.nubo.api.Api
import app.nubo.api.ApiException
import app.nubo.api.Auth
import app.nubo.crypto.Keyring
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface AccountState {
    /** The session file is not read yet; the splash screen stays. */
    data object Loading : AccountState
    data object LoggedOut : AccountState
    data class LoggedIn(val session: Session) : AccountState
}

/**
 * The current session. Login saves it encrypted ([SessionStore]); logout ends it on the server (best effort)
 * and runs [onLogout], which deletes every local trace of the account (caches, offline files, transfers).
 */
class Account(
    private val api: Api,
    private val store: SessionStore,
    /** Runs on an IO thread before the session file goes: it marks the wipe as pending (review 74). */
    private val beforeLogout: () -> Unit,
    private val onLogout: suspend () -> Unit,
) {
    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    val session: Session? get() = (_state.value as? AccountState.LoggedIn)?.session

    /** The account keys. Throws when nobody is logged in. */
    fun keys(): Keyring = session?.keys ?: throw ApiException("api_key_not_found", 401)

    @Volatile
    private var readId = 0L

    /**
     * The own user ID: notes and chats find the own key copy with it (research N-89, C-34). A login whose
     * `/v3/user/info` call failed stored 0: then read it now, once, in memory.
     */
    suspend fun userId(): Long {
        session?.userId?.takeIf { it > 0 }?.let { return it }
        if (readId <= 0) readId = api.get("/v3/user/info").optLong("id")
        return readId.takeIf { it > 0 } ?: throw ApiException("bad_answer", 0)
    }

    /** Reads the saved session. Off the main thread (Keystore). */
    fun load() {
        val s = store.load()
        api.key = s?.apiKey
        _state.value = if (s != null) AccountState.LoggedIn(s) else AccountState.LoggedOut
    }

    suspend fun login(email: String, password: String, code: String?) {
        val s = Auth(api).login(email, password, code)
        withContext(Dispatchers.IO) { store.save(s) }
        api.key = s.apiKey
        _state.value = AccountState.LoggedIn(s)
    }

    /**
     * Ends the session on this phone. Filen has no logout or key-revoke call (research F-30): the API key
     * stays valid on the server until a password change, but no copy of it stays here.
     */
    suspend fun logout() {
        if (session == null) return
        withContext(Dispatchers.IO) {
            beforeLogout()
            store.clear()
        }
        api.key = null
        readId = 0
        _state.value = AccountState.LoggedOut
        onLogout()
    }

    /**
     * A server answer says that the session ended. When the server refuses the key itself ([Api.keyRefused]: expired or
     * revoked), the same as a logout. Returns true then.
     */
    suspend fun ended(): Boolean = ending.withLock {
        val key = api.key ?: return false
        if (!api.keyRefused() || api.key != key) return false
        logout()
        true
    }

    /** Many calls can fail at the same time: one check, one logout, one message. */
    private val ending = Mutex()
}
