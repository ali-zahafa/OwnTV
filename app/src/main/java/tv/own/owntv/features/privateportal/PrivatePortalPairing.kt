package tv.own.owntv.features.privateportal

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class PortalPairSession(
    val code: String,
    val pollSecret: String,
    val pairUrl: String,
    val expiresInSec: Int,
)

sealed interface PortalPairResult {
    data object Pending : PortalPairResult
    data class Approved(
        val manifestUrl: String,
        val deviceToken: String,
        val label: String,
    ) : PortalPairResult
    data object Expired : PortalPairResult
    data class Error(val message: String) : PortalPairResult
}

/**
 * TV-side reverse QR pairing helper for the user's private Ali TV Hub portal.
 *
 * The TV never embeds or asks for the admin password: it starts a short-lived
 * pairing session on the portal, renders the returned `/pair?code=XXXXXX` URL as
 * a QR code, and polls until the user approves from their phone (via biometric or
 * password login). The portal then hands back a revocable, read-only `dev_*` token.
 */
object PrivatePortalPairing {

    /**
     * Converts a user-supplied portal URL or full manifest URL into its base origin URL.
     * Never silently downgrades `https://` to `http://`.
     */
    fun deriveBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withoutManifest = trimmed.removeSuffix("/api/manifest").trimEnd('/')
        return if (withoutManifest.startsWith("https://", ignoreCase = true) ||
            withoutManifest.startsWith("http://", ignoreCase = true)
        ) {
            withoutManifest
        } else {
            "https://$withoutManifest"
        }
    }

    suspend fun startSession(client: OkHttpClient, portalBaseUrl: String): PortalPairSession =
        withContext(Dispatchers.IO) {
            val base = deriveBaseUrl(portalBaseUrl)
            require(base.isNotEmpty()) { "Portal URL is empty" }
            val req = Request.Builder()
                .url("$base/api/pair/start")
                .post("".toRequestBody(null))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val json = JSONObject(resp.body?.string().orEmpty())
                val code = json.optString("code").trim()
                val secret = json.optString("pollSecret").trim()
                val pairUrl = json.optString("pairUrl").trim()
                val expires = json.optInt("expiresIn", 300)
                if (code.isEmpty() || secret.isEmpty() || pairUrl.isEmpty()) {
                    error("Invalid pairing response")
                }
                PortalPairSession(code = code, pollSecret = secret, pairUrl = pairUrl, expiresInSec = expires)
            }
        }

    suspend fun pollOnce(
        client: OkHttpClient,
        portalBaseUrl: String,
        session: PortalPairSession,
    ): PortalPairResult = withContext(Dispatchers.IO) {
        val base = deriveBaseUrl(portalBaseUrl)
        val url = "$base/api/pair/poll?code=${java.net.URLEncoder.encode(session.code, "UTF-8")}" +
            "&secret=${java.net.URLEncoder.encode(session.pollSecret, "UTF-8")}"
        val req = Request.Builder().url(url).get().build()
        try {
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> PortalPairResult.Expired
                    in 200..299 -> {
                        val json = JSONObject(resp.body?.string().orEmpty())
                        if (json.optString("status") == "approved") {
                            val manifest = json.optString("manifestUrl").trim()
                            val token = json.optString("deviceToken").trim()
                            val label = json.optString("label").ifBlank { "Ali TV" }
                            if (manifest.isNotEmpty() && token.isNotEmpty()) {
                                PortalPairResult.Approved(manifest, token, label)
                            } else {
                                PortalPairResult.Error("Missing token in response")
                            }
                        } else {
                            PortalPairResult.Pending
                        }
                    }
                    else -> PortalPairResult.Error("HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            PortalPairResult.Error(e.message ?: "Network error")
        }
    }

    suspend fun pollUntilApproved(
        client: OkHttpClient,
        portalBaseUrl: String,
        session: PortalPairSession,
        intervalMs: Long = 2_500L,
        onResult: (PortalPairResult) -> Unit,
    ) {
        val deadline = System.currentTimeMillis() + session.expiresInSec * 1_000L
        while (System.currentTimeMillis() < deadline) {
            when (val res = pollOnce(client, portalBaseUrl, session)) {
                PortalPairResult.Pending -> delay(intervalMs)
                else -> {
                    onResult(res)
                    return
                }
            }
        }
        onResult(PortalPairResult.Expired)
    }

    fun renderQrBitmap(content: String, sizePx: Int = 420): Bitmap? = runCatching {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        for (x in 0 until matrix.width) {
            for (y in 0 until matrix.height) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        bmp
    }.getOrNull()
}
