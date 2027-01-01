package cr.casttodo.app.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Un archivo del celular que se puede leer desde cualquier punto. */
interface LocalSource {
    val length: Long
    fun open(from: Long): InputStream
}

/**
 * Servidor HTTP mínimo. Entrega archivos del celular, videos de la web (agregando las
 * cabeceras que pide cada sitio) y lo que convierte FFmpeg.
 * Cada dirección lleva una clave aleatoria, así otros equipos de la red no pueden usarlo.
 */
class MediaServer(
    /** Cabeceras para pedir una dirección web (cookies, user-agent). */
    private val headersFor: (url: String) -> Map<String, String>
) : Closeable {
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val locals = ConcurrentHashMap<String, Pair<LocalSource, String>>()
    private val texts = ConcurrentHashMap<String, Pair<ByteArray, String>>()
    private val dirs = ConcurrentHashMap<String, File>()
    private val referers = ConcurrentHashMap<String, String>()
    private val socket = ServerSocket(0)
    private val pool = Executors.newCachedThreadPool()
    val port: Int get() = socket.localPort

    init {
        Thread({ acceptLoop() }, "media-server").apply { isDaemon = true }.start()
    }

    /** Olvida lo compartido antes. */
    fun clear() {
        locals.clear(); texts.clear(); dirs.clear(); referers.clear()
    }

    fun addLocal(src: LocalSource, mime: String, ext: String): String {
        val id = newId(); locals[id] = src to mime
        return "/$token/l/$id/video.${ext.ifEmpty { "bin" }}"
    }

    fun addText(text: String, mime: String, name: String): String {
        val id = newId(); texts[id] = text.toByteArray() to mime
        return "/$token/t/$id/$name"
    }

    fun addDir(dir: File, entry: String): String {
        val id = newId(); dirs[id] = dir
        return "/$token/d/$id/$entry"
    }

    fun addRemote(url: String, referer: String?): String {
        val id = newId(); referers[id] = referer ?: ""
        return remotePath(id, url)
    }

    private fun remotePath(id: String, url: String): String {
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(url.toByteArray())
        val ext = MediaTypes.extension(url).takeIf { it.length in 1..5 && it.all(Char::isLetterOrDigit) } ?: "bin"
        return "/$token/r/$id/$b64/media.$ext"
    }

    private fun newId() = UUID.randomUUID().toString().take(8)

    private fun acceptLoop() {
        while (!socket.isClosed) {
            try {
                val s = socket.accept()
                pool.execute { s.use { handle(it) } }
            } catch (_: Exception) {
                if (socket.isClosed) return
            }
        }
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun handle(s: Socket) {
        try {
            s.soTimeout = 30_000
            val req = readRequest(BufferedInputStream(s.getInputStream())) ?: return
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            route(req, out)
            out.flush()
        } catch (_: java.io.IOException) {
            // La TV corta conexiones al adelantar: es normal.
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val buf = StringBuilder()
        while (!buf.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0 || buf.length > 64 * 1024) return null
            buf.append(c.toChar())
        }
        val lines = buf.toString().trim().split("\r\n")
        val first = lines[0].split(" ")
        if (first.size < 2) return null
        val headers = lines.drop(1).filter { ':' in it }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        return Request(first[0], first[1].substringBefore('?'), headers)
    }

    private fun route(r: Request, out: OutputStream) {
        if (r.method == "OPTIONS") return head(out, 204, emptyMap())
        if (r.method != "GET" && r.method != "HEAD") return error(out, 405)
        val p = r.path.trim('/').split("/")
        if (p.size < 4 || p[0] != token) return error(out, 404)
        when (p[1]) {
            "l" -> locals[p[2]]?.let { (src, mime) -> sendRange(r, out, src, mime) } ?: error(out, 404)
            "t" -> texts[p[2]]?.let { (b, mime) -> sendBytes(r, out, b, mime) } ?: error(out, 404)
            "d" -> sendFromDir(r, out, dirs[p[2]], p[3])
            "r" -> sendRemote(r, out, p[2], p[3])
            else -> error(out, 404)
        }
    }

    private fun sendFromDir(r: Request, out: OutputStream, dir: File?, name: String) {
        val f = dir?.let { File(it, name) }
        if (f == null || name.contains("..") || !f.isFile) return error(out, 404)
        if (name.endsWith(".m3u8")) {
            return sendBytes(r, out, Hls.startAtZero(f.readText()).toByteArray(), MediaTypes.HLS)
        }
        val src = object : LocalSource {
            override val length = f.length()
            override fun open(from: Long) = f.inputStream().also { it.channel.position(from) }
        }
        sendRange(r, out, src, MediaTypes.mime(name) ?: "application/octet-stream")
    }

    private fun sendBytes(r: Request, out: OutputStream, b: ByteArray, mime: String) {
        head(out, 200, mapOf("Content-Type" to mime, "Content-Length" to "${b.size}", "Cache-Control" to "no-cache"))
        if (r.method == "GET") out.write(b)
    }

    private fun sendRange(r: Request, out: OutputStream, src: LocalSource, mime: String) {
        val len = src.length
        val h = linkedMapOf("Content-Type" to mime, "Accept-Ranges" to "bytes")
        var from = 0L
        var to = len - 1
        var code = 200
        val m = r.headers["range"]?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) }
        if (m != null && (m.groupValues[1].isNotEmpty() || m.groupValues[2].isNotEmpty())) {
            val (a, b) = m.destructured
            if (a.isEmpty()) from = maxOf(0, len - b.toLong())
            else {
                from = a.toLong()
                if (b.isNotEmpty()) to = minOf(to, b.toLong())
            }
            if (from > to) {
                h["Content-Range"] = "bytes */$len"; h["Content-Length"] = "0"
                return head(out, 416, h)
            }
            code = 206
            h["Content-Range"] = "bytes $from-$to/$len"
        }
        h["Content-Length"] = "${to - from + 1}"
        if (r.method == "HEAD") return head(out, code, h)
        src.open(from).use { input ->
            head(out, code, h)
            copy(input, out, to - from + 1)
        }
    }

    private fun sendRemote(r: Request, out: OutputStream, id: String, b64: String) {
        val referer = referers[id] ?: return error(out, 404)
        val url = String(Base64.getUrlDecoder().decode(b64))
        val c = try {
            connect(url, referer, r.headers["range"])
        } catch (_: Exception) {
            return error(out, 502)
        }
        try {
            val code = c.responseCode
            val type = c.contentType?.substringBefore(';')?.trim().orEmpty()
            val finalUrl = c.url.toString()
            val hls = code in 200..299 && ("mpegurl" in type.lowercase() || MediaTypes.isHls(url) || MediaTypes.isHls(finalUrl))
            if (hls) {
                val text = c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                // Direcciones relativas: la ruta nueva es absoluta dentro de este servidor.
                val body = Hls.rewrite(text, finalUrl) { remotePath(id, it) }
                return sendBytes(r, out, body.toByteArray(), MediaTypes.HLS)
            }
            val h = linkedMapOf<String, String>()
            val generic = type.isEmpty() || type == "application/octet-stream" || type.startsWith("text/")
            h["Content-Type"] = if (generic) MediaTypes.mime(finalUrl) ?: MediaTypes.mime(url) ?: "application/octet-stream" else type
            for (k in listOf("Content-Length", "Content-Range", "Accept-Ranges")) c.getHeaderField(k)?.let { h[k] = it }
            val body = if (code < 400) c.inputStream else c.errorStream
            head(out, code, h)
            if (r.method == "GET" && body != null) body.use { copy(it, out, Long.MAX_VALUE) }
        } finally {
            c.disconnect()
        }
    }

    private fun connect(start: String, referer: String, range: String?): HttpURLConnection {
        var url = start
        repeat(8) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false // se sigue a mano para permitir http <-> https
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            headersFor(url).forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (referer.isNotEmpty()) c.setRequestProperty("Referer", referer)
            c.setRequestProperty("Accept-Encoding", "identity")
            if (range != null && !MediaTypes.isHls(url)) c.setRequestProperty("Range", range)
            if (c.responseCode !in setOf(301, 302, 303, 307, 308)) return c
            val next = c.getHeaderField("Location") ?: return c
            c.disconnect()
            url = Hls.resolve(url, next)
            if (!url.startsWith("http://") && !url.startsWith("https://")) throw java.io.IOException("Destino no válido")
        }
        throw java.io.IOException("Demasiadas redirecciones")
    }

    private fun copy(input: InputStream, out: OutputStream, max: Long) {
        val buf = ByteArray(64 * 1024)
        var left = max
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) return
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun error(out: OutputStream, code: Int) = head(out, code, mapOf("Content-Length" to "0"))

    private fun head(out: OutputStream, code: Int, h: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code ${reasons[code] ?: "Status"}\r\n")
        h.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        // La TV carga HLS y subtítulos desde una página web: necesita CORS.
        sb.append("Access-Control-Allow-Origin: *\r\n")
            .append("Access-Control-Allow-Headers: *\r\n")
            .append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
            .append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    override fun close() {
        try { socket.close() } catch (_: SocketException) {}
        pool.shutdownNow()
    }

    private companion object {
        val reasons = mapOf(200 to "OK", 204 to "No Content", 206 to "Partial Content", 404 to "Not Found",
            405 to "Method Not Allowed", 416 to "Range Not Satisfiable", 502 to "Bad Gateway")
    }
}
