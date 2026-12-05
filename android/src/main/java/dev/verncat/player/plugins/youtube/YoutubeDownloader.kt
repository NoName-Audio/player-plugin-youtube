package dev.verncat.player.plugins.youtube

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal const val SEARCH_RESULT_LIMIT = 120
private val playlistIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal data class SearchResults(val entries: JSONArray, val album: String, val albumArtist: String)

internal fun JSONObject.metadataText(vararg fields: String): String = fields.firstNotNullOfOrNull {
    (opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty)
}.orEmpty()

internal fun playlistSearchUrl(query: String): String? {
    val uri = try { URI(query) } catch (_: URISyntaxException) { return null }
    if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
    when (uri.rawAuthority?.lowercase()) {
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" -> Unit
        else -> return null
    }
    if (uri.rawPath != "/playlist" && uri.rawPath != "/watch") return null
    val params = uri.rawQuery?.split('&') ?: return null
    val list = params.singleOrNull { it.substringBefore('=') == "list" }
        ?.substringAfter('=', "")?.takeIf(playlistIdPattern::matches) ?: return null
    return "https://www.youtube.com/playlist?list=$list"
}

object YoutubeDownloader {
    private const val updateInterval = 24 * 60 * 60 * 1000L
    private fun updatePrefs(context: Context) = context.getSharedPreferences("player_youtube_updates", Context.MODE_PRIVATE)
    var updateError: String? = null
        private set

    fun version(context: Context): String {
        YoutubeDL.init(context)
        return YoutubeDL.execute(YoutubeDLRequest(emptyList<String>()).apply { addOption("--version") }).out.trim()
    }

    fun update(context: Context) {
        YoutubeDL.init(context)
        updatePrefs(context).edit().putLong("lastAttempt", System.currentTimeMillis()).apply()
        try {
            YoutubeDL.updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
            updateError = null
        } catch (error: Exception) {
            updateError = "Could not update yt-dlp: ${error.message ?: error.javaClass.simpleName}".take(1000)
            throw IllegalStateException(updateError, error)
        }
    }

    private fun prepare(context: Context) {
        YoutubeDL.init(context)
        val elapsed = System.currentTimeMillis() - updatePrefs(context).getLong("lastAttempt", 0)
        if (elapsed !in 0 until updateInterval) {
            try { update(context) } catch (_: IllegalStateException) { /* Keep using the installed version; settings show the error. */ }
        }
    }
    internal fun search(context: Context, query: String): SearchResults {
        require(query.isNotBlank() && query.length <= 500) { "Invalid YouTube query" }
        val playlistUrl = playlistSearchUrl(query)
        val videoUrl = if (playlistUrl == null) videoId(query)?.let { "https://www.youtube.com/watch?v=$it" } else null
        prepare(context)
        val request = YoutubeDLRequest(playlistUrl ?: videoUrl ?: "ytsearch30:$query").apply {
            addOption("--ignore-config")
            addOption("--flat-playlist")
            addOption("--dump-single-json")
            addOption("--skip-download")
            if (playlistUrl != null) {
                addOption("--yes-playlist")
                addOption("--playlist-items", "1:$SEARCH_RESULT_LIMIT")
            }
            if (videoUrl != null) addOption("--no-playlist")
        }
        val response = JSONObject(YoutubeDL.execute(request, redirectErrorStream = false).out)
        val album = if (playlistUrl != null) response.metadataText("title", "playlist_title") else ""
        val albumArtist = if (album.isNotEmpty()) {
            response.metadataText("channel", "uploader", "playlist_channel", "playlist_uploader").ifEmpty { "Various Artists" }
        } else ""
        val entries = if (videoUrl != null) JSONArray().put(response) else response.getJSONArray("entries")
        return SearchResults(entries, album, albumArtist)
    }

    /** Blocking; returns a completed media file owned by the caller. */
    internal fun download(
        context: Context, url: String, directory: File, video: Boolean, saveData: Boolean,
        cookies: ByteArray?,
        onProgress: (Float) -> Unit,
    ): File {
        require(url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)) {
            "Expected an HTTP or HTTPS video URL"
        }
        prepare(context)
        if (video) FFmpeg.init(context)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Cannot create download directory: $directory")
        }
        val id = UUID.randomUUID().toString()
        val stage = File(directory, ".download-$id")
        if (!stage.mkdir()) throw IOException("Cannot create download staging directory")
        try {
            val request = YoutubeDLRequest(url).apply {
                addOption("--ignore-config")
                if (cookies != null) {
                    val cookieFile = File(stage, "cookies.txt")
                    cookieFile.writeBytes(cookies)
                    addOption("--cookies", cookieFile.absolutePath)
                }
                addOption("--no-playlist")
                addOption("--playlist-items", "1")
                addOption("--newline")
                if (video) {
                    // Fail if the merger is unavailable rather than publishing an unmerged track.
                    addOption("--abort-on-error")
                    addOption("--format", if (saveData) {
                        "worst[ext=mp4][vcodec^=avc1][acodec^=mp4a]/worstvideo+worstaudio/worst[ext~='^(mp4|webm)$']"
                    } else "bestvideo+bestaudio/best[ext~='^(mp4|webm)$']")
                    addOption("--merge-output-format", "webm/mp4")
                } else {
                    val format = if (saveData) "worstaudio" else "bestaudio"
                    addOption("--format", "$format[ext=webm][acodec=opus][vcodec=none]")
                }
                addOption("--fixup", "never")
                addOption("--paths", stage.absolutePath)
                addOption("--restrict-filenames")
                addOption("--output", "%(title).100B [%(id)s].%(ext)s")
            }
            YoutubeDL.execute(request, redirectErrorStream = false) { percent, _, _ ->
                if (percent.isFinite() && percent >= 0f) onProgress(percent.coerceAtMost(100f))
            }
            val media = stage.listFiles()?.singleOrNull {
                it.isFile && (it.extension == "webm" || video && it.extension == "mp4")
            } ?: throw IOException(if (video) "yt-dlp did not produce one MP4 or WebM video" else "yt-dlp did not produce one webm file")
            val result = File(directory, media.name)
            if (media.length() == 0L || !media.renameTo(result)) {
                throw IOException("Could not publish downloaded media")
            }
            return result
        } finally {
            stage.deleteRecursively()
        }
    }
}
