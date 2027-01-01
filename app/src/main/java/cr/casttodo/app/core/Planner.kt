package cr.casttodo.app.core

data class VideoStream(val codec: String, val pixFmt: String, val profile: String, val width: Int, val height: Int)
data class AudioStream(val index: Int, val codec: String, val channels: Int, val label: String)
data class Probe(
    val format: String,
    val durationSec: Double,
    val video: VideoStream?,
    val audios: List<AudioStream>
)

/** Lo que la TV sabe reproducir además de H.264 y VP8/VP9. */
data class TvSupport(val hevc: Boolean = false, val av1: Boolean = false)

sealed class Plan {
    /** El archivo se envía sin cambios. */
    data class Direct(val mime: String) : Plan()

    /** FFmpeg genera HLS. [copyVideo] = la imagen no se toca. */
    data class Convert(
        val copyVideo: Boolean,
        val copyAudio: Boolean,
        val fmp4: Boolean,
        val audioIndex: Int?,
        val video: VideoStream?
    ) : Plan()
}

object Planner {
    fun plan(p: Probe, extension: String, tv: TvSupport, audioPos: Int = 0, force: Boolean = false): Plan {
        val audio = p.audios.getOrNull(audioPos)
        val v = p.video
        val isWebm = extension == "webm" && "webm" in p.format
        val isMp4 = "mp4" in p.format
        // Con otra pista de audio elegida no sirve el archivo original: la TV usaría la primera.
        val firstAudio = audioPos == 0

        if (!force && firstAudio) {
            val stereo = audio == null || audio.channels <= 2
            if (v == null && audio != null) {
                if (p.format == "mp3") return Plan.Direct("audio/mpeg")
                if (isMp4 && audio.codec == "aac" && stereo) return Plan.Direct("audio/mp4")
            }
            if (v != null && isMp4 && canShow(v, tv) && v.codec in setOf("h264", "hevc", "av1") &&
                stereo && (audio == null || audio.codec in setOf("aac", "mp3"))
            ) return Plan.Direct("video/mp4")
            if (v != null && isWebm && canShow(v, tv) && v.codec in setOf("vp8", "vp9", "av1") &&
                (audio == null || audio.codec in setOf("opus", "vorbis"))
            ) return Plan.Direct("video/webm")
        }

        // Solo H.264 y HEVC se copian a HLS; lo demás se convierte.
        val copyVideo = !force && v != null && v.codec in setOf("h264", "hevc") && canShow(v, tv)
        return Plan.Convert(
            copyVideo = copyVideo,
            copyAudio = !force && audio != null && audio.codec == "aac" && audio.channels <= 2,
            fmp4 = copyVideo && v!!.codec == "hevc", // HEVC en HLS exige fMP4
            audioIndex = audio?.index,
            video = v
        )
    }

    private fun canShow(v: VideoStream, tv: TvSupport): Boolean {
        val eightBit = v.pixFmt in setOf("yuv420p", "yuvj420p", "")
        return when (v.codec) {
            "h264" -> eightBit
            "vp8" -> true
            "vp9" -> eightBit
            "hevc" -> tv.hevc && (eightBit || v.pixFmt == "yuv420p10le")
            "av1" -> tv.av1 && (eightBit || v.pixFmt == "yuv420p10le")
            else -> false
        }
    }

    /** Argumentos de FFmpeg. [encoder] se usa solo cuando hay que convertir la imagen. */
    fun ffmpegArgs(plan: Plan.Convert, input: String, outDir: String, startSec: Double, encoder: String): List<String> {
        val a = mutableListOf("-hide_banner", "-y")
        if (startSec > 0) a += listOf("-ss", "%.3f".format(java.util.Locale.US, startSec))
        a += listOf("-i", input)

        if (plan.video != null) {
            a += listOf("-map", "0:v:0")
            if (plan.copyVideo) {
                a += listOf("-c:v", "copy")
                if (plan.fmp4) a += listOf("-tag:v", "hvc1")
            } else {
                val big = plan.video.height > 1080
                val scale = if (big) "scale=-2:1080" else "scale=trunc(iw/2)*2:trunc(ih/2)*2"
                val rate = if (plan.video.height > 720) "6M" else if (plan.video.height > 480) "4M" else "2M"
                a += listOf("-vf", "$scale,format=yuv420p", "-c:v", encoder, "-b:v", rate, "-g", "60")
            }
        }
        if (plan.audioIndex != null) {
            a += listOf("-map", "0:${plan.audioIndex}")
            a += if (plan.copyAudio) listOf("-c:a", "copy")
            else listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2", "-ar", "48000")
        }
        a += listOf("-sn", "-dn", "-max_muxing_queue_size", "2048",
            "-f", "hls", "-hls_time", "4", "-hls_list_size", "0",
            "-hls_playlist_type", "event", "-hls_flags", "temp_file+independent_segments")
        a += if (plan.fmp4) listOf("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "init.mp4",
            "-hls_segment_filename", "$outDir/s%05d.m4s")
        else listOf("-hls_segment_type", "mpegts", "-hls_segment_filename", "$outDir/s%05d.ts")
        a += "$outDir/index.m3u8"
        return a
    }
}
