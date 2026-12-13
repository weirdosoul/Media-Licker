package com.zidhuxd.medialicker

import android.view.textclassifier.TextClassifier
import android.os.Build
import android.content.ClipDescription
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The app's own server. It listens on 127.0.0.1 only, serves the interface from assets and
 * answers its API calls. Every API request must carry the per-launch token, so other apps on
 * the phone cannot drive it.
 */
class LocalServer(private val context: Context) {
    private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    val port get() = socket.localPort
    val origin get() = "http://127.0.0.1:$port"
    val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** A link handed to us by another app's Share menu, waiting for the page to collect it. */
    val sharedLink = AtomicReference<String?>(null)
    /** Set when the app is opened from a download notification: the page goes to Files. */
    val openFiles = AtomicBoolean(false)
    /** Set while the main screen is there to show the system folder picker. */
    @Volatile var pickFolder: (() -> Unit)? = null

    /**
     * A link on the clipboard that hasn't been offered yet, or null. Android only lets the app in
     * front read it, and tells the user when we do, so each copy is read once at most.
     */
    @Synchronized
    private fun copiedLink(): String? {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val about = clipboard.primaryClipDescription ?: return null
        if (!about.hasMimeType("text/*")) return null
        // Android 12+ can say that a copy holds no link without us reading it.
        if (Build.VERSION.SDK_INT >= 31 && about.classificationStatus == ClipDescription.CLASSIFICATION_COMPLETE &&
            about.getConfidenceScore(TextClassifier.TYPE_URL) == 0f) return null
        val seen = context.getSharedPreferences("app", Context.MODE_PRIVATE)
        if (seen.getLong("offeredClip", -1) == about.timestamp) return null
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context) ?: return null
        seen.edit().putLong("offeredClip", about.timestamp).apply()
        return Regex("https?://\\S+").find(text.take(4000))?.value
    }

    fun start() {
        thread(name = "local-server", isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: continue
                pool.execute { runCatching { client.use { serve(it) } } }
            }
        }
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private fun serve(client: Socket) {
        client.soTimeout = 15_000
        val input = BufferedInputStream(client.getInputStream())
        val request = read(input) ?: return
        // Rejects DNS-rebinding and anything not addressed to us.
        if (request.headers["host"] != "127.0.0.1:$port") return respond(client, 403, "text/plain", "Forbidden")

        if (!request.path.startsWith("/api/")) return asset(client, request)
        if (request.headers["x-ml-token"] != token) return json(client, 401, error("Unauthorized."))

        try {
            val body = if (request.body.isBlank()) JSONObject() else JSONObject(request.body)
            json(client, 200, route(request.method, request.path, body).put("ok", true))
        } catch (e: Exception) {
            json(client, 400, error(e.message ?: "Request failed."))
        }
    }

    private fun error(message: String) = JSONObject().put("ok", false).put("error", message)

    private fun route(method: String, path: String, body: JSONObject): JSONObject {
        val parts = path.removePrefix("/api/").split("/")
        val id = parts.getOrNull(1).orEmpty()
        return when ("$method ${parts[0]}" + (parts.getOrNull(2)?.let { "/$it" } ?: "")) {
            "GET setup" -> Engine.status().put("freeBytes", StatFs(context.filesDir.path).availableBytes)
                .put("appVersion", Updates.appVersion(context))
            "GET updates" -> Updates.check(context)
            "POST preview" -> {
                val url = body.getString("url")
                Jobs.requireWebUrl(url)
                JSONObject().put("preview", Preview.of(url))
            }
            "POST setup" -> {
                check(Jobs.activeCount() == 0) { "Wait for your downloads to finish, then update." }
                Engine.install(updateOnly = body.optBoolean("update"))
                Engine.status()
            }
            "POST probe" -> {
                if (!Engine.isReady()) throw IllegalStateException("Finish the setup first.")
                val url = body.getString("url")
                Jobs.requireWebUrl(url)
                val dir = File(context.cacheDir, "probe-${UUID.randomUUID()}")
                try {
                    JSONObject().put("info", YtDlp.probe(url, dir))
                } finally {
                    dir.deleteRecursively()
                }
            }
            "POST playlist" -> {
                if (!Engine.isReady()) throw IllegalStateException("Finish the setup first.")
                val url = body.getString("url")
                Jobs.requireWebUrl(url)
                val dir = File(context.cacheDir, "probe-${UUID.randomUUID()}")
                try {
                    JSONObject().put("playlist", YtDlp.playlist(url, dir))
                } finally {
                    dir.deleteRecursively()
                }
            }
            "POST plan" -> {
                val urls = body.getJSONArray("urls")
                val label = body.getString("label")
                JSONObject()
                    .put("have", JSONArray((0 until urls.length()).map { Jobs.alreadySaved(urls.getString(it), label) }))
                    .put("rate", Jobs.bytesPerSecond(label)).put("free", Jobs.freeBytes())
            }
            "GET folder" -> folder()
            "POST folder" -> {
                (pickFolder ?: throw IllegalStateException("Open the app to choose a folder.")).invoke()
                folder()
            }
            "GET parallel" -> JSONObject().put("count", Jobs.parallel())
            "POST parallel" -> {
                Jobs.setParallel(body.getInt("count"))
                JSONObject().put("count", Jobs.parallel())
            }
            "GET jobs" -> JSONObject().put("jobs", Jobs.list())
            "POST jobs" -> JSONObject().put("job", Jobs.create(body).json())
            "POST jobs/cancel" -> JSONObject().also { if (id == "all") Jobs.cancelAll() else Jobs.cancel(id) }
            "GET history" -> JSONObject().put("items", Jobs.history())
            "POST history/open" -> openFile(id, share = false)
            "POST history/share" -> openFile(id, share = true)
            "POST history/delete" -> JSONObject().also { Jobs.delete(id) }
            "POST history/play" -> {
                if (Jobs.saved(id) == null) throw IllegalStateException("That file was moved or deleted.")
                val queue = body.optJSONArray("queue") ?: JSONArray()
                launch(
                    Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_ID, id)
                        .putStringArrayListExtra(PlayerActivity.EXTRA_QUEUE, ArrayList((0 until queue.length()).map { queue.getString(it) })),
                )
                JSONObject()
            }
            "GET shared" -> JSONObject().put("url", sharedLink.getAndSet(null) ?: JSONObject.NULL)
                .put("files", openFiles.getAndSet(false))
            "GET clipboard" -> {
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)
                JSONObject().put("text", text?.toString().orEmpty().take(4000))
            }
            "GET copied" -> JSONObject().put("url", copiedLink() ?: JSONObject.NULL)
            "POST open-url" -> {
                val url = body.getString("url")
                Jobs.requireWebUrl(url)
                launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                JSONObject()
            }
            "POST share-app" -> {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(
                    Intent.EXTRA_TEXT,
                    "Media Licker: save videos and MP3s right on your phone. No ads, no login.\n" +
                        "https://github.com/zidhuxdev/Media-Licker",
                )
                launch(Intent.createChooser(send, "Share Media Licker"))
                JSONObject()
            }
            else -> throw IllegalArgumentException("Unknown request.")
        }
    }

    private fun folder() = JSONObject().put("name", Folder.label(context))

    private fun openFile(id: String, share: Boolean): JSONObject {
        val (uri, mime) = Jobs.saved(id) ?: throw IllegalStateException("That file was moved or deleted.")
        val intent = if (share) {
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            send.clipData = ClipData.newUri(context.contentResolver, "Media Licker file", uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Intent.createChooser(send, "Share file")
        } else {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        launch(intent)
        return JSONObject()
    }

    private fun launch(intent: Intent) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            throw IllegalStateException("No app on this phone can open that.")
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun read(input: InputStream): Request? {
        val first = readLine(input)?.split(" ") ?: return null
        if (first.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            if (headers.size > 64) return null
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > 64 * 1024) return null
        val body = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(body, off, length - off)
            if (n < 0) return null
            off += n
        }
        return Request(first[0], first[1].substringBefore('?'), headers, body.decodeToString())
    }

    private fun asset(client: Socket, request: Request) {
        if (request.method != "GET") return respond(client, 405, "text/plain", "Method not allowed")
        val name = request.path.trimStart('/').ifEmpty { "index.html" }
        if (name.contains("..")) return respond(client, 404, "text/plain", "Not found")
        val bytes = runCatching { context.assets.open("web/$name").use { it.readBytes() } }.getOrNull()
            ?: return respond(client, 404, "text/plain", "Not found")
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "svg" -> "image/svg+xml"
            "woff2" -> "font/woff2"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
        respond(client, 200, type, bytes)
    }

    private fun json(client: Socket, status: Int, payload: JSONObject) =
        respond(client, status, "application/json; charset=utf-8", payload.toString())

    private fun respond(client: Socket, status: Int, type: String, body: String) =
        respond(client, status, type, body.toByteArray())

    private fun respond(client: Socket, status: Int, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n" +
            "Content-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray())
            write(body)
            flush()
        }
    }
}
