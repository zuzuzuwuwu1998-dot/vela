package com.example.vela.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.example.vela.model.AudioPreset
import com.example.vela.model.DownloadMode
import com.example.vela.model.DownloadOptions
import com.example.vela.model.MediaPreview
import com.example.vela.model.PlatformType
import com.example.vela.model.VideoQuality
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class DownloadResult(
    val outputFile: File?,
    val title: String,
    val uploader: String,
    val durationSec: Long,
    val thumbnailUrl: String?
)

class VelaDownloadEngine(private val context: Context) {

    fun getOutputDirectory(mode: DownloadMode): File {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return File(context.getExternalFilesDir(null) ?: context.filesDir, "Vela").apply { mkdirs() }
        }
        val base = when (mode) {
            DownloadMode.AUDIO -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            else -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        }
        val velaDir = File(base, "Vela")
        if (!velaDir.exists() && !velaDir.mkdirs()) {
            return File(context.getExternalFilesDir(null) ?: context.filesDir, "Vela").apply { mkdirs() }
        }
        return velaDir
    }

    private fun exportToPublicMediaStore(file: File, isAudio: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !file.exists()) return
        runCatching {
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase())
                ?: if (isAudio) "audio/mpeg" else "video/mp4"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    if (isAudio) "${Environment.DIRECTORY_MUSIC}/Vela" else "${Environment.DIRECTORY_MOVIES}/Vela"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }

    private fun applyCommonNetworkOptions(request: YoutubeDLRequest, cookiesTxt: String, url: String = "") {
        request.addOption("--no-check-certificates")
        request.addOption("--geo-bypass")
        request.addOption(
            "--user-agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        )
        if (PlatformType.detect(url) == PlatformType.KICK) {
            request.addOption("--referer", "https://kick.com/")
            request.addOption("--add-header", "Origin:https://kick.com")
        }
        if (cookiesTxt.isNotBlank()) {
            val cookieFile = File(context.filesDir, "vela_cookies.txt")
            cookieFile.writeText(cookiesTxt)
            request.addOption("--cookies", cookieFile.absolutePath)
        }
    }

    private data class IgEmbedMedia(
        val videoUrl: String,
        val title: String,
        val uploader: String,
        val thumbnailUrl: String?
    )

    private fun fetchInstagramEmbedMedia(url: String): IgEmbedMedia? {
        val shortcode = Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""")
            .find(url)?.groupValues?.getOrNull(1) ?: return null
        val embedUrl = "https://www.instagram.com/p/$shortcode/embed/captioned/"
        val conn = (URL(embedUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        val html = try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }

        fun unescapeJsonUrl(raw: String): String = raw
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")

        val videoRaw = Regex(""""video_url"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""<video[^>]+src="([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
            ?: return null
        val videoUrl = unescapeJsonUrl(videoRaw)
        val thumbRaw = Regex(""""display_url"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
        val uploader = Regex(""""username"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
            ?.let { "@$it" } ?: "Instagram"
        return IgEmbedMedia(
            videoUrl = videoUrl,
            title = "Instagram Reel ($shortcode)",
            uploader = uploader,
            thumbnailUrl = thumbRaw?.let(::unescapeJsonUrl)
        )
    }

    suspend fun fetchMediaInfo(url: String, cookiesTxt: String = ""): Result<MediaPreview> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                val request = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    addOption("--socket-timeout", "15")
                    applyCommonNetworkOptions(this, cookiesTxt, url)
                }
                val info = YoutubeDL.getInstance().getInfo(request)
                val approxBytes = info.formats
                    ?.mapNotNull { it.fileSizeApproximate.takeIf { s -> s > 0 } ?: it.fileSize.takeIf { s -> s > 0 } }
                    ?.maxOrNull()
                MediaPreview(
                    url = url,
                    title = info.title ?: "Untitled Media",
                    uploader = info.uploader ?: info.uploaderId ?: "Unknown Creator",
                    durationSec = info.duration.toLong(),
                    thumbnailUrl = info.thumbnail,
                    platform = PlatformType.detect(url),
                    estimatedSizeMb = approxBytes?.let { it / (1024.0 * 1024.0) }
                )
            } catch (err: Throwable) {
                if (PlatformType.detect(url) == PlatformType.INSTAGRAM) {
                    val ig = fetchInstagramEmbedMedia(url)
                    if (ig != null) {
                        return@runCatching MediaPreview(
                            url = url,
                            title = ig.title,
                            uploader = ig.uploader,
                            durationSec = 0L,
                            thumbnailUrl = ig.thumbnailUrl,
                            platform = PlatformType.INSTAGRAM,
                            estimatedSizeMb = null
                        )
                    }
                }
                throw err
            }
        }
    }

    suspend fun executeDownload(
        taskId: String,
        url: String,
        options: DownloadOptions,
        cookiesTxt: String = "",
        onProgress: (progress: Float, etaSeconds: Long, line: String) -> Unit
    ): Result<DownloadResult> = withContext(Dispatchers.IO) {
        runCatching {
            val outDir = getOutputDirectory(options.mode)
            val markerPrefix = "VELA_${taskId.take(8)}_"
            val request = buildRequest(url, options, outDir, markerPrefix, cookiesTxt)

            val response = try {
                YoutubeDL.getInstance().execute(request, taskId) { progress, etaInSeconds, line ->
                    onProgress(progress.coerceIn(0f, 100f), etaInSeconds, line ?: "")
                }
            } catch (err: Throwable) {
                if (PlatformType.detect(url) == PlatformType.INSTAGRAM) {
                    val ig = fetchInstagramEmbedMedia(url)
                        ?: throw IllegalStateException(
                            "Instagram blocked anonymous request. Paste cookies.txt in Settings or retry later.",
                            err
                        )
                    onProgress(5f, 0L, "Using Instagram embed fallback...")
                    val fallbackRequest = buildRequest(ig.videoUrl, options, outDir, markerPrefix, cookiesTxt)
                    YoutubeDL.getInstance().execute(fallbackRequest, taskId) { progress, etaInSeconds, line ->
                        onProgress(progress.coerceIn(0f, 100f), etaInSeconds, line ?: "")
                    }
                } else {
                    throw err
                }
            }

            val outputFile = findDownloadedFile(outDir, markerPrefix)
                ?: parseFilePathFromOutput(response.out)
                ?: outDir.listFiles()?.maxByOrNull { it.lastModified() }

            if (outputFile != null && outputFile.exists()) {
                val isAudio = options.mode == DownloadMode.AUDIO ||
                    (options.mode == DownloadMode.CLIPPER && options.clipAudioOnly) ||
                    outputFile.extension.lowercase() in setOf("mp3", "m4a", "flac", "opus", "wav")
                exportToPublicMediaStore(outputFile, isAudio)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(outputFile.absolutePath),
                    null,
                    null
                )
            }

            val cleanName = outputFile?.nameWithoutExtension
                ?.removePrefix(markerPrefix)
                ?.ifBlank { null }
                ?: "Vela Download"

            DownloadResult(
                outputFile = outputFile,
                title = cleanName,
                uploader = PlatformType.detect(url).label,
                durationSec = 0L,
                thumbnailUrl = null
            )
        }
    }

    fun cancelDownload(taskId: String) {
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(taskId)
        }
    }

    private fun buildRequest(
        url: String,
        options: DownloadOptions,
        outDir: File,
        markerPrefix: String,
        cookiesTxt: String
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        val template = File(outDir, "${markerPrefix}%(title).80s.%(ext)s").absolutePath
        request.addOption("-o", template)
        request.addOption("--no-mtime")
        request.addOption("--no-playlist")
        applyCommonNetworkOptions(request, cookiesTxt, url)

        if (options.useAria2c) {
            request.addOption("--external-downloader", "aria2c")
            request.addOption("--external-downloader-args", "aria2c:-x 8 -s 8 -k 1M")
        }

        if (options.sponsorBlock && options.mode != DownloadMode.COMMAND) {
            request.addOption("--sponsorblock-remove", "sponsor,intro,outro")
        }

        when (options.mode) {
            DownloadMode.VIDEO -> {
                val formatExpr = when (options.videoQuality) {
                    VideoQuality.BEST -> "bv*+ba/b"
                    VideoQuality.Q_1080P -> "bv*[height<=1080]+ba/b[height<=1080]/b"
                    VideoQuality.Q_720P -> "bv*[height<=720]+ba/b[height<=720]/b"
                    VideoQuality.Q_480P -> "bv*[height<=480]+ba/b[height<=480]/b"
                }
                request.addOption("-f", formatExpr)
                request.addOption("--merge-output-format", options.videoContainer.ext)
                if (options.embedThumbnail) {
                    request.addOption("--embed-thumbnail")
                }
                if (options.embedSubtitles) {
                    request.addOption("--write-auto-subs")
                    request.addOption("--embed-subs")
                }
                request.addOption("--add-metadata")
            }

            DownloadMode.AUDIO -> {
                request.addOption("-x")
                request.addOption("--audio-format", options.audioPreset.format)
                when (options.audioPreset) {
                    AudioPreset.MP3_320 -> request.addOption("--audio-quality", "0")
                    AudioPreset.M4A_AAC -> request.addOption("--audio-quality", "0")
                    AudioPreset.FLAC_HIFI -> request.addOption("--audio-quality", "0")
                    AudioPreset.PODCAST_VOICE -> {
                        request.addOption("--audio-quality", "64K")
                        request.addOption("--postprocessor-args", "ffmpeg:-ac 1")
                    }
                    AudioPreset.RINGTONE_30S -> {
                        request.addOption("--audio-quality", "192K")
                        request.addOption("--download-sections", "*00:00-00:30")
                        request.addOption("--downloader-args", "ffmpeg_i:-tls_verify 0")
                    }
                }
                if (options.embedThumbnail) {
                    request.addOption("--embed-thumbnail")
                }
                request.addOption("--add-metadata")
            }

            DownloadMode.CLIPPER -> {
                val start = options.clipStart.trim().ifBlank { "00:00" }
                val end = options.clipEnd.trim().ifBlank { "00:30" }
                request.addOption("--download-sections", "*$start-$end")
                request.addOption("--force-keyframes-at-cuts")
                request.addOption("--downloader-args", "ffmpeg_i:-tls_verify 0")
                if (PlatformType.detect(url) == PlatformType.KICK) {
                    request.addOption("--hls-use-mpegts")
                }
                if (options.clipAudioOnly) {
                    request.addOption("-x")
                    request.addOption("--audio-format", "mp3")
                } else {
                    request.addOption("-f", "bv*[height<=1080]+ba/b[height<=1080]/b")
                    request.addOption("--merge-output-format", "mp4")
                }
                request.addOption("--add-metadata")
            }

            DownloadMode.COMMAND -> {
                val tokens = splitCommandArgs(options.customCommand)
                var i = 0
                while (i < tokens.size) {
                    val token = tokens[i]
                    if (token.startsWith("-") && i + 1 < tokens.size && !tokens[i + 1].startsWith("-")) {
                        request.addOption(token, tokens[i + 1])
                        i += 2
                    } else {
                        request.addOption(token)
                        i += 1
                    }
                }
            }
        }
        return request
    }

    private fun findDownloadedFile(dir: File, markerPrefix: String): File? {
        return dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(markerPrefix) }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun parseFilePathFromOutput(output: String?): File? {
        if (output.isNullOrBlank()) return null
        val regex = Regex("""Destination:\s+(.+)""")
        val match = regex.findAll(output).lastOrNull()?.groupValues?.getOrNull(1)?.trim()
        return match?.let { File(it) }?.takeIf { it.exists() }
    }

    private fun splitCommandArgs(command: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var quoteChar = '"'
        for (ch in command) {
            when {
                (ch == '"' || ch == '\'') && !inQuotes -> {
                    inQuotes = true
                    quoteChar = ch
                }
                ch == quoteChar && inQuotes -> {
                    inQuotes = false
                }
                ch.isWhitespace() && !inQuotes -> {
                    if (current.isNotEmpty()) {
                        result.add(current.toString())
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }
}

