package cr.casttodo.app.core

import java.net.URI
import java.net.URL

object Hls {
    private val uriAttr = Regex("URI=\"([^\"]+)\"")

    /** Cambia todas las direcciones de una lista HLS para que pasen por el celular. */
    fun rewrite(text: String, baseUrl: String, proxy: (String) -> String): String =
        text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> line
                line.startsWith("#") -> uriAttr.replace(line) { m ->
                    "URI=\"" + convert(m.groupValues[1], baseUrl, proxy) + "\""
                }
                else -> convert(line, baseUrl, proxy)
            }
        }

    private fun convert(ref: String, base: String, proxy: (String) -> String): String {
        val abs = resolve(base, ref)
        return if (abs.startsWith("http://") || abs.startsWith("https://")) proxy(abs) else ref
    }

    fun resolve(base: String, ref: String): String {
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(ref)) return ref
        return try {
            URI(base).resolve(ref).toString()
        } catch (_: Exception) {
            URL(URL(base), ref).toString() // direcciones con caracteres que URI rechaza
        }
    }

    /** Sin esto, algunos receptores empiezan por el final una lista que aún está creciendo. */
    fun startAtZero(playlist: String): String =
        if ("#EXT-X-START" in playlist) playlist
        else playlist.replaceFirst("#EXTM3U", "#EXTM3U\n#EXT-X-START:TIME-OFFSET=0,PRECISE=YES")

    /** Segundos ya convertidos. */
    fun duration(playlist: String): Double =
        Regex("#EXTINF:([0-9.]+)").findAll(playlist).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
}
