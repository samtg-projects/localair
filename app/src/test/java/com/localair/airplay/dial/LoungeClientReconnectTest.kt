package com.localair.airplay.dial

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1520: after a dropped connection, a bind that YouTube answers with a 200 but no new session (how it can answer a
 * refused token, since we ask for auth_failure_option=send_error) must count as a failure, not reuse the old session.
 */
class LoungeClientReconnectTest {
    private val server = MockWebServer()
    private val tokenFetches = AtomicInteger()
    private val binds = AtomicInteger()
    private val subscribes = AtomicInteger()
    @Volatile private var bindGivesSession = true
    private lateinit var client: LoungeClient

    private fun chunk(json: String) = "${json.length}\n$json\n"

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/lounge/pairing/generate_screen_id") ->
                        MockResponse().setBody("""{"screenId":"screen-1","screenIdSecret":"secret-1"}""")
                    path.startsWith("/api/lounge/pairing/get_lounge_token_batch") -> {
                        val n = tokenFetches.incrementAndGet()
                        MockResponse().setBody("""{"screens":[{"loungeToken":"token-$n","refreshIntervalInMillis":1123200000}]}""")
                    }
                    path.startsWith("/api/lounge/bc/bind") && request.method == "GET" -> {   // the subscribe stream:
                        subscribes.incrementAndGet(); MockResponse().setResponseCode(400)      // a stale SID gets a 400
                    }
                    path.startsWith("/api/lounge/bc/bind") -> {
                        binds.incrementAndGet()
                        val events = if (bindGivesSession) """[[0,["c","SID-1"]],[1,["S","GS-1"]]]""" else """[[0,["noop"]]]"""
                        MockResponse().setBody(chunk(events))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        client = LoungeClient("test", onPlayVideo = { _, _ -> },
            apiBase = server.url("/api/lounge").toString().trimEnd('/'))
        // runOnce() is driven directly here; the chunk reader only reads while the client is running.
        LoungeClient::class.java.getDeclaredField("running").apply { isAccessible = true }.setBoolean(client, true)
    }

    @After fun tearDown() { server.shutdown() }

    @Test fun aBindWithNoNewSessionIsAFailureEvenWithAnOldOne() {
        client.runOnce()                                   // a good bind: SID-1, then the subscribe drops (400)
        assertEquals(1, binds.get()); assertEquals(1, subscribes.get())

        bindGivesSession = false                           // YouTube now answers the bind with a 200 and no session
        client.runOnce()
        assertEquals(2, binds.get())
        assertEquals("the old SID must not carry a refused bind on to the subscribe", 1, subscribes.get())
    }

    @Test fun refusedBindsBackOffAndThenFetchANewToken() {
        bindGivesSession = false
        val waits = (1..4).map { client.runOnce() }
        assertEquals(listOf(2000L, 4000L, 8000L, 16000L), waits)    // backs off, not a flat retry
        // 3 binds without a session force a refresh, so the 4th pass binds with a fresh token.
        assertEquals(2, tokenFetches.get())
        assertEquals(0, subscribes.get())
    }
}
