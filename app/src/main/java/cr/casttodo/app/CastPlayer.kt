package cr.casttodo.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.CookieManager
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import cr.casttodo.app.core.AudioStream
import cr.casttodo.app.core.Hls
import cr.casttodo.app.core.LocalSource
import cr.casttodo.app.core.MediaServer
import cr.casttodo.app.core.MediaTypes
import cr.casttodo.app.core.Net
import cr.casttodo.app.core.Plan
import cr.casttodo.app.core.Planner
import cr.casttodo.app.core.Probe
import cr.casttodo.app.core.Subtitles
import cr.casttodo.app.core.TvSupport
import cr.casttodo.app.core.VideoStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors

/**
 * Decide cómo enviar cada video y controla la reproducción en la TV.
 * Salvo el análisis, todo corre en el hilo principal.
 */
class CastPlayer(private val app: Context) {

    interface Ui {
        fun onChanged()
        fun needTv()
        fun chooseAudio(options: List<AudioStream>, done: (Int) -> Unit)
        fun offerConversion(message: String)
    }

    private class Media(val title: String, val path: String, val ext: String, val webHls: Boolean)

    var ui: Ui? = null
    var status = ""; private set
    var title = ""; private set
    val active: Boolean get() = media != null
    val isPlaying: Boolean get() = client?.isPlaying == true
    val durationSec: Double
        get() = probe?.durationSec?.takeIf { it > 0 } ?: ((client?.streamDuration ?: 0L) / 1000.0).coerceAtLeast(0.0)
    val positionSec: Double get() = offsetSec + (client?.approximateStreamPosition ?: 0L) / 1000.0

    @Volatile var userAgent: String = ""

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val prefs = app.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val hlsRoot = File(app.cacheDir, "hls")
    private val server = MediaServer { url ->
        buildMap {
            if (userAgent.isNotEmpty()) put("User-Agent", userAgent)
            CookieManager.getInstance().getCookie(url)?.let { put("Cookie", it) }
        }
    }

    private var media: Media? = null
    private var probe: Probe? = null
    private var plan: Plan? = null
    private var audioPos = 0
    private var forced = false
    private var loaded = false
    private var errorShown = false
    private var waitingTv = false

    private var offsetSec = 0.0
    private var outDir: File? = null
    private var sessionId: Long? = null
    private var subtitle: String? = null

    /** Cambia con cada video o salto, para descartar respuestas atrasadas. */
    private var gen = 0

    private val castContext: CastContext? = try {
        @Suppress("DEPRECATION")
        CastContext.getSharedInstance(app)
    } catch (_: Exception) {
        null // celular sin servicios de Google
    }
    private val client: RemoteMediaClient?
        get() = castContext?.sessionManager?.currentCastSession?.takeIf { it.isConnected }?.remoteMediaClient

    private val clientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val c = client ?: return
            if (loaded && c.playerState == MediaStatus.PLAYER_STATE_IDLE && c.idleReason == MediaStatus.IDLE_REASON_ERROR) {
                playbackFailed()
            }
            ui?.onChanged()
        }
    }

    init {
        hlsRoot.deleteRecursively()
        castContext?.sessionManager?.addSessionManagerListener(object : SessionManagerListener<CastSession> {
            override fun onSessionStarted(s: CastSession, id: String) = connected(s)
            override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = connected(s)
            override fun onSessionEnded(s: CastSession, error: Int) = release()
            override fun onSessionStarting(s: CastSession) {}
            override fun onSessionStartFailed(s: CastSession, error: Int) { say(app.getString(R.string.tv_failed)) }
            override fun onSessionEnding(s: CastSession) {}
            override fun onSessionResuming(s: CastSession, id: String) {}
            override fun onSessionResumeFailed(s: CastSession, error: Int) {}
            override fun onSessionSuspended(s: CastSession, reason: Int) {}
        }, CastSession::class.java)
    }

    private fun connected(s: CastSession) {
        s.remoteMediaClient?.let {
            it.unregisterCallback(clientCallback)
            it.registerCallback(clientCallback)
        }
        if (waitingTv) { waitingTv = false; prepare() }
        ui?.onChanged()
    }

    // ---------- Ajustes de la TV ----------

    var tv: TvSupport
        get() = TvSupport(prefs.getBoolean("hevc", false), prefs.getBoolean("av1", false))
        set(v) { prefs.edit().putBoolean("hevc", v.hevc).putBoolean("av1", v.av1).apply() }

    // ---------- Abrir ----------

    fun openWeb(url: String, referer: String?, pageTitle: String) {
        reset()
        val path = server.addRemote(url, referer)
        begin(Media(pageTitle.ifBlank { Uri.parse(url).host ?: url }, path, MediaTypes.extension(url), MediaTypes.isHls(url)))
    }

    fun openFile(uri: Uri) {
        reset()
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "video"
        val size = try {
            app.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (_: Exception) { -1L }
        if (size <= 0) return say(app.getString(R.string.file_unreadable))

        val src = object : LocalSource {
            override val length = size
            override fun open(from: Long): InputStream {
                val fd = app.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.IOException("No se pudo abrir")
                return ParcelFileDescriptor.AutoCloseInputStream(fd).also { it.channel.position(from) }
            }
        }
        val ext = MediaTypes.extension(name)
        val path = server.addLocal(src, MediaTypes.mime(name) ?: "application/octet-stream", ext)
        begin(Media(name, path, ext, false))
    }

    private fun begin(m: Media) {
        media = m
        title = m.title
        if (client == null) {
            waitingTv = true
            say(app.getString(R.string.choose_tv))
            ui?.needTv()
        } else prepare()
    }

    // ---------- Analizar y decidir ----------

    private fun prepare() {
        val m = media ?: return
        StreamService.start(app, m.title)
        if (m.webHls && !forced) {
            plan = null
            return load(m.path, MediaTypes.HLS, 0.0)
        }
        say(app.getString(R.string.analyzing))
        val g = ++gen
        io.execute {
            val p = analyze("http://127.0.0.1:${server.port}${m.path}")
            main.post {
                if (g != gen) return@post
                probe = p
                when {
                    p == null || (p.video == null && p.audios.isEmpty()) -> {
                        say(app.getString(R.string.cant_read))
                        StreamService.stop(app)
                    }
                    p.audios.size > 1 && ui != null -> ui?.chooseAudio(p.audios) { pos ->
                        if (g == gen) { audioPos = pos; execute(0.0) }
                    }
                    else -> execute(0.0)
                }
            }
        }
    }

    private fun analyze(url: String): Probe? = try {
        FFprobeKit.getMediaInformation(url).mediaInformation?.let { info ->
            val streams = info.streams.orEmpty()
            val video = streams.firstOrNull { it.type == "video" }?.let {
                VideoStream(it.codec.orEmpty(), it.getStringProperty("pix_fmt").orEmpty(),
                    it.getStringProperty("profile").orEmpty(), (it.width ?: 0L).toInt(), (it.height ?: 0L).toInt())
            }
            val audios = streams.filter { it.type == "audio" }.mapIndexed { i, s ->
                val lang = s.tags?.optString("language").orEmpty()
                val name = s.tags?.optString("title").orEmpty()
                val label = listOf("${i + 1}", lang, name, s.codec.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
                AudioStream((s.index ?: 0L).toInt(), s.codec.orEmpty(),
                    s.getNumberProperty("channels")?.toInt() ?: 2, label)
            }
            Probe(info.format.orEmpty(), info.duration?.toDoubleOrNull() ?: 0.0, video, audios)
        }
    } catch (_: Exception) {
        null
    }

    private fun execute(startSec: Double) {
        val m = media ?: return
        val p = probe ?: return
        when (val d = Planner.plan(p, m.ext, tv, audioPos, forced)) {
            is Plan.Direct -> { plan = d; load(m.path, d.mime, startSec) }
            is Plan.Convert -> { plan = d; convert(d, startSec, HARDWARE) }
        }
    }

    // ---------- Convertir ----------

    private fun convert(p: Plan.Convert, startSec: Double, encoder: String) {
        val m = media ?: return
        cancelConversion()
        val g = ++gen
        loaded = false
        offsetSec = startSec
        val dir = File(hlsRoot, "$g").apply { mkdirs() }
        outDir = dir
        say(app.getString(if (p.copyVideo || p.video == null) R.string.adapting else R.string.converting))

        val args = Planner.ffmpegArgs(p, "http://127.0.0.1:${server.port}${m.path}", dir.path, startSec, encoder)
        val session = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray()) { s ->
            val ok = ReturnCode.isSuccess(s.returnCode)
            main.post {
                if (g != gen || ok) return@post
                when {
                    loaded -> say(app.getString(R.string.conversion_cut))
                    !p.copyVideo && p.video != null && encoder == HARDWARE -> convert(p, startSec, SOFTWARE)
                    else -> { say(app.getString(R.string.conversion_failed)); StreamService.stop(app) }
                }
            }
        }
        sessionId = session.sessionId
        waitFirstSegments(g, dir, p)
    }

    private fun waitFirstSegments(g: Int, dir: File, p: Plan.Convert) {
        main.postDelayed({
            if (g == gen) {
                val list = File(dir, "index.m3u8").takeIf { it.isFile }?.readText().orEmpty()
                if (Hls.duration(list) >= 8 || "#EXT-X-ENDLIST" in list) {
                    load(server.addDir(dir, "index.m3u8"), MediaTypes.HLS, 0.0, p.fmp4)
                } else waitFirstSegments(g, dir, p)
            }
        }, 400)
    }

    private fun cancelConversion() {
        sessionId?.let { FFmpegKit.cancel(it) }
        sessionId = null
        outDir?.let { d -> io.execute { d.deleteRecursively() } }
        outDir = null
    }

    // ---------- Enviar a la TV ----------

    private fun load(path: String, mime: String, startSec: Double, fmp4: Boolean? = null) {
        val c = client ?: return say(app.getString(R.string.choose_tv))
        val ip = Net.lanAddress() ?: return say(app.getString(R.string.no_wifi))
        val base = "http://$ip:${server.port}"

        val info = MediaInfo.Builder(base + path)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(mime)
            .setMetadata(MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                putString(MediaMetadata.KEY_TITLE, title)
            })
        if (fmp4 == true) {
            info.setHlsSegmentFormat(HlsSegmentFormat.FMP4)
            info.setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
        }
        val request = MediaLoadRequestData.Builder()
            .setAutoplay(true)
            .setCurrentTime((startSec * 1000).toLong())
        subtitle?.let { text ->
            val vtt = server.addText(Subtitles.toVtt(text, offsetSec), "text/vtt", "sub.vtt")
            info.setMediaTracks(listOf(
                MediaTrack.Builder(1, MediaTrack.TYPE_TEXT)
                    .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                    .setContentId(base + vtt)
                    .setContentType("text/vtt")
                    .setLanguage("es")
                    .setName("Subtítulos")
                    .build()
            ))
            request.setActiveTrackIds(longArrayOf(1))
        }
        errorShown = false
        loaded = true
        val g = gen
        say(app.getString(when (val p = plan) {
            is Plan.Convert -> if (p.copyVideo) R.string.mode_adapted else R.string.mode_converted
            else -> R.string.mode_direct
        }))
        c.load(request.setMediaInfo(info.build()).build()).setResultCallback { r ->
            if (g == gen && !r.status.isSuccess && r.status.statusCode != REPLACED) playbackFailed()
        }
    }

    private fun playbackFailed() {
        if (errorShown) return
        errorShown = true
        say(app.getString(R.string.tv_rejected))
        val p = plan
        val fullyConverted = p is Plan.Convert && !p.copyVideo
        if (!fullyConverted) ui?.offerConversion(app.getString(R.string.offer_conversion))
    }

    // ---------- Controles ----------

    fun togglePlay() { client?.let { if (it.isPlaying) it.pause() else it.play() } }

    fun seekTo(sec: Double) {
        val c = client ?: return
        val p = plan
        if (p is Plan.Convert) {
            val ready = outDir?.let { File(it, "index.m3u8") }?.takeIf { it.isFile }?.let { Hls.duration(it.readText()) } ?: 0.0
            // Fuera de lo ya convertido: se empieza de nuevo desde ese punto.
            if (sec < offsetSec || sec > offsetSec + ready - 5) return convert(p, sec, HARDWARE)
        }
        c.seek(MediaSeekOptions.Builder().setPosition(((sec - offsetSec) * 1000).toLong()).build())
    }

    fun forceConversion() {
        if (media == null) return
        forced = true
        if (client == null) { waitingTv = true; ui?.needTv(); return }
        if (probe != null) execute(positionSec) else prepare()
    }

    fun setSubtitle(uri: Uri): Boolean {
        val bytes = try {
            app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (_: Exception) { null } ?: return false
        if (bytes.size > 5_000_000) return false
        val text = Subtitles.decode(bytes)
        if ("-->" !in text) return false
        subtitle = text
        // Se recarga en el mismo punto para que la TV tome los subtítulos.
        val m = media
        if (m != null && loaded) when (val p = plan) {
            is Plan.Convert -> outDir?.let { d ->
                load(server.addDir(d, "index.m3u8"), MediaTypes.HLS, positionSec - offsetSec, p.fmp4)
            }
            is Plan.Direct -> load(m.path, p.mime, positionSec)
            null -> load(m.path, MediaTypes.HLS, positionSec)
        }
        return true
    }

    fun stop() {
        client?.stop()
        release()
    }

    private fun release() {
        reset()
        StreamService.stop(app)
        ui?.onChanged()
    }

    private fun reset() {
        gen++
        cancelConversion()
        server.clear()
        media = null; probe = null; plan = null; subtitle = null
        audioPos = 0; offsetSec = 0.0
        forced = false; loaded = false; errorShown = false; waitingTv = false
        status = ""; title = ""
    }

    private fun say(s: String) {
        status = s
        ui?.onChanged()
    }

    private companion object {
        const val HARDWARE = "h264_mediacodec"
        const val SOFTWARE = "libopenh264"
        const val REPLACED = 2103 // CastStatusCodes.REPLACED: otra carga tomó su lugar
    }
}
