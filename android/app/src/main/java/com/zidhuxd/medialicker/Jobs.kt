package com.zidhuxd.medialicker

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Download queue (two at a time) plus the on-device history of saved files. */
object Jobs {
    private lateinit var app: Context
    private val pool = Executors.newFixedThreadPool(2)
    private val jobs = ConcurrentHashMap<String, Job>()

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
    ) {
        @Volatile var status = "queued" // queued|downloading|postprocessing|saving|completed|error|canceled
        @Volatile var percent = 0.0
        @Volatile var downloaded = 0L
        @Volatile var total = 0L
        @Volatile var speed = 0L
        @Volatile var error: String? = null
        @Volatile var run: YtDlp.Run? = null
        val created = System.currentTimeMillis()

        val active get() = status in setOf("queued", "downloading", "postprocessing", "saving")

        fun json(): JSONObject = JSONObject()
            .put("id", id).put("url", url).put("type", type).put("label", label)
            .put("title", title).put("thumbnail", thumbnail).put("status", status)
            .put("percent", percent).put("downloaded", downloaded).put("total", total)
            .put("speed", speed).put("error", error ?: JSONObject.NULL).put("created", created)
    }

    fun init(context: Context) {
        app = context.applicationContext
        // Anything left over belongs to a process that no longer exists.
        workRoot().deleteRecursively()
    }

    private fun workRoot() = File(app.cacheDir, "jobs")

    fun activeCount() = jobs.values.count { it.active }

    fun summary(): Pair<String, Int> {
        val active = jobs.values.filter { it.active }
        val one = active.singleOrNull()
        return if (one != null) one.title to one.percent.toInt()
        else "${active.size} downloads" to (active.map { it.percent }.average().takeIf { !it.isNaN() } ?: 0.0).toInt()
    }

    fun list(): JSONArray = JSONArray().also { arr ->
        jobs.values.sortedByDescending { it.created }.forEach { arr.put(it.json()) }
    }

    fun create(body: JSONObject): Job {
        if (!Engine.isReady()) throw IOException("Finish the setup first.")
        val url = body.getString("url")
        requireWebUrl(url)
        val job = Job(
            id = UUID.randomUUID().toString(),
            url = url,
            type = body.optString("downloadType", "video"),
            format = body.optString("format", "mp4"),
            quality = body.optString("quality", "best"),
            formatId = body.optString("formatId").ifEmpty { null }?.takeIf { it != "null" },
            label = body.optString("label").take(60),
            title = body.optString("title").take(200).ifEmpty { "Media" },
            thumbnail = body.optString("thumbnail").takeIf { it.startsWith("https://") }.orEmpty(),
            folder = cleanName(body.optString("folder")).trim('.', ' ').take(60),
        )
        jobs[job.id] = job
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
                ) { line -> progress(job, line) }
            }
            var info = YtDlp.infoFile(job.url)
            if (info == null && job.type != "thumbnail" && YtDlp.isYouTube(job.url)) {
                // Playlist items arrive unread: the quick lookup saves the slow one inside the download.
                runCatching { YtDlp.probe(job.url, dir) }
                info = YtDlp.infoFile(job.url)
                if (job.status == "canceled") return
            }
            try {
                run(info)
            } catch (e: IOException) {
                if (info == null || job.status == "canceled") throw e
                // The addresses found earlier may have expired: look the link up again.
                YtDlp.forget(job.url)
                dir.deleteRecursively()
                run(null)
            }
            if (job.status == "canceled") return

            job.status = "saving"
            val file = pickOutput(dir, job.type)
            save(job, file)
            job.percent = 100.0
            job.status = "completed"
        } catch (e: Exception) {
            if (job.status != "canceled") {
                job.status = "error"
                job.error = e.message ?: "Download failed."
            }
        } finally {
            job.speed = 0
            dir.deleteRecursively()
        }
    }

    private fun progress(job: Job, line: String) {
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

    /** Copies the finished file into the public Download/Media Licker folder. */
    private fun save(job: Job, file: File) {
        val ext = file.extension.lowercase()
        val mime = mimeOf(ext)
        val name = cleanName(job.title).take(96).ifEmpty { "media" } + ".$ext"
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, listOfNotNull(Environment.DIRECTORY_DOWNLOADS, "Media Licker", job.folder.ifEmpty { null }).joinToString("/"))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the file in Downloads.")
        try {
            resolver.openOutputStream(uri).use { out ->
                file.inputStream().use { it.copyTo(out ?: throw IOException("Could not write the file.")) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        addHistory(
            JSONObject()
                .put("id", job.id).put("title", job.title).put("label", job.label).put("type", job.type)
                .put("thumbnail", job.thumbnail).put("uri", uri.toString()).put("mime", mime)
                .put("size", file.length()).put("time", System.currentTimeMillis()),
        )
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

    /** Removes the entry from the list; the file in Downloads stays. */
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
