package cr.casttodo.app.core

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

object Subtitles {
    private val time = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})")
    private val cue = Regex("(\\S+)\\s+-->\\s+(\\S+)(.*)")

    /** UTF-8 si es válido; si no, Windows-1252, muy común en subtítulos en español. */
    fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    } catch (_: Exception) {
        String(bytes, charset("windows-1252"))
    }

    /** Convierte SRT o VTT a WebVTT y resta [offsetSec] a los tiempos. */
    fun toVtt(source: String, offsetSec: Double = 0.0): String {
        val out = StringBuilder("WEBVTT\n\n")
        val blocks = source.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n{2,}"))
        for (b in blocks) {
            val lines = b.trim('\n').split("\n")
            val i = lines.indexOfFirst { "-->" in it }
            if (i < 0) continue
            val m = cue.find(lines[i]) ?: continue
            val start = (seconds(m.groupValues[1]) ?: continue) - offsetSec
            val end = (seconds(m.groupValues[2]) ?: continue) - offsetSec
            if (end <= 0) continue
            out.append(stamp(maxOf(0.0, start))).append(" --> ").append(stamp(end)).append('\n')
            lines.drop(i + 1).forEach { out.append(it.replace(Regex("\\{\\\\[^}]*\\}"), "")).append('\n') }
            out.append('\n')
        }
        return out.toString()
    }

    private fun seconds(s: String): Double? {
        val g = time.find(s)?.groupValues ?: return null
        return (g[1].ifEmpty { "0" }.toInt() * 3600 + g[2].toInt() * 60 + g[3].toInt()) +
            g[4].padEnd(3, '0').toInt() / 1000.0
    }

    private fun stamp(t: Double): String {
        val ms = Math.round(t * 1000)
        return String.format(Locale.US, "%02d:%02d:%02d.%03d",
            ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)
    }
}
