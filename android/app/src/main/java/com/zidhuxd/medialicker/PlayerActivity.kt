package com.zidhuxd.medialicker

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import kotlin.concurrent.thread

/** Plays a saved video or song without leaving the app. Previous and next follow the Files list. */
class PlayerActivity : Activity() {
    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_QUEUE = "queue"
    }

    private lateinit var queue: List<String>
    private var index = 0
    private var uri: Uri? = null
    private var mime = ""

    private lateinit var video: VideoView
    private lateinit var art: ImageView
    private lateinit var heading: TextView
    private lateinit var seek: SeekBar
    private lateinit var elapsed: TextView
    private lateinit var total: TextView
    private lateinit var toggle: ImageView
    private lateinit var header: View
    private lateinit var footer: View
    private lateinit var previous: View
    private lateinit var next: View

    /** What the user wants; playback follows once the file is ready and the screen is ours. */
    private var wanted = true
    private var position = 0
    private var ready = false
    private var dragging = false

    /** To notice a picture that stops while the sound carries on. */
    private var player: MediaPlayer? = null
    private var shown = -1L
    private var shownAt = 0
    private var rescues = 0

    private val clock = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            paint()
            watch()
            clock.postDelayed(this, 400)
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        queue = intent.getStringArrayListExtra(EXTRA_QUEUE)?.takeIf { id in it } ?: listOf(id)
        index = queue.indexOf(savedInstanceState?.getString(EXTRA_ID) ?: id).coerceAtLeast(0)
        position = savedInstanceState?.getInt("position") ?: 0
        build()
        load()
    }

    private fun build() {
        video = VideoView(this)
        art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor("#111110"))
        }
        val stage = FrameLayout(this)
        stage.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        stage.addView(art, FrameLayout.LayoutParams(-1, -1))

        heading = text(15f, "#F5F3EC").apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(20), dp(8))
            addView(icon(R.drawable.ic_back, "Back") { finish() }, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(heading, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        }

        val accent = ColorStateList.valueOf(Color.parseColor("#6F86FF"))
        seek = SeekBar(this).apply {
            progressTintList = accent
            thumbTintList = accent
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) elapsed.text = Clip.show(value / 1000)
                }
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false
                    jump(bar.progress)
                }
            })
        }
        elapsed = text(12f, "#B4B1A7")
        total = text(12f, "#B4B1A7").apply { gravity = Gravity.END }
        val times = LinearLayout(this).apply {
            setPadding(dp(16), 0, dp(16), 0)
            addView(elapsed, LinearLayout.LayoutParams(0, -2, 1f))
            addView(total, LinearLayout.LayoutParams(0, -2, 1f))
        }

        toggle = icon(R.drawable.ic_pause, "Pause") { flip() }.apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#1F2CA8"), Color.parseColor("#3C58EA")),
            ).apply { shape = GradientDrawable.OVAL }
        }
        previous = icon(R.drawable.ic_previous, "Previous") { step(-1) }
        next = icon(R.drawable.ic_next, "Next") { step(1) }
        fun skip(label: String, by: Int) = text(14f, "#F5F3EC").apply {
            text = label
            gravity = Gravity.CENTER
            setOnClickListener { jump(video.currentPosition + by) }
        }
        val controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            val small = LinearLayout.LayoutParams(dp(52), dp(52))
            addView(previous, small)
            addView(skip("−10s", -10_000), LinearLayout.LayoutParams(dp(56), dp(52)))
            addView(toggle, LinearLayout.LayoutParams(dp(68), dp(68)).apply { marginStart = dp(10); marginEnd = dp(10) })
            addView(skip("+10s", 10_000), LinearLayout.LayoutParams(dp(56), dp(52)))
            addView(next, LinearLayout.LayoutParams(dp(52), dp(52)))
        }
        val elsewhere = text(13f, "#B4B1A7").apply {
            text = "Open in another app"
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setOnClickListener { openElsewhere() }
        }
        footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
            addView(seek, LinearLayout.LayoutParams(-1, dp(36)))
            addView(times)
            addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(elsewhere, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }

        // A tap on a video puts the controls away, and brings them back.
        stage.setOnClickListener {
            if (mime.startsWith("video/")) {
                val show = footer.visibility != View.VISIBLE
                header.visibility = if (show) View.VISIBLE else View.INVISIBLE
                footer.visibility = header.visibility
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111110"))
            addView(header)
            addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(footer)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else @Suppress("DEPRECATION") view.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
            )
            insets
        }
        setContentView(root)

        video.setOnPreparedListener {
            player = it
            shown = -1
            ready = true
            if (position > 0) video.seekTo(position)
            if (wanted) video.start()
            paint()
        }
        video.setOnCompletionListener {
            // Songs carry on to the next one, like a music player.
            if (mime.startsWith("audio/") && index < queue.lastIndex) step(1) else {
                wanted = false
                position = 0
                paint()
            }
        }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "This file can't be played. It may have been moved or deleted.", Toast.LENGTH_LONG).show()
            true
        }
    }

    private fun load() {
        ready = false
        player = null
        rescues = 0
        val id = queue[index]
        val found = Jobs.saved(id)
        previous.alpha = if (index > 0) 1f else 0.3f
        next.alpha = if (index < queue.lastIndex) 1f else 0.3f
        heading.text = Jobs.title(id)
        if (found == null) {
            video.stopPlayback()
            Toast.makeText(this, "That file was moved or deleted.", Toast.LENGTH_SHORT).show()
            return
        }
        uri = found.first
        mime = found.second
        header.visibility = View.VISIBLE
        footer.visibility = View.VISIBLE
        if (mime.startsWith("audio/")) showArt(found.first) else art.visibility = View.GONE
        video.setVideoURI(found.first)
        paint()
    }

    /** The cover the download put inside the MP3, or our mark when there is none. */
    private fun showArt(song: Uri) {
        art.visibility = View.VISIBLE
        art.setImageResource(R.drawable.logo_mark)
        art.setPadding(dp(96), dp(48), dp(96), dp(48))
        thread {
            val cover = runCatching {
                MediaMetadataRetriever().let { reader ->
                    try {
                        reader.setDataSource(this, song)
                        reader.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    } finally {
                        reader.release()
                    }
                }
            }.getOrNull()
            if (cover != null) runOnUiThread {
                if (uri == song) {
                    art.setPadding(dp(24), dp(24), dp(24), dp(24))
                    art.setImageBitmap(cover)
                }
            }
        }
    }

    private fun flip() {
        wanted = !video.isPlaying
        if (wanted) video.start() else video.pause()
        paint()
    }

    private fun step(by: Int) {
        val to = index + by
        if (to !in queue.indices) return
        index = to
        position = 0
        wanted = true
        load()
    }

    private fun jump(to: Int) {
        if (!ready) return
        position = to.coerceIn(0, maxOf(0, video.duration))
        video.seekTo(position)
        shown = -1
        paint()
    }

    /**
     * Some phones lose the picture mid-video and keep playing the sound. When no new frame has
     * reached the screen for three seconds of playback, the video is opened again at that point.
     */
    private fun watch() {
        if (!ready || !wanted || dragging || !mime.startsWith("video/") || !video.isPlaying) return
        val stats = runCatching { player?.metrics }.getOrNull() ?: return
        @Suppress("DEPRECATION")
        fun number(key: String) = stats.get(key) as? Number
        val frames = number(MediaPlayer.MetricsConstants.FRAMES)?.toLong() ?: return
        val drawn = frames - (number(MediaPlayer.MetricsConstants.FRAMES_DROPPED)?.toLong() ?: 0)
        val now = video.currentPosition
        if (drawn != shown || now < shownAt) {
            shown = drawn
            shownAt = now
            return
        }
        // Slideshow-like videos may hold one picture for a long time, so they are left alone.
        if (now - shownAt < 3000 || (number("android.media.mediaplayer.fps")?.toDouble() ?: 0.0) < 10) return
        shownAt = now
        if (rescues >= 2) {
            if (rescues++ == 2) Toast.makeText(this, "The picture keeps freezing. Try Open in another app.", Toast.LENGTH_LONG).show()
            return
        }
        rescues++
        Log.w("MediaLicker", "picture stalled at $now ms ($frames frames, $drawn drawn); reopening")
        position = now
        ready = false
        video.setVideoURI(uri)
    }

    private fun paint() {
        val length = if (ready) maxOf(0, video.duration) else 0
        seek.max = length
        if (!dragging) {
            val now = if (ready) video.currentPosition else 0
            seek.progress = now
            elapsed.text = Clip.show(now / 1000)
        }
        total.text = Clip.show(length / 1000)
        toggle.setImageResource(if (wanted) R.drawable.ic_pause else R.drawable.ic_play)
        toggle.contentDescription = if (wanted) "Pause" else "Play"
        // The screen stays on while a video plays.
        if (wanted && mime.startsWith("video/")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun openElsewhere() {
        val file = uri ?: return
        video.pause()
        wanted = false
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(file, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No app on this phone can open that.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (wanted) video.start()
        clock.post(tick)
    }

    override fun onPause() {
        clock.removeCallbacks(tick)
        if (ready) position = video.currentPosition
        video.pause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EXTRA_ID, queue[index])
        outState.putInt("position", position)
    }

    private fun text(size: Float, color: String) = TextView(this).apply {
        textSize = size
        setTextColor(Color.parseColor(color))
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun icon(drawable: Int, label: String, act: () -> Unit) = ImageView(this).apply {
        setImageResource(drawable)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = label
        setOnClickListener { act() }
    }
}
