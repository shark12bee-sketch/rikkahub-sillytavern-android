package me.rerere.rikkahub.listen

import java.io.File

internal val Playback.playing get() = status.uppercase() in setOf("PLAY", "PLAYING")

internal fun Playback.position(now: Long): Long? {
    val start = progress ?: return null
    val elapsed = if (playing) (now - anchor).coerceAtLeast(0) else 0L
    return (start + elapsed).coerceIn(0L, duration ?: Long.MAX_VALUE)
}

// The playlist endpoint returns the latest command, not necessarily a live position.
internal fun Playback.calibrate(old: Playback?, now: Long): Playback {
    if (old == null || old.song != song) return copy(anchor = now, checked = now)
    val repeated = sequence == old.sequence && progress == old.reported && status == old.status
    val keep = repeated && old.progress != null
    return copy(
        anchor = if (keep) old.anchor else now, checked = now,
        progress = if (keep) old.progress else progress ?: old.position(now),
        duration = old.duration, name = old.name, artist = old.artist, cover = old.cover,
    )
}

internal fun Playback.pollDelay(now: Long): Long {
    if (status.uppercase() in setOf("PAUSE", "PAUSED")) return 12000L
    val left = duration?.let { total -> position(now)?.let { total - it } }
    return if (left != null && left in 1..8000) 2000L else 5000L
}

internal data class Lyric(val ms: Long, val text: String)

internal fun parseLrc(raw: String): List<Lyric> {
    val timestamp = Regex("""\[(\d{1,3}):([0-5]\d)(?:[.:](\d{1,3}))?]""")
    val offset = Regex("""(?i)\[offset:([+-]?\d+)]""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    return buildList {
        for (line in raw.lineSequence()) {
            val text = line.substringAfterLast(']', "").trim()
            if (text.isBlank()) continue
            timestamp.findAll(line).forEach {
                val (minutes, seconds, fraction) = it.destructured
                add(Lyric((minutes.toLong() * 60000 + seconds.toInt() * 1000 +
                    fraction.padEnd(3, '0').toInt() - offset).coerceAtLeast(0), text))
            }
        }
    }.sortedBy { it.ms }
}

internal fun List<Lyric>.around(ms: Long?, before: Int, after: Int): List<Lyric> {
    if (ms == null || isEmpty()) return emptyList()
    val current = binarySearchBy(ms) { it.ms }.let { if (it < 0) -it - 2 else it }
    if (current < 0) return emptyList()
    return subList((current - before).coerceAtLeast(0), (current + after + 1).coerceAtMost(size))
}

internal class LocalLyrics(private val root: File) {
    private fun file(song: String): File {
        require((song.toLongOrNull() ?: 0) > 0)
        return File(root, "listen-$song.lrc")
    }

    fun load(song: String) = runCatching { parseLrc(file(song).readText()) }.getOrDefault(emptyList())

    fun save(song: String, bytes: ByteArray): List<Lyric> {
        require(bytes.size <= 512 * 1024)
        val lines = parseLrc(bytes.decodeToString(throwOnInvalidSequence = true))
        require(lines.isNotEmpty())
        file(song).writeBytes(bytes)
        return lines
    }
}
