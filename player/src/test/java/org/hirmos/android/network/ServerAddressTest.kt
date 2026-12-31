package org.hirmos.android.network

import org.junit.Assert.*
import org.junit.Test

class ServerAddressTest {
    @Test fun enforcesOriginAndExplicitLabException() {
        assertEquals("https://music.example.com", ServerAddress.parse(" https://music.example.com/ ").origin)
        for (bad in listOf("http://music.example.com", "http://127.0.0.1:3313", "https://user:password@example.com",
            "https://example.com/path", "https://example.com?token=secret", "https://example.com/#fragment", "not a URL")) {
            assertTrue(bad, runCatching { ServerAddress.parse(bad) }.isFailure)
        }
        assertEquals("http://10.0.2.2:3313", ServerAddress.parse("http://10.0.2.2:3313", true).origin)
        assertTrue(runCatching { ServerAddress.parse("http://192.0.2.1", true) }.isFailure)
    }
    @Test fun recoveryDoesNotExposeCredentialsOrAcceptUserSuppliedPaths() {
        val site = ServerAddress.parse(" https://music.example.test:4190/ ")
        assertEquals("https://music.example.test:4190/recuperar", site.recoveryPage)
        assertTrue(runCatching { ServerAddress.parse("https://music.example.test/password?next=bad").recoveryPage }.isFailure)
    }
    @Test fun metadataCannotReplaceTheOrigin() {
        val url = ServerAddress.parse("https://music.example.com").path("api", "library", "albums", "//evil.example/?cookie=x")
        assertEquals("music.example.com", url.host)
        assertNull(url.query)
    }
}
