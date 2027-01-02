package app.nubo.api

import app.nubo.FakeTransport
import app.nubo.FakeTransport.Companion.ok
import app.nubo.net.Transport
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import app.nubo.FakeTransport.Companion.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The retry rules, the JSON null rule and the error codes of the API envelope. */
@OptIn(ExperimentalCoroutinesApi::class)
class ApiTest {
    @Test
    fun aLoginIsSentOnlyOnce() = runTest {
        // Review 45: the transport does not retry, and post(retry = false) does not either.
        val fake = FakeTransport { throw IOException("Connection lost") }
        assertFailsWith<IOException> { Api(fake).post("/v3/login", JSONObject(), retry = false) }
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun networkErrorsGetTwoMoreTries() = runTest {
        var calls = 0
        val fake = FakeTransport { if (++calls < 3) throw IOException("Connection lost") else ok(JSONObject().put("uuid", "x")) }
        assertEquals("x", Api(fake).get("/v3/user/baseFolder").getString("uuid"))
        assertEquals(3, fake.requests.size)
    }

    @Test
    fun aTooLargeAnswerIsNotDownloadedAgain() = runTest {
        // Review 65: a new try gets the same answer.
        val fake = FakeTransport { throw Transport.TooLarge() }
        assertFailsWith<Transport.TooLarge> { Api(fake).post("/v3/dir/download", JSONObject()) }
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun optTextGivesNoNullText() {
        // Review 61: Android's org.json gives "null" here; the helper must not, whatever org.json the tests use.
        val o = JSONObject().put("mime", JSONObject.NULL).put("size", 12).put("region", "de-1")
        assertEquals("", o.optText("mime"))
        assertEquals("never", o.optText("mime", "never"))
        assertEquals("", o.optText("missing"))
        assertEquals("12", o.optText("size"))
        assertEquals("de-1", o.optText("region"))
    }

    @Test
    fun onlyTheKnownCodeEndsTheSession() {
        // Review 71: only the code of the research (F-30, F-83) logs out and deletes the offline files.
        assertTrue(ApiException("api_key_not_found", 200).sessionEnded)
        assertFalse(ApiException("unauthorized", 401).sessionEnded)
        assertFalse(ApiException("invalid_api_key", 200).sessionEnded)
    }

    @Test
    fun aRefusedShareIsNotAnEndedSession() = runTest {
        // Issue 1: Filen gives "api_key_not_found" for a receiver that it refuses, and the key still works.
        val refused = FakeTransport { r -> if (r.path == "/v3/user/info") ok() else fail("api_key_not_found") }
        assertTrue(assertFailsWith<ApiException> { Api(refused, "k").post("/v3/item/share") }.sessionEnded)
        assertFalse(Api(refused, "k").keyRefused())
        assertTrue(Api(FakeTransport { fail("api_key_not_found") }, "k").keyRefused())
        // No clear answer must not delete the offline files.
        assertFalse(Api(FakeTransport { throw IOException("Connection lost") }, "k").keyRefused())
        assertFalse(Api(FakeTransport { fail("internal_error", 503) }, "k").keyRefused())
    }

    @Test
    fun aRateLimitGetsMoreTries() = runTest {
        var calls = 0
        val fake = FakeTransport { if (++calls < 3) fail("rate_limited") else ok() }
        Api(fake).get("/v3/user/info")
        assertEquals(3, calls)
    }

    @Test
    fun aBlockedChunkHostIsUsedOnlyOnce() = runTest {
        // A firewall that allows only filen.io: the first try of each other host fails.
        val fake = FakeTransport { r -> if (r.host != "egest.filen.io") throw IOException("Connection timed out") else Transport.Response(200, ByteArray(1)) }
        val api = Api(fake)
        repeat(3) { for (i in 0 until 8) api.downloadChunk("r", "b", "file", i) }
        assertEquals(7, fake.requests.count { it.host != "egest.filen.io" })
        assertEquals(24, fake.requests.count { it.host == "egest.filen.io" })
    }

    @Test
    fun aHostThatWorkedStaysAfterABadMoment() = runTest {
        var bad = false
        val fake = FakeTransport { r -> if (bad && r.host != "egest.filen.io") throw IOException("Connection lost") else Transport.Response(200, ByteArray(1)) }
        val api = Api(fake)
        for (i in 0 until 8) api.downloadChunk("r", "b", "file", i)
        bad = true
        for (i in 0 until 8) api.downloadChunk("r", "b", "file", i)
        bad = false
        fake.requests.clear()
        for (i in 0 until 8) api.downloadChunk("r", "b", "file", i)
        assertEquals(8, fake.requests.map { it.host }.toSet().size)
    }

    @Test
    fun aViewerDoesNotWaitForTheTransfers() = runTest {
        val open = CompletableDeferred<Unit>()
        val api = Api(object : Transport {
            override suspend fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, maxBytes: Int): Transport.Response {
                if ("/big/" in url) open.await()
                return Transport.Response(200, ByteArray(1))
            }
        })
        val transfers = List(Api.MAX_DOWNLOADS + 8) { i -> launch { api.downloadChunk("r", "b", "big", i) } }
        runCurrent()
        api.downloadChunk("r", "b", "photo", 0, urgent = true)
        assertTrue(transfers.all { it.isActive })
        open.complete(Unit)
    }

    @Test
    fun errorTexts() {
        assertEquals("Public links need a paid Filen plan", ApiException("subscription_needed", 200).userText)
        assertEquals("Too many tries. Wait a few minutes.", ApiException("rate_limited", 200).userText)
        assertTrue(ApiException("internal_error", 503).transient)
        assertTrue(ApiException("rate_limited", 200).transient)
        assertFalse(ApiException("wrong_password", 200).transient)
    }
}
