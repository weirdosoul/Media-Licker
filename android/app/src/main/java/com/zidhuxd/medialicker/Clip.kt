package com.zidhuxd.medialicker

/** Times for saving only a part of a video. Same reading as parseTime() in app.js. */
object Clip {
    /** "90", "1:30", "1.30" or "1:02:03" in seconds, or null when it is not a time. */
    fun seconds(text: String): Int? {
        val parts = text.trim().split(':', '.')
        if (parts.size > 3 || parts.any { it.isEmpty() || it.length > 5 || !it.all(Char::isDigit) }) return null
        return parts.fold(0) { total, part -> total * 60 + part.toInt() }
    }

    fun show(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = "%02d".format(seconds % 60)
        return if (h > 0) "$h:%02d:$s".format(m) else "$m:$s"
    }
}
