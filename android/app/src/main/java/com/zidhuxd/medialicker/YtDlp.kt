package com.zidhuxd.medialicker

import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A dropped or refused connection: worth another try. [expired] means the saved addresses are stale,
 * [blocked] that the site is turning this connection away for a while.
 */
class NetworkError(message: String, val expired: Boolean, val blocked: Boolean = false) : IOException(message)

/** Runs yt-dlp. Format selection mirrors bot/src/dl-formats.js. */
object YtDlp {
    private val QUALITIES = setOf("best", "2160", "1440", "1080", "720", "480", "360")
    private val FORMAT_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_.+-]{0,47}$")

    // Waits with yt-dlp already imported, then runs the arguments it is handed on stdin.
    private val BOOT = """
        import json, sys
        import yt_dlp, yt_dlp.networking, yt_dlp.postprocessor
        from yt_dlp.extractor import gen_extractor_classes, youtube
        gen_extractor_classes()
        line = sys.stdin.readline()
        if line:
            yt_dlp.main(json.loads(line))
    """.trimIndent()

    private class Spare(val process: Process, val pidFile: File)

    private var spare: Spare? = null
    private val warmer = Executors.newSingleThreadExecutor()

    private fun spawn(): Spare {
        val pidFile = File(Engine.runDir, "${UUID.randomUUID()}.pid")
        return Spare(Engine.python(listOf("-P", "-c", BOOT), pidFile).start(), pidFile)
    }

    /** Starts the next yt-dlp ahead of time, so a new link does not wait for Python to load. */
    fun warm() {
        warmer.execute {
            runCatching {
                synchronized(this) {
                    if (Engine.isReady() && spare?.process?.isAlive != true) spare = spawn()
                }
            }
        }
    }

    /** Drops the waiting process; needed when yt-dlp itself is replaced. */
    @Synchronized
    fun reset() {
        spare?.process?.destroyForcibly()
        spare = null
    }

    @Synchronized
    private fun take(): Spare = spare?.takeIf { it.process.isAlive }?.also { spare = null } ?: spawn()

    private fun common(): List<String> = listOf(
        "--ignore-config", "--no-playlist", "--no-color", "--newline", "--restrict-filenames",
        "--no-mtime", // part files stay: they are what a retry resumes from
        "--cache-dir", Engine.cacheDir,
        "--ffmpeg-location", Engine.ffmpegPath,
        "--js-runtimes", "quickjs:${Engine.qjsPath}",
        "--concurrent-fragments", "8",
        "--http-chunk-size", "10M",
        "--socket-timeout", "20",
        "--retries", "8",
        "--fragment-retries", "12",
        "--retry-sleep", "linear=1::2",
        "--abort-on-unavailable-fragment",
    )

    class Run(val process: Process, private val pidFile: File) {
        /** Stops Python and anything it started (ffmpeg, qjs). */
        fun kill() {
            runCatching { Os.kill(-pidFile.readText().trim().toInt(), OsConstants.SIGKILL) }
            process.destroyForcibly()
        }
    }

    /** Starts yt-dlp, streaming output lines; returns (exit code, stdout, stderr). */
    fun execute(
        args: List<String>,
        workDir: File,
        timeoutSec: Long,
        onStart: (Run) -> Unit = {},
        onLine: (String) -> Unit = {},
    ): Triple<Int, String, String> {
        workDir.mkdirs()
        val next = take()
        val process = next.process
        val pidFile = next.pidFile
        val run = Run(process, pidFile)
        process.outputStream.use { it.write((JSONArray(common() + args).toString() + "\n").toByteArray()) }
        warm()
        onStart(run)
        val out = StringBuilder()
        val err = StringBuilder()
        val errReader = thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { err.appendLine(it); onLine(it) }
            }
        }
        val outReader = thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine {
                    if (it.startsWith("{")) out.appendLine(it)
                    onLine(it)
                }
            }
        }
        if (!process.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            run.kill()
            throw IOException(
                if ("--dump-single-json" in args) "The site took too long to answer. Try again."
                else "Download timed out. Try a lower quality or a shorter clip.",
            )
        }
        outReader.join(5_000)
        errReader.join(5_000)
        pidFile.delete()
        return Triple(process.exitValue(), out.toString(), err.toString())
    }

    /** Extra flags to retry with for the failures the web server also works around. */
    private fun fallbackFor(error: String): List<String>? = when {
        Regex("Requested format is not available", RegexOption.IGNORE_CASE).containsMatchIn(error) ->
            listOf("--extractor-args", "youtube:player_client=web_safari,mweb,tv,web")
        Regex("confirm you['’]?re not a bot|Sign in to confirm", RegexOption.IGNORE_CASE).containsMatchIn(error) ->
            listOf("--extractor-args", "youtube:player_client=mweb,tv,android_vr,web_embedded")
        else -> null
    }

    fun executeWithFallback(
        args: List<String>,
        workDir: File,
        timeoutSec: Long,
        onStart: (Run) -> Unit = {},
        stillWanted: () -> Boolean = { true },
        onLine: (String) -> Unit = {},
    ): String {
        var result = execute(args, workDir, timeoutSec, onStart, onLine)
        if (result.first != 0 && stillWanted()) {
            fallbackFor(result.third)?.let { result = execute(it + args, workDir, timeoutSec, onStart, onLine) }
        }
        if (result.first != 0) throw failure(result.third)
        return result.second
    }

    private val DROPPED = Regex(
        "getaddrinfo|No address associated|Name or service not known|Network is unreachable|No route to host|" +
            "timed out|Connection (reset|aborted|refused)|RemoteDisconnected|Remote end closed|SSL:|SSLError|" +
            "EOF occurred|IncompleteRead|TransportError|Broken pipe|more expected|Did not get any data blocks|" +
            "HTTP Error (403|429|5\\d\\d)",
        RegexOption.IGNORE_CASE,
    )

    // YouTube words its bot check with a curly apostrophe, and it starts "Sign in to…".
    private val BLOCKED = Regex(
        "confirm you['’]?re not a bot|bot detection|rate-limited by YouTube|" +
            "content isn['’]?t available, try again later|HTTP Error 429|Too Many Requests",
        RegexOption.IGNORE_CASE,
    )

    private fun failure(raw: String): IOException {
        val last = raw.lineSequence().map { it.trim() }.filter { it.startsWith("ERROR") }.lastOrNull().orEmpty()
        Log.w("MediaLicker", last.ifEmpty { raw.trim().takeLast(300) }.replace(Regex("https?://\\S+"), "<url>"))
        val message = cleanError(raw)
        val blocked = BLOCKED.containsMatchIn(last)
        return if (blocked || DROPPED.containsMatchIn(last)) NetworkError(message, "HTTP Error 403" in last, blocked)
        else IOException(message)
    }

    fun cleanError(raw: String): String {
        val msg = raw.lineSequence().map { it.trim() }
            .filter { it.startsWith("ERROR") }.lastOrNull()
            ?: raw.trim().lineSequence().lastOrNull().orEmpty()
        fun has(p: String) = Regex(p, RegexOption.IGNORE_CASE).containsMatchIn(msg)
        return when {
            has("Unsupported URL|No video formats|No video") ->
                "No downloadable media found at that link, or the site is not supported."
            has("confirm you['’]?re not a bot|bot detection|rate-limited by YouTube|content isn['’]?t available, try again") ->
                "The site is blocking this connection for now (bot check). Try later, or switch between Wi-Fi and mobile data."
            has("HTTP Error 429|Too Many Requests|rate-?limit") ->
                "This site is limiting requests right now. Wait a minute and try again."
            has("Private video") -> "This video is private."
            has("Sign in|log ?in|authentication") -> "This media needs an account, so it cannot be saved."
            DROPPED.containsMatchIn(msg) ->
                "Could not reach the site. Check your internet connection."
            has("No space left") -> "Your phone is out of storage space."
            msg.isEmpty() -> "Something went wrong. Try updating yt-dlp in Settings."
            else -> msg.removePrefix("ERROR:").trim().take(300)
        }
    }

    // Links read in the last few minutes: showing them again, or downloading, needs no second lookup.
    private class Probe(val result: String, val info: File, val time: Long)

    private val probes = ConcurrentHashMap<String, Probe>()
    private const val PROBE_TTL = 60 * 60_000L // a download that fails on saved addresses looks up again

    // YouTube's default lookup solves a JavaScript puzzle that takes QuickJS about 9 s on a phone.
    // This client needs none and lists the same qualities; anything it can't read takes the default.
    private val YOUTUBE = Regex("^https?://([\\w-]+\\.)*(youtube\\.com|youtu\\.be)/", RegexOption.IGNORE_CASE)
    private val QUICK_YOUTUBE = listOf("--extractor-args", "youtube:player_client=visionos;skip=hls")

    /** The `-J` line for [url]. */
    private fun lookup(url: String, workDir: File): String {
        val args = listOf("--dump-single-json", "--skip-download", "--", url)
        fun last(out: String) = out.trim().lineSequence().last()
        if (YOUTUBE.containsMatchIn(url)) {
            // A YouTube link that turns out to be a list is only named, never read video by video.
            val args = listOf("--flat-playlist") + args
            val quick = runCatching { execute(QUICK_YOUTUBE + args, workDir, 30) }.getOrNull()
            if (quick?.first == 0) {
                val line = last(quick.second)
                // A restricted answer holds only a small combined file: no separate video streams.
                val formats = runCatching { JSONObject(line).getJSONArray("formats") }.getOrNull()
                val complete = formats != null && (0 until formats.length()).any {
                    val f = formats.getJSONObject(it)
                    f.optString("acodec") == "none" && f.optString("vcodec") !in listOf("", "none")
                }
                if (complete || JSONObject(line).optString("_type") == "playlist") return line
            }
        }
        return last(executeWithFallback(args, workDir, 90))
    }

    private fun recent(url: String) = probes[url]?.takeIf { System.currentTimeMillis() - it.time < PROBE_TTL }

    /** The saved `-J` output for [url], if it is still fresh. */
    fun infoFile(url: String): File? = recent(url)?.info?.takeIf { it.exists() }

    fun forget(url: String) {
        probes.remove(url)?.info?.delete()
    }

    fun isYouTube(url: String) = YOUTUBE.containsMatchIn(url)

    private const val PLAYLIST_LIMIT = 200

    private val playlists = ConcurrentHashMap<String, Pair<Long, String>>()

    /** The videos of a playlist, without opening each one. Opening it again within minutes is instant. */
    fun playlist(url: String, workDir: File): JSONObject {
        playlists[url]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }
            ?.let { return JSONObject(it.second) }
        val out = executeWithFallback(
            listOf("--yes-playlist", "--flat-playlist", "--playlist-end", "$PLAYLIST_LIMIT",
                "--dump-single-json", "--", url),
            workDir, 120,
        )
        val info = JSONObject(out.trim().lineSequence().last())
        val source = info.optJSONArray("entries") ?: throw IOException("No playlist was found at that link.")
        val entries = JSONArray()
        for (i in 0 until source.length()) {
            val e = source.optJSONObject(i) ?: continue
            val id = e.optString("id")
            val title = e.optString("title")
            // Removed, private and live entries cannot be saved.
            if (id.isEmpty() || title == "[Private video]" || title == "[Deleted video]") continue
            if (e.optString("live_status") in listOf("is_live", "is_upcoming")) continue
            entries.put(JSONObject().apply {
                put("url", "https://www.youtube.com/watch?v=$id")
                put("title", title.ifEmpty { id })
                put("thumbnail", "https://i.ytimg.com/vi/$id/mqdefault.jpg")
                if (!e.isNull("duration")) put("duration", e.optDouble("duration"))
            })
        }
        if (entries.length() == 0) throw IOException("That playlist has no videos that can be saved.")
        val list = JSONObject()
            .put("title", info.optString("title").ifEmpty { "Playlist" })
            .put("uploader", if (info.isNull("uploader")) "" else info.optString("uploader"))
            .put("total", maxOf(info.optInt("playlist_count"), entries.length()))
            .put("entries", entries)
        playlists[url] = System.currentTimeMillis() to list.toString()
        return list
    }

    /** `yt-dlp -J`, trimmed to the fields the quality list needs. */
    fun probe(url: String, workDir: File): JSONObject {
        recent(url)?.let { return JSONObject(it.result) }
        val line = lookup(url, workDir)
        val info = JSONObject(line)
        if (info.optBoolean("is_live")) throw IOException("Live streams are not supported.")
        if (isYouTube(url) && info.optString("_type") == "playlist") {
            throw IOException("That link is a list of videos. Paste its playlist link, or the link of one video.")
        }

        val formats = JSONArray()
        val source = info.optJSONArray("formats") ?: JSONArray()
        val keys = listOf("format_id", "ext", "vcodec", "acodec", "width", "height", "fps", "tbr", "vbr",
            "abr", "filesize", "filesize_approx", "protocol")
        for (i in 0 until source.length()) {
            val f = source.getJSONObject(i)
            formats.put(JSONObject().apply { keys.forEach { k -> if (!f.isNull(k)) put(k, f.get(k)) } })
        }
        val result = JSONObject().apply {
            listOf("title", "uploader", "duration", "thumbnail", "extractor_key", "width", "height",
                "filesize", "filesize_approx").forEach { k -> if (!info.isNull(k)) put(k, info.get(k)) }
            put("formats", formats)
        }
        val saved = File(Engine.runDir, "${UUID.randomUUID()}.info.json")
        saved.writeText(line)
        forget(url)
        probes[url] = Probe(result.toString(), saved, System.currentTimeMillis())
        return result
    }

    fun downloadArgs(
        url: String,
        type: String,
        format: String,
        quality: String,
        formatId: String?,
        outputTemplate: String,
        info: File? = null,
    ): List<String> {
        require(quality in QUALITIES) { "Unknown quality." }
        val progress = listOf(
            "--progress", "--progress-template",
            "download:ML_PROG|%(progress.status)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|" +
                "%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s",
        )
        // Saved addresses may have expired: fail fast so the fresh lookup can start.
        val source = if (info != null) {
            listOf("--retries", "1", "--fragment-retries", "1", "--socket-timeout", "10",
                "--load-info-json", info.absolutePath)
        } else listOf("--", url)
        val tail = listOf("-o", outputTemplate) + source
        return progress + when (type) {
            "thumbnail" -> listOf("--skip-download", "--write-thumbnail", "--convert-thumbnails", "jpg") + tail
            "audio" -> listOf("-f", "bestaudio/best", "-x", "--audio-format", "mp3", "--audio-quality", "0",
                "--add-metadata", "--embed-thumbnail", "--convert-thumbnails", "jpg") + tail
            else -> videoArgs(format, quality, formatId) + tail
        }
    }

    private fun videoArgs(format: String, quality: String, formatId: String?): List<String> {
        val res = if (quality == "best") "" else "[height<=$quality]"
        val selector = when (format) {
            "mp4" -> listOf(
                "bestvideo[vcodec~='^(h264|avc1?)']$res[ext=mp4]+bestaudio[acodec~='^(mp4a|aac)']",
                "bestvideo[vcodec~='^(h264|avc1?)']$res+bestaudio[ext=m4a]",
                "bestvideo[vcodec~='^(h264|avc1?)']$res+bestaudio",
                "best$res[vcodec~='^(h264|avc1?)'][ext=mp4]",
                "bestvideo$res[ext=mp4]+bestaudio[ext=m4a]",
                "bestvideo$res+bestaudio",
                "best$res[ext=mp4]",
                "best$res",
                "best",
            )
            "webm" -> listOf("bestvideo[ext=webm]$res+bestaudio[ext=webm]", "bestvideo$res+bestaudio",
                "best$res[ext=webm]", "best$res", "best")
            else -> listOf("bestvideo$res+bestaudio", "best$res", "best")
        }.joinToString("/")

        val full = if (formatId != null && FORMAT_ID.matches(formatId)) "$formatId/$selector" else selector
        val sort = when (format) {
            "mp4" -> "vcodec:h264,lang,quality,res,fps,hdr:12,acodec:aac"
            "webm" -> "vcodec:vp9,lang,quality,res,fps,acodec:opus"
            else -> "res,tbr"
        }
        val container = when (format) {
            "mp4" -> listOf("--merge-output-format", "mp4", "--remux-video", "mp4",
                "--ppa", "Merger+ffmpeg:-movflags +faststart",
                "--ppa", "VideoRemuxer+ffmpeg:-movflags +faststart")
            "webm" -> listOf("--merge-output-format", "webm", "--remux-video", "webm")
            else -> emptyList()
        }
        return listOf("-f", full, "-S", sort) + container
    }
}
