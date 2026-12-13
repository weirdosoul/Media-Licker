package com.zidhuxd.medialicker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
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
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.cos

/**
 * "Share → Media Licker" from another app: a small sheet over that app to pick a quality. The
 * download then runs in the background with a notification, and the app never has to open.
 */
class ShareActivity : Activity() {
    private class Choice(val name: String, val type: String, val format: String, val quality: String, val label: String)

    private lateinit var url: String
    private lateinit var sheet: LinearLayout
    private lateinit var picture: ImageView
    private lateinit var heading: TextView
    private lateinit var loading: View
    private val chips = mutableListOf<TextView>()
    private var chosen = 0
    private var title = ""
    private var thumbnail = ""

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
        val choices = if (youtube) {
            listOf("1080", "720", "480", "360").map { Choice("${it}p", "video", "mp4", it, "${it}p MP4") } +
                Choice("MP3", "audio", "mp3", "best", "MP3 Audio")
        } else {
            listOf(Choice("Video", "video", "mp4", "best", "MP4"), Choice("MP3", "audio", "mp3", "best", "MP3 Audio"))
        }
        val remembered = getSharedPreferences("share", MODE_PRIVATE).getString("choice", "720p")
        chosen = choices.indexOfFirst { it.name == remembered }.coerceAtLeast(0)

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
            LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(16) })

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

        if (onlyList) {
            sheet.addView(button("Choose videos from the playlist", primary = true) { openApp(url) }, row(18))
        } else {
            val bar = LinearLayout(this)
            choices.forEachIndexed { i, choice ->
                val chip = text(choice.name, 13f, "#F5F3EC", bold = true).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener { chosen = i; paintChips() }
                }
                chips.add(chip)
                bar.addView(chip, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (i > 0) marginStart = dp(6) })
            }
            paintChips()
            sheet.addView(bar, row(18))
            sheet.addView(button("Download", primary = true) { ask(choices[chosen]) }, row(14))
            sheet.addView(button(if (list != null) "Open the whole playlist" else "Open in Media Licker", primary = false) {
                openApp(if (list != null) "https://www.youtube.com/playlist?list=$list" else url)
            }, row(8))
        }

        val scrim = FrameLayout(this).apply { setOnClickListener { close() } }
        scrim.addView(sheet, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        scrim.setOnApplyWindowInsetsListener { _, insets ->
            val bottom = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars()).bottom
            else @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            sheet.setPadding(dp(20), dp(12), dp(20), dp(20) + bottom)
            insets
        }
        setContentView(scrim)

        sheet.translationY = dp(420).toFloat()
        sheet.animate().translationY(0f).setDuration(260).setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f)).start()
        YtDlp.warm()
        describe()
    }

    /** Title and picture from the site itself; the choices work before they arrive. */
    private fun describe() {
        val video = Regex("(?:youtu\\.be/|[?&]v=|/shorts/|/live/)([\\w-]{11})").find(url)?.groupValues?.get(1)
        if (video != null && YtDlp.isYouTube(url)) loadPicture("https://i.ytimg.com/vi/$video/mqdefault.jpg")
        thread {
            val preview = runCatching { Preview.of(url) }.getOrNull()
            runOnUiThread {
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

    private var pending: Choice? = null

    private fun ask(choice: Choice) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pending = choice
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else download(choice)
    }

    // The download starts whatever the answer; without notifications it is still saved.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        pending?.let { download(it) }
        pending = null
    }

    private fun download(choice: Choice) {
        getSharedPreferences("share", MODE_PRIVATE).edit().putString("choice", choice.name).apply()
        try {
            Jobs.create(
                JSONObject().put("url", url).put("downloadType", choice.type).put("format", choice.format)
                    .put("quality", choice.quality).put("label", choice.label).put("title", title)
                    .put("thumbnail", thumbnail).put("notify", true),
            )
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

    private fun paintChips() = chips.forEachIndexed { i, chip ->
        chip.background = if (i == chosen) violet() else pill(Color.parseColor("#262623"))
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
