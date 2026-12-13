package com.zidhuxd.medialicker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max

/**
 * "Share → Licker" from another app: a small sheet over that app to pick a quality. The
 * download then runs in the background with a notification, and the app never has to open.
 */
class ShareActivity : Activity() {
    private lateinit var url: String
    private lateinit var sheet: LinearLayout
    private lateinit var picture: ImageView
    private lateinit var heading: TextView
    private lateinit var loading: View
    private lateinit var options: LinearLayout
    private val cells = mutableListOf<Pair<View, Choice>>()
    private var chosen: Choice? = null
    private var download: TextView? = null
    private var title = ""
    private var thumbnail = ""
    private var duration = 0
    private var scrollShare = 0.42f
    private var scroll: ScrollView? = null
    private var clipStart: EditText? = null
    private var clipEnd: EditText? = null

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Share menus often send "Title https://…": keep only the link.
        val link = intent.getStringExtra(Intent.EXTRA_TEXT)?.let { Regex("https?://\\S+").find(it)?.value }
        // Without the engine there is nothing to download with yet: the app explains the setup.
        if (link == null || !Engine.isReady()) return openApp(link)
        url = link

        val uri = Uri.parse(url)
        val youtube = YtDlp.isYouTube(url)
        val list = if (youtube) uri.getQueryParameter("list")?.takeUnless { Regex("^(RD|WL|LL)").containsMatchIn(it) } else null
        val onlyList = list != null && uri.path == "/playlist"
        sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the sheet must not close it
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1A18"))
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        sheet.addView(View(this).apply { background = pill(Color.parseColor("#44433E")) },
            LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14) })

        // The same mark and two-tone name as at the top of the app.
        val brand = LinearLayout(this).apply { gravity = Gravity.CENTER }
        brand.addView(ImageView(this).apply { setImageResource(R.drawable.logo_mark) }, LinearLayout.LayoutParams(dp(34), dp(24)))
        val name = SpannableString("Media Licker")
        name.setSpan(ForegroundColorSpan(Color.parseColor("#7F93FF")), 6, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        brand.addView(text("", 18f, "#F5F3EC", bold = true).apply { text = name },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        sheet.addView(brand, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        picture = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { setColor(Color.parseColor("#262623")); cornerRadius = dp(12).toFloat() }
            clipToOutline = true
        }
        heading = text("Reading the title…", 15f, "#F5F3EC", bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        loading = Loading(this)
        val frame = FrameLayout(this)
        frame.addView(picture, FrameLayout.LayoutParams(-1, -1))
        frame.addView(loading, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        top.addView(frame, LinearLayout.LayoutParams(dp(96), dp(56)))
        top.addView(heading, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        sheet.addView(top)

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sheet.addView(content)
        if (list == null || !onlyList) {
            options = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            content.addView(scrolling(options), row(16))
            waiting()
            download = button("Download", primary = true) { chosen?.let { ask(it) } }.apply { alpha = 0.45f }
            content.addView(clipSection(), row(10))
            content.addView(download, row(10))
            content.addView(
                button(if (list != null) "Download the whole playlist" else "Open in Media Licker", primary = false) {
                    if (list != null) showPlaylist(list) else openApp(url)
                },
                row(8),
            )
        }

        val scrim = FrameLayout(this).apply { setOnClickListener { close() } }
        scrim.addView(sheet, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        scrim.setOnApplyWindowInsetsListener { _, insets ->
            var keyboard = 0
            val bottom = if (Build.VERSION.SDK_INT >= 30) {
                keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
                max(keyboard, insets.getInsets(WindowInsets.Type.systemBars()).bottom)
            } else @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            // With the keyboard up there is less room, so the resolutions give way.
            scrollShare = if (keyboard > 0) 0.14f else 0.42f
            scroll?.requestLayout()
            sheet.setPadding(dp(20), dp(12), dp(20), dp(20) + bottom)
            insets
        }
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(scrim)

        sheet.translationY = dp(420).toFloat()
        sheet.animate().translationY(0f).setDuration(260).setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f)).start()
        YtDlp.warm()
        if (list != null && onlyList) showPlaylist(list) else {
            describe()
            lookUp(youtube)
        }
    }

    private lateinit var content: LinearLayout

    /** Many choices scroll inside the sheet; the buttons stay on screen. */
    private fun scrolling(inside: View): ScrollView {
        val view = object : ScrollView(this) {
            override fun onMeasure(width: Int, height: Int) = super.onMeasure(
                width, MeasureSpec.makeMeasureSpec((resources.displayMetrics.heightPixels * scrollShare).toInt(), MeasureSpec.AT_MOST),
            )
        }
        view.isVerticalScrollBarEnabled = false
        view.addView(inside)
        scroll = view
        return view
    }

    /** Closed until asked for: two times that cut the download down to a part. */
    private fun clipSection(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val times = LinearLayout(this).apply { visibility = View.GONE }
        fun field(hint: String) = EditText(this).apply {
            this.hint = hint
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F5F3EC"))
            setHintTextColor(Color.parseColor("#8A877E"))
            inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
            background = pill(Color.parseColor("#262623"))
        }
        val start = field("Start 0:00").also { clipStart = it }
        val end = field("End 1:30").also { clipEnd = it }
        times.addView(start, LinearLayout.LayoutParams(0, dp(44), 1f))
        times.addView(end, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) })
        val note = text("Downloads the video, then cuts it on your phone.", 12f, "#8A877E", bold = false).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val toggle = text("Clip a part (optional)  ▾", 13f, "#B4B1A7", bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(36)
        }
        toggle.setOnClickListener {
            val open = times.visibility != View.VISIBLE
            times.visibility = if (open) View.VISIBLE else View.GONE
            note.visibility = times.visibility
            toggle.text = if (open) "Clip a part (optional)  ▴" else "Clip a part (optional)  ▾"
            if (!open) {
                start.text.clear()
                end.text.clear()
            }
        }
        box.addView(toggle)
        box.addView(times, row(4))
        box.addView(note, row(6))
        return box
    }

    /** Adds the typed times to the job, or returns what is wrong with them. */
    private fun addClip(job: JSONObject): String? {
        val from = clipStart?.text?.toString()?.trim().orEmpty()
        val to = clipEnd?.text?.toString()?.trim().orEmpty()
        if (from.isEmpty() && to.isEmpty()) return null
        val start = if (from.isEmpty()) 0 else Clip.seconds(from) ?: return "Write the start like 1:30."
        var end = if (to.isEmpty()) duration.takeIf { it > 0 } else Clip.seconds(to) ?: return "Write the end like 1:30."
        if (duration > 0) {
            if (start >= duration) return "The video is only ${Clip.show(duration)} long."
            end = end?.coerceAtMost(duration)
        }
        if (end != null && end <= start) return "The clip must end after it starts."
        job.put("clipStart", start)
        if (end != null) job.put("clipEnd", end)
        return null
    }

    /* ── A whole playlist ── */
    private class Video(val url: String, val title: String, val thumbnail: String, val duration: Int)

    private fun showPlaylist(list: String) {
        val address = "https://www.youtube.com/playlist?list=$list"
        content.removeAllViews()
        cells.clear()
        chosen = null
        clipStart = null
        clipEnd = null
        heading.text = "Reading the playlist…"
        loading.visibility = View.VISIBLE
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(body, row(16))
        content.addView(button("Choose videos in Media Licker", primary = false) { openApp(address) }, row(8))
        thread {
            val dir = File(cacheDir, "probe-${UUID.randomUUID()}")
            val found = runCatching { YtDlp.playlist(address, dir) }
            dir.deleteRecursively()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                loading.visibility = View.GONE
                val info = found.getOrNull()
                if (info == null) {
                    heading.text = "Playlist"
                    body.addView(text(found.exceptionOrNull()?.message ?: "Could not read the playlist.", 13f, "#FFB4AB", bold = false))
                    return@runOnUiThread
                }
                val entries = info.getJSONArray("entries")
                val videos = (0 until entries.length()).map {
                    val e = entries.getJSONObject(it)
                    Video(e.getString("url"), e.getString("title"), e.getString("thumbnail"), e.optDouble("duration", 0.0).toInt())
                }
                title = info.getString("title")
                heading.text = "$title\n${videos.size} videos"
                heading.maxLines = 3
                loadPicture(videos.first().thumbnail)
                playlistChoices(body, videos)
            }
        }
    }

    private fun playlistChoices(body: LinearLayout, videos: List<Video>) {
        val labels = listOf("1080p", "720p", "480p", "360p", "MP3")
        val remembered = getSharedPreferences("share", MODE_PRIVATE).getString("playlistChoice", "720p")
        var picked = if (remembered in labels) remembered!! else "720p"
        var round = 0
        val line = LinearLayout(this)
        val summary = text("", 13f, "#B4B1A7", bold = false).apply { gravity = Gravity.CENTER }
        val go = button("Checking…", primary = true) {}
        val chips = labels.map { name ->
            text(name, 13f, "#F5F3EC", bold = true).apply { gravity = Gravity.CENTER }
        }

        fun choose(name: String) {
            picked = name
            val mine = ++round
            chips.forEach { it.background = if (it.text == name) violet() else pill(Color.parseColor("#262623")) }
            go.alpha = 0.45f
            go.setOnClickListener(null)
            val label = if (name == "MP3") "MP3 Audio" else "$name MP4"
            thread {
                // Checking a long list means opening many files: not on the screen's thread.
                val fresh = videos.filterNot { Jobs.alreadySaved(it.url, label) }
                val need = fresh.sumOf { (if (it.duration > 0) it.duration else 600) * Jobs.bytesPerSecond(label) }
                val free = Jobs.freeBytes()
                runOnUiThread {
                    if (mine != round) return@runOnUiThread
                    val short = !Jobs.fits(need, free)
                    val old = videos.size - fresh.size
                    val saved = if (old > 0) "$old already saved · " else ""
                    summary.text = when {
                        fresh.isEmpty() -> "You already have all of them."
                        short && need > free -> "${saved}Needs about ${sizeText(need)}, you have ${sizeText(free)} free."
                        short -> "${saved}Needs about ${sizeText(need)} of your ${sizeText(free)}. The phone would be nearly full."
                        else -> "${saved}About ${sizeText(need)} · ${sizeText(free)} free"
                    }
                    summary.setTextColor(Color.parseColor(if (short && fresh.isNotEmpty()) "#FFB4AB" else "#B4B1A7"))
                    val what = "${fresh.size} ${if (name == "MP3") "MP3" else "video"}${if (fresh.size == 1) "" else "s"}"
                    go.text = if (fresh.isEmpty()) "All saved" else "Download $what"
                    if (fresh.isEmpty()) return@runOnUiThread
                    go.alpha = 1f
                    var sure = !short
                    go.setOnClickListener {
                        if (!sure) {
                            // Too big for what is free: a second tap says so on purpose.
                            sure = true
                            go.text = "Download anyway"
                        } else allowed { downloadAll(fresh, name, label) }
                    }
                }
            }
        }

        chips.forEachIndexed { i, chip ->
            chip.setOnClickListener { choose(labels[i]) }
            line.addView(chip, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (i > 0) marginStart = dp(6) })
        }
        body.addView(line)
        body.addView(summary, row(12))
        body.addView(go, row(12))
        choose(picked)
    }

    private fun downloadAll(videos: List<Video>, name: String, label: String) {
        getSharedPreferences("share", MODE_PRIVATE).edit().putString("playlistChoice", name).apply()
        val audio = name == "MP3"
        try {
            videos.forEach {
                Jobs.create(
                    JSONObject().put("url", it.url).put("downloadType", if (audio) "audio" else "video")
                        .put("format", if (audio) "mp3" else "mp4")
                        .put("quality", if (audio) "best" else name.removeSuffix("p"))
                        .put("label", label).put("title", it.title).put("thumbnail", it.thumbnail)
                        .put("folder", title).put("notify", true),
                )
            }
            Toast.makeText(this, "Downloading ${videos.size}. Progress is in your notifications.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Could not start the download.", Toast.LENGTH_LONG).show()
        }
        close()
    }

    private fun waiting() {
        val line = LinearLayout(this).apply { gravity = Gravity.CENTER; minimumHeight = dp(112) }
        line.addView(Loading(this), LinearLayout.LayoutParams(dp(22), dp(22)))
        line.addView(text("Finding resolutions…", 14f, "#B4B1A7", bold = true),
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        options.addView(line)
    }

    /** Reads what the link really offers. The download that follows reuses this lookup. */
    private fun lookUp(youtube: Boolean) {
        thread {
            val dir = File(cacheDir, "probe-${UUID.randomUUID()}")
            val found = runCatching { YtDlp.probe(url, dir) }
            dir.deleteRecursively()
            runOnUiThread {
                // The sheet may have moved on to the whole playlist meanwhile.
                if (isFinishing || scroll?.parent == null) return@runOnUiThread
                options.removeAllViews()
                val info = found.getOrNull()
                if (info != null) {
                    duration = info.optDouble("duration", 0.0).toInt()
                    if (title.isEmpty()) {
                        title = info.optString("title")
                        if (title.isNotEmpty()) heading.text = title
                    }
                    group("Music", Qualities.music(info))
                    group("Video", Qualities.video(info))
                } else {
                    // Still downloadable: the download looks the link up again for itself.
                    options.addView(text(found.exceptionOrNull()?.message ?: "Could not read the resolutions.",
                        13f, "#FFB4AB", bold = false), row(0))
                    group("Music", listOf(Choice("MP3", "audio", "mp3", "best", null, "MP3 Audio", 0)))
                    group("Video", if (youtube) listOf("360", "480", "720", "1080").map {
                        Choice("${it}p", "video", "mp4", it, null, "${it}p MP4", 0)
                    } else listOf(Choice("Video", "video", "mp4", "best", null, "MP4", 0)))
                }
                preselect()
            }
        }
    }

    private fun group(name: String, choices: List<Choice>) {
        options.addView(text(name, 13f, "#B4B1A7", bold = true), row(if (options.childCount > 0) 14 else 0))
        choices.chunked(3).forEach { three ->
            val line = LinearLayout(this)
            three.forEachIndexed { i, choice ->
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setOnClickListener { chosen = choice; paintCells() }
                }
                cell.addView(text(choice.name, 14f, "#F5F3EC", bold = true).apply { gravity = Gravity.CENTER })
                if (choice.size > 0) {
                    cell.addView(text(sizeText(choice.size), 11f, "#D6D4CC", bold = false).apply { gravity = Gravity.CENTER })
                }
                cells.add(cell to choice)
                line.addView(cell, LinearLayout.LayoutParams(0, dp(52), 1f).apply { if (i > 0) marginStart = dp(8) })
            }
            // Keep the columns the same width when the last line is short.
            repeat(3 - three.size) {
                line.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
            }
            options.addView(line, row(8))
        }
    }

    /** What was picked last time, or else 720p or the closest below it. */
    private fun preselect() {
        val remembered = getSharedPreferences("share", MODE_PRIVATE).getString("choice", "720p")
        val videos = cells.map { it.second }.filter { it.type == "video" }
        chosen = cells.map { it.second }.firstOrNull { it.name == remembered }
            ?: videos.lastOrNull { (it.name.removeSuffix("p").toIntOrNull() ?: 0) <= 720 }
            ?: videos.firstOrNull() ?: cells.firstOrNull()?.second
        download?.alpha = 1f
        paintCells()
    }

    private fun sizeText(bytes: Long) = when {
        bytes < 1_048_576 -> "${max(1, bytes / 1024)} KB"
        bytes < 1_073_741_824 -> "%.1f MB".format(bytes / 1_048_576.0)
        else -> "%.2f GB".format(bytes / 1_073_741_824.0)
    }

    /** Title and picture from the site itself; the choices work before they arrive. */
    private fun describe() {
        val video = Regex("(?:youtu\\.be/|[?&]v=|/shorts/|/live/)([\\w-]{11})").find(url)?.groupValues?.get(1)
        if (video != null && YtDlp.isYouTube(url)) loadPicture("https://i.ytimg.com/vi/$video/mqdefault.jpg")
        thread {
            val preview = runCatching { Preview.of(url) }.getOrNull()
            runOnUiThread {
                if (clipStart == null) return@runOnUiThread
                loading.visibility = View.GONE
                title = preview?.optString("title").orEmpty()
                heading.text = title.ifEmpty { Uri.parse(url).host.orEmpty().removePrefix("www.") }
                val image = preview?.optString("thumbnail").orEmpty()
                if (thumbnail.isEmpty() && image.isNotEmpty()) loadPicture(image)
            }
        }
    }

    private fun loadPicture(address: String) {
        thumbnail = address
        thread {
            val bitmap: Bitmap? = runCatching {
                val connection = URL(address).openConnection() as HttpURLConnection
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.inputStream.use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
            if (bitmap != null) runOnUiThread { picture.setImageBitmap(bitmap) }
        }
    }

    private var pending: (() -> Unit)? = null

    private fun ask(choice: Choice) = allowed { download(choice) }

    private fun allowed(start: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pending = start
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else start()
    }

    // The download starts whatever the answer; without notifications it is still saved.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        pending?.invoke()
        pending = null
    }

    private fun download(choice: Choice) {
        val job = JSONObject().put("url", url).put("downloadType", choice.type).put("format", choice.format)
            .put("quality", choice.quality).put("formatId", choice.formatId.orEmpty())
            .put("label", choice.label).put("title", title)
            .put("thumbnail", thumbnail).put("notify", true)
        addClip(job)?.let { return Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        getSharedPreferences("share", MODE_PRIVATE).edit().putString("choice", choice.name).apply()
        try {
            Jobs.create(job)
            Toast.makeText(this, "Downloading. Progress is in your notifications.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Could not start the download.", Toast.LENGTH_LONG).show()
        }
        close()
    }

    private fun close() {
        sheet.animate().translationY(sheet.height.toFloat()).setDuration(180).withEndAction {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }.start()
    }

    private fun openApp(link: String?) {
        startActivity(
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, link.orEmpty()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }

    private fun pill(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(999).toFloat() }

    private fun violet() = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#1F2CA8"), Color.parseColor("#3C58EA")),
    ).apply { cornerRadius = dp(999).toFloat() }

    /** Material 3 circular progress: a rounded arc that breathes as it turns, apart from its track. */
    private class Loading(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val box = RectF()

        override fun onDraw(canvas: Canvas) {
            val now = SystemClock.uptimeMillis()
            paint.strokeWidth = width * 0.11f
            val edge = paint.strokeWidth / 2
            box.set(edge, edge, width - edge, height - edge)
            val sweep = 36f + 190f * (0.5f - 0.5f * cos(now % 1400 / 1400f * 2 * PI.toFloat()))
            val start = now % 1400 / 1400f * 360f + now % 4200 / 4200f * 360f
            val gap = 24f
            paint.color = Color.parseColor("#44433E")
            canvas.drawArc(box, start + sweep + gap, 360f - sweep - 2 * gap, false, paint)
            paint.color = Color.parseColor("#6F86FF")
            canvas.drawArc(box, start, sweep, false, paint)
            postInvalidateOnAnimation()
        }
    }

    private fun paintCells() = cells.forEach { (cell, choice) ->
        cell.background = (if (choice === chosen) violet() else pill(Color.parseColor("#262623")))
            .apply { cornerRadius = dp(16).toFloat() }
    }

    private fun text(value: String, size: Float, color: String, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.parseColor(color))
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun button(value: String, primary: Boolean, act: () -> Unit) = text(value, 15f, "#F5F3EC", bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(52)
        background = if (primary) violet() else pill(Color.parseColor("#262623"))
        setOnClickListener { act() }
    }

    private fun row(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
}
