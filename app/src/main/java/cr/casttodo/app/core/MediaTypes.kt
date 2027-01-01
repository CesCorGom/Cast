package cr.casttodo.app.core

object MediaTypes {
    const val HLS = "application/x-mpegURL"

    private val mimes = mapOf(
        "m3u8" to HLS, "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime",
        "webm" to "video/webm", "mkv" to "video/x-matroska", "avi" to "video/x-msvideo",
        "ts" to "video/mp2t", "m4s" to "video/mp4", "flv" to "video/x-flv", "wmv" to "video/x-ms-wmv",
        "mpg" to "video/mpeg", "mpeg" to "video/mpeg", "3gp" to "video/3gpp", "ogv" to "video/ogg",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "flac" to "audio/flac",
        "vtt" to "text/vtt"
    )
    private val detectable = setOf(
        "m3u8", "mp4", "m4v", "mov", "webm", "mkv", "avi", "flv", "wmv", "mpg", "mpeg", "3gp", "ogv"
    )

    fun extension(url: String): String {
        val path = url.substringBefore('#').substringBefore('?')
        return path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    }

    fun mime(name: String): String? = mimes[extension(name)]

    fun isHls(url: String): Boolean = extension(url) == "m3u8"

    /** Indica si un pedido de la página es un video que se puede enviar. */
    fun isVideo(url: String): Boolean =
        (url.startsWith("http://") || url.startsWith("https://")) && extension(url) in detectable
}
