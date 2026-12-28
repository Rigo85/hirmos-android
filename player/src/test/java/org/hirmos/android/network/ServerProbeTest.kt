package org.hirmos.android.network

import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class ServerProbeTest {
    private fun reply(status: Int = 200, body: String = """{"status":"ok"}""") =
        MockResponse.Builder().code(status).addHeader("Content-Type", "application/json; charset=utf-8").body(body)
    private fun MockWebServer.origin() = url("/").toString().replace("localhost", "127.0.0.1")

    @Test fun checksTheConfiguredOriginOnceWithoutCredentials() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(reply(body = " { \"status\" : \"ok\" }\n").build())
            assertEquals(Health.LIVE, ServerProbe(true).check(server.origin()).health)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("/health/live", request.url.encodedPath)
            assertNull(request.url.query)
            assertNull(request.headers["Authorization"])
            assertNull(request.headers["Cookie"])
            assertTrue(request.headers["Cache-Control"]!!.contains("no-store"))
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun acceptsJsonWhitespaceOnlyBetweenTokensOfTheExactContract() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val probe = ServerProbe(true)
            server.enqueue(reply(body = "\n{\t\"status\" \r:\n \"ok\"\t}\r\n").build())
            assertEquals(Health.LIVE, probe.check(server.origin()).health)
            for (body in listOf("", "{", "{\"status\":\"ok\"", """{"sta tus":"ok"}""",
                """{"status":"o k"}""", """{"status":"ok","status":"ok"}""",
                """{"status":"ok"}}""", """{"status":"ok"}{}""", "{\u000c\"status\":\"ok\"}")) {
                server.enqueue(reply(body = body).build())
                assertEquals(body, Health.INVALID, probe.check(server.origin()).health)
            }
        }
    }

    @Test fun rejectsCaptivePortalWrongPayloadOversizeAndRedirects() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val probe = ServerProbe(true)
            for (reply in listOf(
                MockResponse.Builder().addHeader("Content-Type", "text/html").body("<html>Portal</html>"),
                reply(body = """{"status":"not-ok"}"""), reply(body = """{"status":"ok"}garbage"""),
                reply(body = " ".repeat(257) + """{"status":"ok"}"""),
                reply(302).addHeader("Location", server.origin() + "portal")
            )) {
                server.enqueue(reply.build())
                assertEquals(Health.INVALID, probe.check(server.origin()).health)
            }
            assertEquals(5, server.requestCount)
        }
    }
    @Test fun blockedHealthIsNotARevokedSessionOrAnAutomaticRetry() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val probe = ServerProbe(true)
            for (status in listOf(401, 403, 404, 405, 429)) {
                server.enqueue(reply(status).addHeader("Retry-After", "10").build())
                assertEquals(HealthResult(Health.UNSUPPORTED, 10_000), probe.check(server.origin()))
            }
            server.enqueue(reply(503).addHeader("Retry-After", "0").build())
            assertEquals(Health.TEMPORARY, probe.check(server.origin()).health)
            assertEquals(6, server.requestCount)
        }
    }
    @Test fun silentServerTimesOutAndCleartextIsNeverAllowedInDeviceBuild() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            assertEquals(Health.INVALID, ServerProbe(false).check(server.origin()).health)
            assertEquals(0, server.requestCount)
            server.enqueue(reply().headersDelay(1, TimeUnit.SECONDS).build())
            val result = withTimeout(1_500) { ServerProbe(true, 240).check(server.origin()) }
            assertEquals(Health.TEMPORARY, result.health)
            assertEquals(1, server.requestCount)
        }
    }
}
