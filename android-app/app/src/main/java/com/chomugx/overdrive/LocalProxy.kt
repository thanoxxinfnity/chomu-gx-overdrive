package com.chomugx.overdrive

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.net.HttpURLConnection

/**
 * Tiny loopback HTTP server so the WebView can talk to the same
 * /api/browse proxy the web version uses. Serves:
 *
 *   GET /                      -> assets/index.html
 *   GET /<file>                -> any other file in assets/
 *   GET /api/browse?url=..&mode=turbo|lite|raw   -> CORS-free page proxy
 *   GET /api/suggest?q=..      -> Google autocomplete
 *   GET /api/health            -> ping
 *
 * Binds to 127.0.0.1 on a random free port. No permissions beyond INTERNET.
 */
class LocalProxy(private val ctx: Context) {

    private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(12)
    @Volatile private var running = false

    val port: Int get() = socket?.localPort ?: 0

    fun start(): Int {
        if (running) return port
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        socket = ss
        running = true
        Thread({
            while (running) {
                try {
                    val client = ss.accept()
                    pool.execute { handle(client) }
                } catch (_: Exception) {
                    // closed socket on stop, or a bad client: keep serving
                }
            }
        }, "chomu-proxy-accept").apply { isDaemon = true }.start()
        return ss.localPort
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        pool.shutdownNow()
    }

    /* --------------------------- request handling --------------------------- */

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 20000
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())
            val head = readHead(input) ?: return
            val first = head.lineSequence().firstOrNull() ?: return
            val parts = first.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val target = rawTarget.split('#')[0]

            if (method == "OPTIONS") {
                writeEmpty(output, 204)
                return
            }
            if (method != "GET" && method != "HEAD") {
                writeText(output, 405, "text/plain", "Method not allowed")
                return
            }

            when {
                target.startsWith("/api/browse") -> apiBrowse(target, output)
                target.startsWith("/api/suggest") -> apiSuggest(target, output)
                target.startsWith("/api/health") -> writeText(output, 200, "application/json",
                    "{\"ok\":true,\"name\":\"CHOMU GX // OVERDRIVE\",\"engine\":\"android-local\"}")
                else -> serveAsset(target, output)
            }
        } catch (_: Exception) {
            // never crash the UI thread pool on a bad request
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun readHead(input: InputStream): String? {
        val raw = ByteArrayOutputStream()
        val buf = ByteArray(1)
        while (raw.size() < 16384) {
            val n = input.read(buf)
            if (n < 0) break
            raw.write(buf[0].toInt())
            if (raw.size() >= 4) {
                val b = raw.toByteArray()
                val k = b.size
                if (b[k - 2] == '\r'.code.toByte() && b[k - 1] == '\n'.code.toByte() &&
                    b[k - 4] == '\r'.code.toByte() && b[k - 3] == '\n'.code.toByte()) break
            }
        }
        return if (raw.size() == 0) null else raw.toString("UTF-8")
    }

    /* ------------------------------- assets -------------------------------- */

    private fun serveAsset(target: String, output: OutputStream) {
        val path = target.substringBefore('?').removePrefix("/").ifEmpty { "index.html" }
        if (path.contains("..")) { writeText(output, 403, "text/plain", "Forbidden"); return }
        val bytes = try {
            ctx.assets.open(path).use { it.readBytes() }
        } catch (_: Exception) {
            writeText(output, 404, "text/plain", "Not found")
            return
        }
        writeBytes(output, 200, mimeOf(path), bytes)
    }

    private fun mimeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html; charset=utf-8"
        "js" -> "application/javascript"
        "css" -> "text/css"
        "json", "webmanifest" -> "application/json"
        "png" -> "image/png"
        "svg" -> "image/svg+xml"
        "ico" -> "image/x-icon"
        else -> "application/octet-stream"
    }

    /* ------------------------------- /api/browse --------------------------- */

    private fun apiBrowse(target: String, output: OutputStream) {
        val query = parseQuery(target)
        val rawUrl = query["url"] ?: run { writeText(output, 400, "text/plain", "Missing url"); return }
        val mode = (query["mode"] ?: "turbo").lowercase().let { if (it in setOf("turbo", "lite", "raw")) it else "turbo" }
        val urlStr = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"

        var conn: HttpURLConnection? = null
        try {
            val u = URL(urlStr)
            conn = (u.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Accept-Encoding", "gzip")
            }
            val status = conn.responseCode
            val ctype = (conn.contentType ?: "").lowercase()
            val stream: InputStream = try {
                if (status >= 400) conn.errorStream ?: conn.inputStream else conn.inputStream
            } catch (_: Exception) { ByteArrayInputStream(ByteArray(0)) }
            var raw = stream.use { readAll(it) }
            if ((conn.contentEncoding ?: "").lowercase().contains("gzip")) {
                raw = try { GZIPInputStream(ByteArrayInputStream(raw)).use { readAll(it) } } catch (_: Exception) { raw }
            }
            val finalUrl = conn.url.toString()

            if (!ctype.contains("html") && !ctype.contains("xhtml")) {
                writeBytes(output, if (status in 200..599) status else 502, ctype.ifEmpty { "application/octet-stream" }, raw)
                return
            }
            val html = cleanHtml(raw.toString(Charsets.UTF_8), finalUrl, mode, query)
            writeBytes(output, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            writeText(output, 502, "text/html; charset=utf-8",
                "<!doctype html><html><body style=\"background:#040406;color:#FF1E56;font-family:monospace;padding:40px\"><h1>CHOMU GX proxy error: ${escapeAttr(e.message ?: "UNKNOWN")}</h1></body></html>")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun apiSuggest(target: String, output: OutputStream) {
        val q = parseQuery(target)["q"]?.take(80)?.trim().orEmpty()
        if (q.isEmpty()) { writeText(output, 200, "application/json", "[]"); return }
        try {
            val u = URL("https://suggestqueries.google.com/complete/search?client=firefox&q=" + URLEncoder.encode(q, "UTF-8"))
            val conn = u.openConnection() as HttpURLConnection
            conn.connectTimeout = 8000; conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", UA)
            val body = conn.inputStream.use { readAll(it) }.toString(Charsets.UTF_8)
            writeText(output, 200, "application/json", body)
        } catch (_: Exception) {
            writeText(output, 200, "application/json", "[]")
        }
    }

    /* ------------------------------ html cleaning -------------------------- */
    // Mirrors server.js cleanHtml so TURBO behaves identically in both builds.

    private fun cleanHtml(html: String, base: String, mode: String, query: Map<String, String>): String {
        val doAds = query["ads"] != "0"
        val doAuto = query["auto"] != "0"
        val doThird = query["third"] != "0"
        var out = html

        if (doAds) {
            out = SCRIPT_BLOCK.replace(out) { m -> if (TRACKER_HINTS.containsMatchIn(m.value)) "" else m.value }
            out = SCRIPT_SRC.replace(out) { m ->
                val src = m.groupValues[1]
                if (TRACKER_HINTS.containsMatchIn(src)) "" else m.value
            }
            out = IFRAME_BLOCK.replace(out) { m -> if (AD_IFRAME_HINTS.containsMatchIn(m.value)) "" else m.value }
        } else if (doThird) {
            out = IFRAME_BLOCK.replace(out) { m -> if (AD_IFRAME_HINTS.containsMatchIn(m.value)) "" else m.value }
        }

        out = CSP_META.replace(out, "")
        out = REFRESH_META.replace(out, "")

        val baseTag = "<base href=\"${escapeAttr(base)}\">"
        out = if (HEAD_OPEN.containsMatchIn(out)) HEAD_OPEN.replace(out) { m -> m.value + baseTag } else baseTag + out

        if (mode == "lite") {
            out = SCRIPT_BLOCK.replace(out, "")
            out = STYLE_BLOCK.replace(out, "")
            out = STYLESHEET_LINK.replace(out, "")
            out = VIDEO_BLOCK.replace(out, "")
            out = AUDIO_BLOCK.replace(out, "")
            out = NOSCRIPT_BLOCK.replace(out, "")
            out = "<style>body{background:#040406;color:#e6e6f0;max-width:760px;margin:0 auto;padding:24px;line-height:1.65;font-family:system-ui,-apple-system,sans-serif}a{color:#00F5D4}img{max-width:100%;height:auto}h1,h2,h3{color:#FF1E56}blockquote{border-left:3px solid #8B5CF6;margin:0;padding-left:14px;color:#b9b9d0}</style>" + out
        } else if (!doAuto) {
            out = out.replace(Regex("<video([^>]*)>", RegexOption.IGNORE_CASE), "<video$1 muted playsinline preload=\"none\">")
            out = out.replace(Regex("<audio([^>]*)>", RegexOption.IGNORE_CASE), "<audio$1 muted preload=\"none\">")
        }

        if (mode != "raw") {
            val hook =
                "<script>(function(){" +
                "function px(u){try{return \"/api/browse?url=\"+encodeURIComponent(new URL(u,document.baseURI).href)+\"&mode=$mode\"}catch(e){return u}}" +
                "document.addEventListener(\"click\",function(e){" +
                "var a=e.target&&e.target.closest?e.target.closest(\"a[href]\"):null;if(!a)return;" +
                "var h=a.getAttribute(\"href\")||\"\";if(!h||h.charAt(0)===\"#\"||h.indexOf(\"javascript:\")===0)return;" +
                "e.preventDefault();if(a.target===\"_blank\"){window.open(px(h),\"_blank\")}else{window.location.href=px(h)}" +
                "},true);" +
                "document.addEventListener(\"submit\",function(e){" +
                "var f=e.target;if(!f||!f.tagName||f.tagName!==\"FORM\")return;" +
                "var m=(f.getAttribute(\"method\")||\"get\").toLowerCase();if(m!==\"get\")return;" +
                "e.preventDefault();try{" +
                "var u=new URL(f.getAttribute(\"action\")||document.baseURI,document.baseURI);" +
                "var qs=new URLSearchParams(new FormData(f)).toString();" +
                "window.location.href=px(u.origin+u.pathname+(qs?\"?\"+qs:\"\"))" +
                "}catch(err){}},true);" +
                "function send(){try{parent.postMessage({__chomu:1,type:\"meta\",title:document.title,url:document.baseURI},\"*\")}catch(e){}}" +
                "if(document.readyState!==\"loading\"){send()}else{document.addEventListener(\"DOMContentLoaded\",send)}" +
                "window.addEventListener(\"load\",send);})();" + "<" + "/script>"
            out = if (BODY_OPEN.containsMatchIn(out)) BODY_OPEN.replace(out) { m -> m.value + hook } else out + hook
        }
        return out
    }

    /* -------------------------------- helpers ------------------------------ */

    private fun parseQuery(target: String): Map<String, String> {
        val q = target.substringAfter('?', "")
        if (q.isEmpty()) return emptyMap()
        return q.split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null
            else URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > 24 * 1024 * 1024) break
        }
        return out.toByteArray()
    }

    private fun escapeAttr(s: String): String =
        s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    private fun writeText(output: OutputStream, code: Int, ctype: String, text: String) =
        writeBytes(output, code, ctype, text.toByteArray(Charsets.UTF_8))

    private fun writeBytes(output: OutputStream, code: Int, ctype: String, body: ByteArray) {
        val head = "HTTP/1.1 $code ${reason(code)}\r\n" +
                "Content-Type: $ctype\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun writeEmpty(output: OutputStream, code: Int) {
        val head = "HTTP/1.1 $code ${reason(code)}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 403 -> "Forbidden"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 502 -> "Bad Gateway"
        else -> "Response"
    }

    companion object {
        private const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

        private val TRACKER_HINTS = Regex("(googletagmanager|google-analytics|googleadservices|doubleclick|googlesyndication|facebook\\.net|connect\\.facebook|hotjar|mixpanel|segment\\.(?:io|com)|quantserve|scorecardresearch|criteo|taboola|outbrain|adservice|adsystem|moatads|amazon-adsystem|pubmatic|rubiconproject|openx|sharethrough|zedo|adroll|banner|popads|popcash)", RegexOption.IGNORE_CASE)
        private val AD_IFRAME_HINTS = Regex("(doubleclick|googlesyndication|adservice|adsystem|popads|propellerads|adnxs|taboola|outbrain)", RegexOption.IGNORE_CASE)

        private val SCRIPT_BLOCK = Regex("<script\\b[^>]*>[\\s\\S]*?</script\\s*>", RegexOption.IGNORE_CASE)
        private val SCRIPT_SRC = Regex("<script\\b[^>]*\\ssrc=[\"']([^\"']+)[\"'][^>]*>\\s*</script\\s*>", RegexOption.IGNORE_CASE)
        private val IFRAME_BLOCK = Regex("<iframe\\b[^>]*>[\\s\\S]*?</iframe\\s*>", RegexOption.IGNORE_CASE)
        private val CSP_META = Regex("<meta[^>]+http-equiv=[\"']content-security-policy[\"'][^>]*>", RegexOption.IGNORE_CASE)
        private val REFRESH_META = Regex("<meta[^>]+http-equiv=[\"']refresh[\"'][^>]*>", RegexOption.IGNORE_CASE)
        private val HEAD_OPEN = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
        private val BODY_OPEN = Regex("<body[^>]*>", RegexOption.IGNORE_CASE)
        private val STYLE_BLOCK = Regex("<style\\b[\\s\\S]*?</style\\s*>", RegexOption.IGNORE_CASE)
        private val STYLESHEET_LINK = Regex("<link\\b[^>]*rel=[\"']stylesheet[\"'][^>]*>", RegexOption.IGNORE_CASE)
        private val VIDEO_BLOCK = Regex("<video\\b[\\s\\S]*?</video\\s*>", RegexOption.IGNORE_CASE)
        private val AUDIO_BLOCK = Regex("<audio\\b[\\s\\S]*?</audio\\s*>", RegexOption.IGNORE_CASE)
        private val NOSCRIPT_BLOCK = Regex("<noscript\\b[\\s\\S]*?</noscript\\s*>", RegexOption.IGNORE_CASE)
    }
}
