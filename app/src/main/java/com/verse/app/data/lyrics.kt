package com.verse.app.data

import android.content.Context
import android.util.LruCache
import com.verse.app.media.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object LyricsRepository {
    private const val MEMORY_ENTRIES = 24
    private const val MAX_FILES = 200
    private const val UNSYNCED_TTL_MS = 24L * 60 * 60 * 1000
    private const val MISS_TTL_MS = 10L * 60 * 1000

    private class Entry(val state: LyricsState, val savedAt: Long) {
        fun fresh(now: Long): Boolean = state is LyricsState.Ready || now - savedAt < UNSYNCED_TTL_MS
    }

    private val memory = LruCache<String, Entry>(MEMORY_ENTRIES)
    private val misses = ConcurrentHashMap<String, Long>()

    suspend fun load(context: Context, track: Track): LyricsState = withContext(Dispatchers.IO) {
        val key = keyOf(track)
        val now = System.currentTimeMillis()

        memory.get(key)?.takeIf { it.fresh(now) }?.let { return@withContext it.state }

        val missedAt = misses[key]
        if (missedAt != null) {
            if (now - missedAt < MISS_TTL_MS) return@withContext LyricsState.Missing
            misses.remove(key)
        }

        val file = File(directory(context), "$key.json")
        val stored = readStored(file, track.durationMs)
        if (stored != null && stored.fresh(now)) {
            memory.put(key, stored)
            return@withContext stored.state
        }

        when (val reply = Psync.fetch(track)) {
            is PsyncResult.Found -> {
                val state = Psync.parse(reply.body, track.durationMs)
                if (state == null) {
                    stored?.state ?: miss(key, now)
                } else {
                    memory.put(key, Entry(state, now))
                    store(file, reply.body)
                    state
                }
            }
            PsyncResult.NotFound -> stored?.state ?: miss(key, now)
            PsyncResult.Failed -> stored?.state ?: LyricsState.Missing
        }
    }

    private fun miss(key: String, now: Long): LyricsState {
        misses[key] = now
        return LyricsState.Missing
    }

    private fun directory(context: Context): File = File(context.cacheDir, "lyrics")

    private fun readStored(file: File, durationMs: Long): Entry? {
        if (!file.isFile) return null
        val state = runCatching { Psync.parse(file.readText(), durationMs) }.getOrNull() ?: return null
        return Entry(state, file.lastModified())
    }

    private fun store(file: File, body: String) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(body)
            prune(file.parentFile)
        }
    }

    private fun prune(dir: File?) {
        val files = dir?.listFiles() ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }

    private fun keyOf(t: Track): String {
        val src = "${t.artist.lowercase()}|${t.title.lowercase()}|${t.durationMs / 1000}"
        return MessageDigest.getInstance("SHA-1").digest(src.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
