package tv.own.owntv.features.privateportal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivatePortalLanServerTest {

    @Test
    fun `parses form url-encoded portal URL and optional device token`() {
        val form = PrivatePortalLanProtocol.parseFormUrlEncoded(
            "url=https%3A%2F%2Fexample.workers.dev%2Fapi%2Fmanifest&token=dev_abc123",
        )
        val cfg = PrivatePortalLanProtocol.parseConfig(form)
        assertNotNull(cfg)
        assertEquals("https://example.workers.dev", cfg!!.portalUrl)
        assertEquals("dev_abc123", cfg.deviceToken)
    }

    @Test
    fun `allows URL-only submission for automatic phone-to-portal QR approval`() {
        val form = PrivatePortalLanProtocol.parseFormUrlEncoded("url=https%3A%2F%2Fali.workers.dev%2F&token=")
        val cfg = PrivatePortalLanProtocol.parseConfig(form)
        assertNotNull(cfg)
        assertEquals("https://ali.workers.dev", cfg!!.portalUrl)
        assertEquals("", cfg.deviceToken)
    }

    @Test
    fun `rejects empty or invalid URLs`() {
        assertNull(PrivatePortalLanProtocol.parseConfig(mapOf("url" to "")))
        assertNull(PrivatePortalLanProtocol.parseConfig(mapOf("url" to "ftp://bad.host")))
    }

    @Test
    fun `escapes HTML inside setup and done pages`() {
        val html = PrivatePortalLanProtocol.renderSetupHtml("/p/abc", "<script>alert(1)</script>")
        assertTrue(!html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))

        val done = PrivatePortalLanProtocol.renderDoneHtml("https://example.workers.dev/pair?code=ABC123")
        assertTrue(done.contains("https://example.workers.dev/pair?code=ABC123"))
        assertTrue(done.contains("http-equiv=\"refresh\""))
    }
}
