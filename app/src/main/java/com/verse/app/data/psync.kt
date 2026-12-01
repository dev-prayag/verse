package com.verse.app.data

import com.verse.app.BuildConfig
import com.verse.app.media.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.max

sealed interface PsyncResult {
    data class Found(val body: String) : PsyncResult
    data object NotFound : PsyncResult
    data object Failed : PsyncResult
}

object Psync {
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 22_000
    private const val MAX_ATTEMPTS = 2
    private const val DEFAULT_RETRY_MS = 1_500L
    private const val MAX_RETRY_MS = 4_000L
    private const val MAX_FIELD = 200
    private const val FALLBACK_SPAN_MS = 6_000L

    private val userAgent = "Verse/${BuildConfig.VERSION_NAME} (Android)"
    private val brackets = Regex("""\s*[\(\[][^\)\]]*[\)\]]""")
    private val suffix = Regex("""\s+-\s+.*$""")

    private class Reply(val code: Int, val body: String?, val retryMs: Long)
    private class RawLine(val start: Long, val end: Long, val text: String, val words: JSONArray?)
    private class RawWord(
        val text: String,
        val start: Long,
        val end: Long,
        val before: Boolean,
        var after: Boolean
    )

    suspend fun fetch(track: Track): PsyncResult {
        if (BuildConfig.PSYNC_TOKEN.isBlank()) return PsyncResult.Failed
        if (track.title.isBlank() || track.artist.isBlank()) return PsyncResult.NotFound
        var failed = false
        for (query in queries(track)) {
            when (val result = request("${BuildConfig.PSYNC_URL}?$query")) {
                is PsyncResult.Found -> return result
                PsyncResult.NotFound -> Unit
                PsyncResult.Failed -> failed = true
            }
        }
        return if (failed) PsyncResult.Failed else PsyncResult.NotFound
    }

    fun parse(body: String, durationMs: Long): LyricsState? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val synced = root.optJSONArray("lines")?.let { syncedLines(it) }.orEmpty()
        if (synced.any { it.text.isNotBlank() }) return LyricsState.Ready(synced)
        val plain = plainLines(root.text("plain"))
        return if (plain.isEmpty()) null else LyricsState.Unsynced(plain, durationMs)
    }

    private suspend fun request(url: String): PsyncResult {
        for (attempt in 1..MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            val reply = call(url)
            val retryable = reply.code < 0 || reply.code == 429 || reply.code >= 500
            when {
                reply.code == 200 ->
                    return reply.body?.let { PsyncResult.Found(it) } ?: PsyncResult.Failed
                reply.code == 404 -> return PsyncResult.NotFound
                !retryable -> return PsyncResult.Failed
                attempt < MAX_ATTEMPTS -> delay(reply.retryMs)
            }
        }
        return PsyncResult.Failed
    }

    private suspend fun call(url: String): Reply = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Authorization", "Bearer ${BuildConfig.PSYNC_TOKEN}")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", userAgent)
            val code = conn.responseCode
            val body = if (code == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
            val retryMs = conn.getHeaderField("Retry-After")
                ?.toLongOrNull()
                ?.times(1000L)
                ?.coerceIn(0L, MAX_RETRY_MS)
                ?: DEFAULT_RETRY_MS
            Reply(code, body, retryMs)
        } catch (e: IOException) {
            Reply(-1, null, DEFAULT_RETRY_MS)
        } finally {
            conn?.disconnect()
        }
    }

    private fun queries(t: Track): List<String> {
        val seconds = t.durationMs / 1000
        val first = query(t.title, t.artist, t.album, seconds)
        val title = t.title.replace(brackets, "").replace(suffix, "").trim().ifEmpty { t.title }
        val artist = t.artist.split(',', '&', ';').first().trim().ifEmpty { t.artist }
        val second = query(title, artist, "", seconds)
        return if (second == first) listOf(first) else listOf(first, second)
    }

    private fun query(title: String, artist: String, album: String, seconds: Long): String =
        buildString {
            append("title=").append(enc(title))
            append("&artist=").append(enc(artist))
            if (seconds > 0) append("&duration=").append(seconds)
            if (album.isNotBlank()) append("&album=").append(enc(album))
            append("&format=json")
        }

    private fun enc(s: String): String = URLEncoder.encode(s.take(MAX_FIELD), "UTF-8")

    private fun syncedLines(arr: JSONArray): List<LyricLine> {
        val raw = ArrayList<RawLine>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val start = o.optLong("start", -1L)
            if (start < 0L) continue
            raw.add(RawLine(start, o.optLong("end", -1L), o.text("text").trim(), o.optJSONArray("words")))
        }
        raw.sortBy { it.start }
        return raw.mapIndexed { i, r ->
            val words = wordsOf(r.words, r.text)
            if (words.isNotEmpty()) {
                LyricLine(r.start, r.text.ifEmpty { textOf(words) }, words)
            } else {
                val limit = if (r.end > r.start) r.end else raw.getOrNull(i + 1)?.start ?: (r.start + FALLBACK_SPAN_MS)
                LyricLine(r.start, r.text, spreadWords(r.text, r.start, singMs(r.text, limit - r.start)))
            }
        }
    }

    private fun wordsOf(arr: JSONArray?, lineText: String): List<LyricWord> {
        if (arr == null) return emptyList()
        val raw = ArrayList<RawWord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.text("text")
            if (text.isBlank()) {
                raw.lastOrNull()?.after = true
                continue
            }
            val start = o.optLong("start", -1L)
            if (start < 0L) continue
            raw.add(
                RawWord(
                    text.trim(),
                    start,
                    o.optLong("end", start),
                    text.first().isWhitespace(),
                    text.last().isWhitespace()
                )
            )
        }
        if (raw.isEmpty()) return emptyList()
        val spaced = raw.any { it.before || it.after }
        val separate = !spaced && lineText.contains(' ')
        return raw.mapIndexed { i, r ->
            val next = raw.getOrNull(i + 1)
            val joined = !separate && next != null && !r.after && !next.before
            LyricWord(r.text, r.start, max(r.end, r.start + 1L), joined)
        }
    }

    private fun textOf(words: List<LyricWord>): String =
        buildString {
            for (w in words) {
                append(w.text)
                if (!w.joined) append(' ')
            }
        }.trim()

    private fun singMs(text: String, spanMs: Long): Long {
        val units = text.split(' ').filter { it.isNotEmpty() }.sumOf { it.length + 2 }
        return minOf(spanMs * 9 / 10, 400L + units * 80L).coerceAtLeast(300L)
    }

    private fun plainLines(text: String): List<String> {
        val out = ArrayList<String>()
        for (raw in text.replace("\r", "").lines()) {
            val line = raw.trim()
            if (line.isEmpty() && (out.isEmpty() || out.last().isEmpty())) continue
            out.add(line)
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out
    }

    private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name)
}
