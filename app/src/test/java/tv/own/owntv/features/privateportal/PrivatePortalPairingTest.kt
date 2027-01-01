package tv.own.owntv.features.privateportal

import org.junit.Assert.assertEquals
import org.junit.Test

class PrivatePortalPairingTest {

    @Test
    fun `deriveBaseUrl strips manifest suffix and trailing slashes`() {
        assertEquals(
            "https://example.workers.dev",
            PrivatePortalPairing.deriveBaseUrl("https://example.workers.dev/api/manifest/"),
        )
        assertEquals(
            "https://example.workers.dev",
            PrivatePortalPairing.deriveBaseUrl("https://example.workers.dev/"),
        )
    }

    @Test
    fun `deriveBaseUrl defaults bare host to https and never downgrades https to http`() {
        assertEquals(
            "https://my-hub.workers.dev",
            PrivatePortalPairing.deriveBaseUrl("my-hub.workers.dev"),
        )
        assertEquals(
            "https://secure.example.com",
            PrivatePortalPairing.deriveBaseUrl("https://secure.example.com/api/manifest"),
        )
        assertEquals(
            "http://192.168.1.10:8787",
            PrivatePortalPairing.deriveBaseUrl("http://192.168.1.10:8787/api/manifest"),
        )
    }
}
