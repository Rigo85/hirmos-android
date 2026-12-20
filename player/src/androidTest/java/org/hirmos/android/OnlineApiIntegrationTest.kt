package org.hirmos.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.hirmos.android.network.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit test-only endpoint/account; never contacts any server by default. */
@RunWith(AndroidJUnit4::class)
class OnlineApiIntegrationTest {
    @Test fun realApiLoginLibraryAndRevocation() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val server = arguments.getString("hirmosTestServer")
        assumeTrue("Requires an explicit isolated API fixture", server != null)
        require(BuildConfig.ALLOW_LAB_HTTP)
        val origin = ServerAddress.parse(server!!, true)
        require(origin.url.host in setOf("10.0.2.2", "127.0.0.1"))
        val email = requireNotNull(arguments.getString("hirmosTestEmail"))
        require(email.endsWith("@example.test"))
        val http = HirmosHttp(true)
        val access = http.login(origin, email, requireNotNull(arguments.getString("hirmosTestPassword")), null)
        try {
            assertEquals(email, http.session(access).account.email)
            val page = http.albums(access, null)
            assertTrue(page.albums.isNotEmpty())
            val album = http.album(access, page.albums.first().id)
            assertTrue(album.tracks.isNotEmpty())
            assertEquals(album.songCount, album.tracks.size)
        } finally { http.logout(access) }
        try { http.session(access); fail("Revoked session was accepted") }
        catch (error: OnlineFailure) { assertEquals(OnlineFailure.Kind.SESSION, error.kind) }
    }
}
