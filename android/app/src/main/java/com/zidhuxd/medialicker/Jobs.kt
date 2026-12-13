package com.zidhuxd.medialicker

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor

/** Download queue (as many at a time as Settings says) plus the on-device history of saved files. */
object Jobs {
    private const val STILL_BLOCKED = "ERROR: confirm you're not a bot"
    private val VIDEO_ID = Regex("(?:youtu\\.be/|[?&]v=|/shorts/|/live/)([\\w-]{11})")
    private lateinit var app: Context
    const val MAX_PARALLEL = 5
    private const val DEFAULT_PARALLEL = 2
    private val pool = Executors.newFixedThreadPool(DEFAULT_PARALLEL) as ThreadPoolExecutor
    private val jobs = ConcurrentHashMap<String, Job>()
    /** Everything queued since the app was last idle, for the progress notification and its summary. */
    private val batch = mutableListOf<Job>()

    // YouTube turns a busy connection away for a while. The whole queue waits then, because
    // asking again with each remaining video only makes the block longer.
    private val HOLD_MINUTES = intArrayOf(2, 5, 10, 20, 30)
    @Volatile private var holdUntil = 0L
    @Volatile private var holds = 0

    class Progress(val title: String, val text: String, val percent: Int)

    class Job(
        val id: String,
        val url: String,
        val type: String,
        val format: String,
        val quality: String,
        val formatId: String?,
        val label: String,
        @Volatile var title: String,
        val thumbnail: String,
        val folder: String,
        /** Started from the share popup, so its end is announced with a notification. */
        val notify: Boolean,
        /** Seconds, when only a part is wanted. No end means up to the end. */
        val clipStart: Int?,
        val clipEnd: Int?,
    ) {
        @Volatile var untitled = false
        @Volatile var status = "queued" // queued|downloading|retrying|postprocessing|saving|completed|error|canceled
        @Volatile var percent = 0.0
        @Volatile var downloaded = 0L
        @Volatile var total = 0L
        @Volatile var speed = 0L
        @Volatile var error: String? = null
        @Volatile var run: YtDlp.Run? = null
        /** Waiting for YouTube to let this connection through again. */
        @Volatile var limited = false
        val created = System.currentTimeMillis()

        val clipped get() = clipStart != null

        val active get() = status in setOf("queued", "downloading", "retrying", "postprocessing", "saving")

        fun json(): JSONObject = JSONObject()
            .put("id", id).put("url", url).put("type", type).put("label", label)
            .put("title", title).put("thumbnail", thumbnail).put("status", status)
            .put("percent", percent).put("downloaded", downloaded).put("total", total)
            .put("speed", speed).put("error", error ?: JSONObject.NULL).put("created", created)
            .put("limited", limited && status == "retrying")
    }

    fun init(context: Context) {
        app = context.applicationContext
        resize(parallel())
        // Anything left over belongs to a process that no longer exists.
        workRoot().deleteRecursively()
    }

    private fun settings() = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun parallel() = settings().getInt("parallel", DEFAULT_PARALLEL).coerceIn(1, MAX_PARALLEL)

    fun setParallel(count: Int) {
        val n = count.coerceIn(1, MAX_PARALLEL)
        settings().edit().putInt("parallel", n).apply()
        resize(n)
    }

    // More start at once; with fewer, the running ones finish before the limit takes hold.
    @Synchronized
    private fun resize(n: Int) {
        if (n > pool.maximumPoolSize) {
            pool.maximumPoolSize = n
            pool.corePoolSize = n
        } else {
            pool.corePoolSize = n
            pool.maximumPoolSize = n
        }
    }

    private fun workRoot() = File(app.cacheDir, "jobs")

    fun activeCount() = jobs.values.count { it.active }

    fun cancelAll() {
        synchronized(batch) { batch.clear() } // nothing to announce after this
        jobs.values.filter { it.active }.forEach { cancel(it.id) }
    }

    /** True while nothing is moving because the connection dropped. */
    fun stalled(): Boolean {
        val active = jobs.values.filter { it.active }
        return active.any { it.status == "retrying" } && active.all { it.status in setOf("retrying", "queued") }
    }

    /** The bar follows the file being downloaded now; the title says how far through the queue it is. */
    fun progress(): Progress {
        val all = synchronized(batch) { batch.filter { it.status != "canceled" } }
        val active = all.filter { it.active }
        val now = active.firstOrNull { it.status != "queued" } ?: active.firstOrNull()
            ?: return Progress("Media Licker", "Finishing…", 0)
        val percent = now.percent.toInt()
        val speed = if (now.speed > 0) " · %.1f MB/s".format(now.speed / 1048576.0) else ""
        val title = if (all.size == 1) now.title else "Downloading ${all.size - active.size + 1} of ${all.size}"
        val minutes = (holdUntil - System.currentTimeMillis() + 59_999) / 60_000
        val text = when {
            stalled() && minutes > 0 && active.any { it.limited } -> "YouTube asked to slow down. Retrying in $minutes min"
            stalled() -> "Waiting for the connection…"
            all.size == 1 -> "$percent%$speed"
            else -> "$percent%$speed · ${now.title}"
        }
        return Progress(title, text, percent)
    }

    /** Announces the end of a queue of two or more, once nothing in it is left to do. */
    private fun settle() {
        val ended = synchronized(batch) {
            if (batch.isEmpty() || batch.any { it.active }) return
            batch.filter { it.status != "canceled" }.also { batch.clear() }
        }
        if (ended.size > 1) {
            DownloadService.allFinished(app, ended.count { it.status == "completed" }, ended.count { it.status == "error" })
        }
    }

    /** A queue of several is announced once, by settle(). */
    private fun alone() = synchronized(batch) { batch.size <= 1 }

    fun list(): JSONArray = JSONArray().also { arr ->
        jobs.values.sortedByDescending { it.created }.forEach { arr.put(it.json()) }
    }

    fun create(body: JSONObject): Job {
        if (!Engine.isReady()) throw IOException("Finish the setup first.")
        val url = body.getString("url")
        requireWebUrl(url)
        val type = body.optString("downloadType", "video")
        val clipStart = if (body.has("clipStart") && type != "thumbnail") body.getInt("clipStart").coerceAtLeast(0) else null
        val clipEnd = if (clipStart != null && body.has("clipEnd")) body.getInt("clipEnd") else null
        if (clipStart != null && clipEnd != null && clipEnd <= clipStart) throw IOException("The clip must end after it starts.")
        val range = clipStart?.let { " · ${Clip.show(it)}–${clipEnd?.let(Clip::show) ?: "end"}" }.orEmpty()
        val job = Job(
            id = UUID.randomUUID().toString(),
            url = url,
            type = type,
            format = body.optString("format", "mp4"),
            quality = body.optString("quality", "best"),
            formatId = body.optString("formatId").ifEmpty { null }?.takeIf { it != "null" },
            label = body.optString("label").take(60) + range,
            title = body.optString("title").take(200).ifEmpty { "Media" },
            thumbnail = body.optString("thumbnail").takeIf { it.startsWith("https://") }.orEmpty(),
            folder = cleanName(body.optString("folder")).trim('.', ' ').take(60),
            notify = body.optBoolean("notify"),
            clipStart = clipStart,
            clipEnd = clipEnd,
        )
        job.untitled = body.optString("title").isBlank()
        synchronized(batch) {
            if (batch.none { it.active }) {
                batch.clear()
                holds = 0
                holdUntil = 0
            }
            batch.add(job)
            jobs[job.id] = job
        }
        DownloadService.start(app)
        pool.execute { process(job) }
        return job
    }

    fun cancel(id: String) {
        val job = jobs[id] ?: return
        if (job.active) {
            job.status = "canceled"
            job.run?.kill()
        }
    }

    private fun process(job: Job) {
        val dir = File(workRoot(), job.id)
        try {
            if (job.status == "canceled") return
            var failures = 0
            var reached = 0L
            val youtube = YtDlp.isYouTube(job.url)
            while (true) {
                if (youtube) {
                    if (!waitOutHold(job)) return
                    // Still blocked after every wait: fail the rest without asking again.
                    if (holds > HOLD_MINUTES.size) throw IOException(YtDlp.cleanError(STILL_BLOCKED))
                }
                // With no connection at all, say so at once instead of letting yt-dlp time out.
                if (!online() && !pause(job, 0)) return
                try {
                    fetch(job, dir)
                    if (youtube) holds = 0
                    break
                } catch (e: NetworkError) {
                    if (job.status == "canceled") return
                    if (e.blocked && youtube) {
                        YtDlp.forget(job.url)
                        if (!hold()) throw e
                        continue
                    }
                    // What is already here is kept and resumed. Getting further starts the count again.
                    val have = dir.walk().filter { it.isFile }.sumOf { it.length() }
                    failures = if (have > reached) 1 else failures + 1
                    reached = maxOf(reached, have)
                    if (failures > 8) throw e
                    if (e.expired) YtDlp.forget(job.url)
                    if (!pause(job, minOf(60, 3 shl (failures - 1)))) return
                }
            }
            if (job.status == "canceled") return

            var output = pickOutput(dir, job.type)
            if (job.clipped) output = cut(job, output)
            if (job.status == "canceled") return
            job.status = "saving"
            val saved = save(job, output)
            job.percent = 100.0
            job.status = "completed"
            if (job.notify && alone()) DownloadService.finished(app, job, saved)
        } catch (e: Exception) {
            if (job.status != "canceled") {
                job.status = "error"
                job.error = e.message ?: "Download failed."
                if (job.notify && alone()) DownloadService.finished(app, job, null)
            }
        } finally {
            job.speed = 0
            dir.deleteRecursively()
            settle()
        }
    }

    private fun fetch(job: Job, dir: File) {
        job.status = "downloading"
        fun run(info: File?) {
            val args = YtDlp.downloadArgs(
                job.url, job.type, job.format, job.quality, job.formatId,
                "${dir.absolutePath}/%(title).80s-%(id)s.%(ext)s", info,
            )
            YtDlp.executeWithFallback(
                args, dir, 3 * 60 * 60,
                onStart = { job.run = it; if (job.status == "canceled") it.kill() },
                stillWanted = { job.status != "canceled" },
            ) { line -> track(job, line) }
        }
        var info = YtDlp.infoFile(job.url)
        if (info == null && job.type != "thumbnail" && (job.untitled || YtDlp.isYouTube(job.url))) {
            // Playlist and shared links arrive unread: the quick lookup saves the slow one inside the download.
            try {
                val title = YtDlp.probe(job.url, dir).optString("title")
                if (job.untitled && title.isNotEmpty()) {
                    job.title = title.take(200)
                    job.untitled = false
                }
            } catch (e: NetworkError) {
                throw e
            } catch (e: Exception) {
                // the download below reports what is wrong
            }
            info = YtDlp.infoFile(job.url)
            if (job.status == "canceled") return
        }
        try {
            run(info)
        } catch (e: IOException) {
            if (info == null || job.status == "canceled" || e is NetworkError) throw e
            // The addresses found earlier may have expired: look the link up again.
            YtDlp.forget(job.url)
            dir.deleteRecursively()
            run(null)
        }
    }

    /** Starts (or joins) a wait; false once the longest one has not helped. */
    @Synchronized
    private fun hold(): Boolean {
        val now = System.currentTimeMillis()
        if (now < holdUntil) return true
        if (holds >= HOLD_MINUTES.size) {
            holds = HOLD_MINUTES.size + 1
            return false
        }
        holdUntil = now + HOLD_MINUTES[holds++] * 60_000L
        return true
    }

    /** False if the job was cancelled while waiting. */
    private fun waitOutHold(job: Job): Boolean {
        if (job.status == "canceled") return false
        if (System.currentTimeMillis() >= holdUntil) return true
        job.status = "retrying"
        job.limited = true
        job.speed = 0
        while (job.status == "retrying" && System.currentTimeMillis() < holdUntil) Thread.sleep(500)
        job.limited = false
        return job.status == "retrying"
    }

    /** Waits out a dropped connection; false if the job was cancelled meanwhile. */
    private fun pause(job: Job, seconds: Int): Boolean {
        job.status = "retrying"
        job.speed = 0
        val start = System.currentTimeMillis()
        while (job.status == "retrying") {
            val waited = System.currentTimeMillis() - start
            if ((waited >= seconds * 1000L && online()) || waited > 30 * 60_000L) return true
            Thread.sleep(500)
        }
        return false
    }

    private fun online(): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = manager.getNetworkCapabilities(manager.activeNetwork ?: return false)
        return network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun track(job: Job, line: String) {
        if (job.status == "canceled") return
        if (line.startsWith("ML_PROG|")) {
            val p = line.split("|")
            fun num(i: Int) = p.getOrNull(i)?.toDoubleOrNull()?.toLong()
            job.downloaded = num(2) ?: job.downloaded
            job.total = num(3) ?: num(4) ?: job.total
            job.speed = num(5) ?: 0
            job.status = "downloading"
            if (job.total > 0) job.percent = (job.downloaded * 100.0 / job.total).coerceIn(0.0, 100.0)
        } else if (Regex("^\\[(Merger|ExtractAudio|VideoRemuxer|EmbedThumbnail|Metadata|ThumbnailsConvertor)]")
                .containsMatchIn(line)) {
            job.status = "postprocessing"
            job.speed = 0
            job.percent = 99.0
        }
    }

    private fun pickOutput(dir: File, type: String): File {
        val files = dir.listFiles().orEmpty()
            .filter { it.isFile && it.length() > 0 && !it.name.startsWith(".") && it.extension !in setOf("part", "ytdl") }
        val images = setOf("jpg", "jpeg", "png", "webp")
        val pool = if (type == "thumbnail") files.filter { it.extension.lowercase() in images }
        else files.filter { it.extension.lowercase() !in images + setOf("vtt", "srt") }
        return pool.maxByOrNull { it.length() } ?: throw IOException("yt-dlp produced no output file.")
    }

    /**
     * Keeps only the asked-for part. The streams are copied, not re-encoded, so it takes seconds;
     * a video cut starts on the nearest key frame before the time typed.
     */
    private fun cut(job: Job, file: File): File {
        job.status = "postprocessing"
        job.speed = 0
        job.percent = 99.0
        val start = job.clipStart ?: 0
        val out = File(file.parentFile, "clip.${file.extension}")
        val length = job.clipEnd?.let { listOf("-t", "${it - start}") }.orEmpty()
        val args = listOf("-y", "-nostdin", "-loglevel", "error", "-ss", "$start", "-i", file.absolutePath) + length +
            listOf("-map", "0", "-c", "copy", "-avoid_negative_ts", "make_zero") +
            (if (file.extension.lowercase() == "mp4") listOf("-movflags", "+faststart") else emptyList()) +
            out.absolutePath
        val process = Engine.ffmpeg(args).redirectErrorStream(true).start()
        job.run = YtDlp.Run(process, File(file.parentFile, "cut.pid"))
        if (job.status == "canceled") process.destroyForcibly()
        val said = process.inputStream.bufferedReader().readText()
        if (process.waitFor() != 0 || out.length() == 0L) {
            Log.w("MediaLicker", "cut: " + said.takeLast(300))
            throw IOException("Could not cut that part out of the video.")
        }
        return out
    }

    private fun mimeOf(ext: String) = when (ext) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    private fun cleanName(text: String) = text.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]+"), "_")
        .replace(Regex("\\s+"), " ").trim()

    /** Copies the finished file into the chosen folder, or Download/Licker if that one fails. */
    private fun save(job: Job, file: File): Pair<Uri, String> {
        val ext = file.extension.lowercase()
        val mime = mimeOf(ext)
        // A clip says which part it is, so it never passes for the whole thing.
        val part = if (job.clipped) " clip ${Clip.show(job.clipStart!!)}-${job.clipEnd?.let(Clip::show) ?: "end"}".replace(':', '.') else ""
        val name = cleanName(job.title).take(96).ifEmpty { "media" } + part + ".$ext"
        val uri = Folder.tree(app)?.let { tree ->
            // A folder that has gone, or a card pulled out, must not lose a finished download.
            runCatching { saveToFolder(tree, job.folder, name, mime, file) }.getOrNull()
        } ?: saveToDownloads(job.folder, name, mime, file)
        addHistory(
            JSONObject()
                .put("id", job.id).put("title", job.title).put("label", job.label).put("type", job.type)
                .put("thumbnail", job.thumbnail).put("uri", uri.toString()).put("mime", mime)
                .put("size", file.length()).put("time", System.currentTimeMillis()),
        )
        if (!job.clipped && job.type != "thumbnail") {
            have().edit().putString(haveKey(job.url, job.label), uri.toString()).apply()
        }
        return uri to mime
    }

    /* What has been saved, kept apart from the Files list: removing an entry there keeps the file. */
    private fun have() = app.getSharedPreferences("have", Context.MODE_PRIVATE)

    private fun haveKey(url: String, label: String): String {
        val video = if (YtDlp.isYouTube(url)) VIDEO_ID.find(url)?.groupValues?.get(1) else null
        return (video ?: url) + "|" + label.substringBefore(' ')
    }

    /** True while the file saved for this link at this quality is still there. */
    fun alreadySaved(url: String, label: String): Boolean {
        val uri = have().getString(haveKey(url, label), null) ?: return false
        return runCatching { app.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } }.getOrNull() == true
    }

    /** A rough size for video not yet looked up, a little on the generous side. */
    fun bytesPerSecond(label: String) = when (label.substringBefore(' ')) {
        "2160p" -> 2_200_000L
        "1440p" -> 1_100_000L
        "720p" -> 160_000L
        "480p" -> 90_000L
        "360p" -> 60_000L
        "MP3" -> 31_000L
        else -> 300_000L
    }

    fun freeBytes() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    /** False when a download of [bytes] would leave the phone with next to nothing. */
    fun fits(bytes: Long, free: Long = freeBytes()) = bytes <= free - 200_000_000L

    private fun write(uri: Uri, file: File) {
        app.contentResolver.openOutputStream(uri).use { out ->
            file.inputStream().use { it.copyTo(out ?: throw IOException("Could not write the file.")) }
        }
    }

    private fun saveToFolder(tree: Uri, subfolder: String, name: String, mime: String, file: File): Uri {
        val uri = Folder.create(app, tree, subfolder, name, mime)
        try {
            write(uri, file)
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
            throw e
        }
        return uri
    }

    private fun saveToDownloads(subfolder: String, name: String, mime: String, file: File): Uri {
        val resolver = app.contentResolver
        val path = listOfNotNull(Environment.DIRECTORY_DOWNLOADS, Folder.DEFAULT, subfolder.ifEmpty { null })
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path.joinToString("/"))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the file in Downloads.")
        try {
            write(uri, file)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun prefs() = app.getSharedPreferences("history", Context.MODE_PRIVATE)

    @Synchronized
    fun history(): JSONArray = JSONArray(prefs().getString("items", "[]"))

    @Synchronized
    private fun addHistory(item: JSONObject) {
        val old = history()
        val next = JSONArray().put(item)
        for (i in 0 until minOf(old.length(), 199)) next.put(old.getJSONObject(i))
        prefs().edit().putString("items", next.toString()).apply()
    }

    private fun find(id: String): JSONObject? {
        val all = history()
        return (0 until all.length()).map { all.getJSONObject(it) }.firstOrNull { it.getString("id") == id }
    }

    /** The saved file, or null if it was deleted outside the app. */
    fun saved(id: String): Pair<Uri, String>? {
        val item = find(id) ?: return null
        val uri = Uri.parse(item.getString("uri"))
        val exists = runCatching { app.contentResolver.openFileDescriptor(uri, "r")?.use { true } }.getOrNull()
        return if (exists == true) uri to item.getString("mime") else null
    }

    /** Deletes the file itself, then its entry. A file already gone only loses the entry. */
    fun delete(id: String) {
        val item = find(id) ?: return
        val uri = Uri.parse(item.getString("uri"))
        val gone = runCatching {
            if (DocumentsContract.isDocumentUri(app, uri)) DocumentsContract.deleteDocument(app.contentResolver, uri)
            else app.contentResolver.delete(uri, null, null) > 0
        }.getOrDefault(false)
        if (!gone && saved(id) != null) {
            throw IOException("Android did not allow deleting that file. Delete it in your Files app.")
        }
        forget(id)
    }

    fun title(id: String): String = find(id)?.optString("title").orEmpty()

    /** Removes the entry from the list; the file stays. */
    @Synchronized
    fun forget(id: String) {
        val old = history()
        val next = JSONArray()
        for (i in 0 until old.length()) {
            val item = old.getJSONObject(i)
            if (item.getString("id") != id) next.put(item)
        }
        prefs().edit().putString("items", next.toString()).apply()
        jobs.remove(id)
    }

    fun requireWebUrl(url: String) {
        val uri = Uri.parse(url)
        val ok = uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
        if (!ok) throw IOException("Please enter a valid http:// or https:// media link.")
    }
}
