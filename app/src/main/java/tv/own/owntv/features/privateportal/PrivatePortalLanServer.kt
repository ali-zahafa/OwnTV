package tv.own.owntv.features.privateportal

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.companion.CompanionLink
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Result pushed from the user's phone browser to the TV over the local Wi-Fi QR setup page.
 */
data class LanPortalConfig(
    val portalUrl: String,
    val deviceToken: String,
)

/**
 * Pure HTTP parsing & HTML formatting helpers for [PrivatePortalLanServer] (unit-testable on JVM).
 */
internal object PrivatePortalLanProtocol {
    const val MAX_BODY_BYTES = 8 * 1024

    fun generateSecret(): String {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        val raw = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return raw.ifEmpty { java.util.UUID.randomUUID().toString().replace("-", "") }
    }

    fun parseFormUrlEncoded(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in body.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            out[k] = v
        }
        return out
    }

    fun parseConfig(form: Map<String, String>): LanPortalConfig? {
        val rawUrl = form["url"]?.trim().orEmpty()
        if (rawUrl.isEmpty()) return null
        if (rawUrl.contains("://") &&
            !rawUrl.startsWith("https://", ignoreCase = true) &&
            !rawUrl.startsWith("http://", ignoreCase = true)
        ) {
            return null
        }
        val base = PrivatePortalPairing.deriveBaseUrl(rawUrl)
        if (!PrivatePortalManifestParser.isValidManifestUrl(base)) return null
        val token = form["token"]?.trim().orEmpty()
        return LanPortalConfig(portalUrl = base, deviceToken = token)
    }

    fun renderSetupHtml(submitPath: String, errorMsg: String? = null): String {
        val errHtml = if (!errorMsg.isNullOrBlank()) {
            """<div class="err">${escapeHtml(errorMsg)}</div>"""
        } else ""
        return """<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<meta name="theme-color" content="#0b0d14"/>
<title>Ali TV · ربط التلفزيون</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:18px;
    background:radial-gradient(500px 360px at 80% 0%,rgba(79,140,255,.18),transparent 60%),#0b0d14;
    color:#f1f5f9;font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
  .card{width:100%;max-width:440px;background:rgba(22,25,35,.92);border:1px solid rgba(255,255,255,.1);
    border-radius:20px;padding:24px;box-shadow:0 24px 60px rgba(0,0,0,.5)}
  h1{margin:0 0 6px;font-size:22px}
  p{margin:0 0 18px;color:#94a3b8;font-size:14px;line-height:1.6}
  label{display:block;font-size:13px;color:#cbd5e1;margin:12px 0 6px;font-weight:600}
  input{width:100%;padding:13px 14px;border-radius:12px;border:1px solid rgba(255,255,255,.12);
    background:rgba(11,13,20,.8);color:#f8fafc;font-size:15px;outline:none}
  input:focus{border-color:#4f8cff}
  button{width:100%;margin-top:18px;padding:14px;border:0;border-radius:12px;
    background:#4f8cff;color:#fff;font-size:16px;font-weight:700;cursor:pointer}
  .hint{margin-top:12px;color:#94a3b8;font-size:12px;line-height:1.5}
  .err{margin:10px 0 0;padding:10px 12px;border-radius:10px;background:rgba(239,68,68,.16);color:#fca5a5;font-size:13px}
</style>
</head>
<body>
  <div class="card">
    <h1>📺 ربط Ali TV</h1>
    <p>الصق رابط بوابتك الخاصة من جوالك لإرساله فوراً إلى التلفزيون بدون كتابة بالريموت.</p>
    $errHtml
    <form method="POST" action="${escapeHtml(submitPath)}">
      <label for="url">رابط البوابة (Portal URL)</label>
      <input id="url" name="url" type="url" dir="ltr" required placeholder="https://your-portal.workers.dev" />
      <label for="token">مفتاح الجهاز (اختياري — اتركه فارغاً للربط بالبصمة تلقائياً)</label>
      <input id="token" name="token" type="password" dir="ltr" placeholder="dev_... (اختياري)" />
      <button type="submit">إرسال وربط التلفزيون</button>
    </form>
    <div class="hint">عند ترك خانة المفتاح فارغة، ستنتقل تلقائياً لصفحة الموافقة في بوابتك لتفعيل الربط بالبصمة أو كلمة المرور.</div>
  </div>
</body>
</html>"""
    }

    fun renderDoneHtml(redirectUrl: String?): String {
        val metaRefresh = if (!redirectUrl.isNullOrBlank()) {
            """<meta http-equiv="refresh" content="1;url=${escapeHtml(redirectUrl)}"/>"""
        } else ""
        val btn = if (!redirectUrl.isNullOrBlank()) {
            """<a class="btn" href="${escapeHtml(redirectUrl)}">المتابعة للموافقة بالبصمة ←</a>"""
        } else ""
        val msg = if (!redirectUrl.isNullOrBlank()) {
            "وصل الرابط إلى التلفزيون! يتم تحويلك الآن لبوابتك الخاصة للموافقة..."
        } else {
            "تم إرسال البيانات إلى Ali TV بنجاح. ستبدأ المزامنة الآن ويمكنك إغلاق هذه الصفحة."
        }
        return """<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
$metaRefresh
<title>Ali TV · تم الإرسال</title>
<style>
  body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:18px;
    background:#0b0d14;color:#f1f5f9;font-family:system-ui,-apple-system,sans-serif;text-align:center}
  .card{width:100%;max-width:420px;background:rgba(22,25,35,.92);border:1px solid rgba(34,197,94,.3);
    border-radius:20px;padding:28px}
  h1{margin:0 0 8px;color:#86efac}
  p{color:#cbd5e1;line-height:1.6}
  .btn{display:inline-block;margin-top:16px;padding:13px 20px;border-radius:12px;
    background:#4f8cff;color:#fff;text-decoration:none;font-weight:700}
</style>
</head>
<body>
  <div class="card">
    <h1>✓ تم الإرسال</h1>
    <p>${escapeHtml(msg)}</p>
    $btn
  </div>
</body>
</html>"""
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}

/**
 * Ephemeral local-Wi-Fi HTTP server used by the Private Playlist Hub dialog so the user never has
 * to type a Cloudflare URL with the TV remote. Reuses [CompanionLink] for LAN IP and QR rendering.
 *
 * Security model:
 * - Listens on an ephemeral port (`ServerSocket(0)`), only while the dialog is open.
 * - Requires a random secret URL path (`/p/<secret>`). All other paths return 404.
 * - Caps POST body to 8 KB and sets a 10 s socket timeout.
 */
class PrivatePortalLanServer(
    private val onConfigReceived: suspend (LanPortalConfig) -> String?,
) : Closeable {
    private val secret = PrivatePortalLanProtocol.generateSecret()
    private val running = AtomicBoolean(false)
    private var socket: ServerSocket? = null
    private var worker: Thread? = null

    val submitPath: String = "/p/$secret"
    var url: String = ""
        private set
    var qrBitmap: Bitmap? = null
        private set

    fun start(): Boolean {
        if (running.getAndSet(true)) return url.isNotEmpty()
        return runCatching {
            val ss = ServerSocket(0)
            socket = ss
            val host = CompanionLink.lanHosts().firstOrNull(CompanionLink::isPrivateLan)
                ?: CompanionLink.lanHosts().firstOrNull()
                ?: "127.0.0.1"
            url = "http://$host:${ss.localPort}$submitPath"
            qrBitmap = CompanionLink.renderQr(url, sizePx = 420)
            worker = Thread({ acceptLoop(ss) }, "AliTvPortalLanQr").apply {
                isDaemon = true
                start()
            }
            true
        }.getOrElse {
            running.set(false)
            close()
            false
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            runCatching { handleClient(client) }
            runCatching { client.close() }
        }
    }

    private fun handleClient(client: Socket) {
        client.soTimeout = 10_000
        val input = BufferedInputStream(client.getInputStream())
        val output = BufferedOutputStream(client.getOutputStream())

        val headerText = readHeaders(input) ?: return
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull()?.split(" ") ?: return
        if (requestLine.size < 2) return
        val method = requestLine[0].uppercase()
        val path = requestLine[1].substringBefore('?')

        if (path != submitPath) {
            writeResponse(output, "404 Not Found", "text/plain; charset=utf-8", "Not found")
            return
        }

        if (method == "GET") {
            writeResponse(output, "200 OK", "text/html; charset=utf-8", PrivatePortalLanProtocol.renderSetupHtml(submitPath))
            return
        }

        if (method == "POST") {
            val contentLength = lines
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull()
                ?: 0
            if (contentLength <= 0 || contentLength > PrivatePortalLanProtocol.MAX_BODY_BYTES) {
                writeResponse(
                    output,
                    "400 Bad Request",
                    "text/html; charset=utf-8",
                    PrivatePortalLanProtocol.renderSetupHtml(submitPath, "البيانات غير صالحة أو كبيرة جداً."),
                )
                return
            }
            val bodyBytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            val form = PrivatePortalLanProtocol.parseFormUrlEncoded(String(bodyBytes, 0, readTotal, Charsets.UTF_8))
            val cfg = PrivatePortalLanProtocol.parseConfig(form)
            if (cfg == null) {
                writeResponse(
                    output,
                    "400 Bad Request",
                    "text/html; charset=utf-8",
                    PrivatePortalLanProtocol.renderSetupHtml(submitPath, "تأكد أن الرابط يبدأ بـ https:// أو http://"),
                )
                return
            }
            val redirectUrl = kotlinx.coroutines.runBlocking {
                withContext(Dispatchers.IO) { onConfigReceived(cfg) }
            }
            writeResponse(output, "200 OK", "text/html; charset=utf-8", PrivatePortalLanProtocol.renderDoneHtml(redirectUrl))
            return
        }

        writeResponse(output, "405 Method Not Allowed", "text/plain; charset=utf-8", "Method not allowed")
    }

    private fun readHeaders(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = 0
        var count = 0
        while (count < 8192) {
            val b = input.read()
            if (b < 0) return null
            count++
            sb.append(b.toChar())
            if (b == '\n'.code && prev == '\r'.code && sb.endsWith("\r\n\r\n")) {
                return sb.substring(0, sb.length - 4)
            }
            prev = b
        }
        return null
    }

    private fun writeResponse(output: BufferedOutputStream, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    override fun close() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        worker = null
    }
}
