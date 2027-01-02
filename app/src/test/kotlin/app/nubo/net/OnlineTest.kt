package app.nubo.net

import app.nubo.api.ApiException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Work that a lost network must not fail. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnlineTest {
    private val online = Online()
    private var runs = 0
    private var waits = 0

    private suspend fun work(block: () -> String) = online.steady(onWait = { waits++ }) {
        runs++
        block()
    }

    @Test
    fun aLostNetworkWaitsAndRunsAgain() = runTest {
        val done = async {
            work {
                if (runs == 1) {
                    online.set(false)
                    throw IOException("Connection lost")
                }
                "ok"
            }
        }
        runCurrent()
        assertFalse(done.isCompleted)
        assertEquals(1, waits)
        online.set(true)
        assertEquals("ok", done.await())
        assertEquals(2, runs)
    }

    @Test
    fun aShortGapRunsAgain() = runTest {
        // The network was away and is back before the request gives up.
        val text = work {
            if (runs == 1) {
                online.set(false)
                online.set(true)
                throw IOException("The network changed")
            }
            "ok"
        }
        assertEquals("ok", text)
    }

    @Test
    fun otherErrorsFailAtOnce() = runTest {
        assertFailsWith<IOException> { work { throw IOException("The file cannot be read") } }
        assertFailsWith<ApiException> {
            work {
                online.set(false)
                throw ApiException("max_storage_reached", 200)
            }
        }
        assertEquals(2, runs)
    }
}
