package com.zidhuxd.medialicker

import org.json.JSONObject
import kotlin.math.max

/** One thing the share sheet can download. [size] is in bytes, or 0 when the site does not say. */
class Choice(
    val name: String,
    val type: String,
    val format: String,
    val quality: String,
    val formatId: String?,
    val label: String,
    val size: Long,
)

/** Turns a lookup into the choices, by the same rules as buildQualities() in app.js. */
object Qualities {
    // Longest edge, so that upright videos count the same as wide ones.
    private class Tier(val height: Int, val min: Int, val max: Int, val quality: String)

    private val TIERS = listOf(
        Tier(144, 200, 399, "360"), Tier(240, 400, 579, "360"), Tier(360, 580, 799, "360"),
        Tier(480, 800, 1199, "480"), Tier(720, 1200, 1799, "720"), Tier(1080, 1800, 2399, "1080"),
        Tier(1440, 2400, 3599, "1440"), Tier(2160, 3600, 99999, "2160"),
    )

    fun music(info: JSONObject): List<Choice> {
        val duration = info.optDouble("duration", 0.0)
        val size = if (duration > 0) (30625 * duration).toLong() + 150_000 else 0
        return listOf(Choice("MP3", "audio", "mp3", "best", null, "MP3 Audio", size))
    }

    fun video(info: JSONObject): List<Choice> {
        val duration = info.optDouble("duration", 0.0)
        val formats = info.optJSONArray("formats").let { a ->
            if (a == null) emptyList() else (0 until a.length()).map { a.getJSONObject(it) }
        }
        val audio = formats.filter { it.optString("vcodec") == "none" && it.optString("acodec") !in listOf("", "none") }
        fun bestAudio(webm: Boolean) = audio.maxWithOrNull(
            compareBy<JSONObject> { direct(it) }
                .thenBy {
                    val codec = it.optString("acodec")
                    if (webm) it.optString("ext") == "webm" || codec.contains("opus", true)
                    else it.optString("ext") == "m4a" || codec.startsWith("mp4a", true) || codec.startsWith("aac", true)
                }
                .thenBy { it.optDouble("abr", it.optDouble("tbr", 0.0)) },
        )
        val mp4Audio = bestAudio(false)
        val webmAudio = bestAudio(true) ?: mp4Audio
        val streams = formats.filter {
            it.optString("vcodec") !in listOf("", "none") && (it.optInt("height") > 0 || it.optInt("width") > 0)
        }

        fun choice(pool: List<JSONObject>, name: String, quality: String): Choice {
            val best = pool.maxWithOrNull(
                compareBy<JSONObject> { direct(it) }
                    .thenBy { it.optLong("filesize") > 0 }
                    .thenBy { codecRank(it.optString("vcodec")) }
                    .thenBy { it.optDouble("tbr", 0.0) },
            )!!
            val muxed = best.optString("acodec") !in listOf("", "none")
            val codec = best.optString("vcodec")
            val h264 = codecRank(codec) == 3 || (codec.isEmpty() && best.optString("ext") == "mp4")
            val webmAudioOk = webmAudio != null &&
                (webmAudio.optString("ext") == "webm" || Regex("opus|vorbis", RegexOption.IGNORE_CASE)
                    .containsMatchIn(webmAudio.optString("acodec")))
            val vp9 = best.optString("ext") == "webm" || codecRank(codec) == 2
            val webm = !h264 && vp9 && (if (muxed) best.optString("ext") == "webm" else webmAudioOk)
            val format = if (h264 || (!webm && best.optString("ext") == "mp4")) "mp4" else if (webm) "webm" else "any"
            val partner = if (webm) webmAudio else mp4Audio
            val picture = sizeOf(best, duration)
            val size = if (picture == 0L || muxed) picture else picture + (partner?.let { sizeOf(it, duration) } ?: 0)
            val id = best.optString("format_id")
            val partnerId = partner?.optString("format_id").orEmpty()
            val formatId = if (id.isEmpty()) null else if (muxed || partnerId.isEmpty()) id else "$id+$partnerId"
            val kind = if (format == "any") "video" else format.uppercase()
            return Choice(name, "video", format, quality, formatId, "$name $kind", size)
        }

        val rows = TIERS.mapNotNull { tier ->
            val pool = streams.filter { edge(it) in tier.min..tier.max }
            if (pool.isEmpty()) null else choice(pool, "${tier.height}p", tier.quality)
        }
        if (rows.isNotEmpty()) return rows
        // A site that gives no dimensions: offer the best video there is.
        if (streams.isNotEmpty()) return listOf(choice(streams, "Video", "best"))
        val size = info.optLong("filesize", info.optLong("filesize_approx"))
        return listOf(Choice("Video", "video", "mp4", "best", null, "MP4", size))
    }

    private fun direct(f: JSONObject) = !Regex("m3u8|hls", RegexOption.IGNORE_CASE).containsMatchIn(f.optString("protocol"))

    private fun codecRank(codec: String) = codec.lowercase().let {
        when {
            it.startsWith("avc1") || it.startsWith("h264") -> 3
            it.startsWith("vp9") || it.startsWith("vp09") -> 2
            it.startsWith("av01") || it.startsWith("av1") -> 1
            else -> 0
        }
    }

    private fun sizeOf(f: JSONObject, duration: Double): Long {
        if (f.optLong("filesize") > 0) return f.optLong("filesize")
        if (f.optLong("filesize_approx") > 0) return f.optLong("filesize_approx")
        val rate = f.optDouble("tbr", f.optDouble("vbr", 0.0) + f.optDouble("abr", 0.0))
        return if (rate > 0 && duration > 0) (rate * 1000 / 8 * duration).toLong() else 0
    }

    private fun edge(f: JSONObject): Int {
        val w = f.optInt("width")
        val h = f.optInt("height")
        return if (w > 0 && h > 0) max(w, h) else h * 16 / 9
    }
}
