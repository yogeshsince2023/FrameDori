package app.findmine

import java.util.Locale

/** One subtitle line: when it is on screen and what it says. */
data class Cue(val startMs: Long, val endMs: Long, val text: String)

/** What an import found: the usable lines, how many blocks were skipped as malformed, and whether the line limit cut it short. */
class ParsedSubtitles(val cues: List<Cue>, val skipped: Int, val truncated: Boolean)

/**
 * Reads SRT and WebVTT text made on the PC (`edit.py subs`) or by any other tool. No speech recognition happens on the phone.
 * Anything it cannot read is skipped and counted, never guessed.
 */
object SubtitleParser {
    const val MAX_BYTES = 5_000_000
    const val MAX_CUES = 20_000
    const val MAX_TEXT = 500

    private val TIME = Regex("""(?:(\d{1,3}):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")
    private val ARROW = Regex("""^(\S+)\s*-->\s*(\S+)""")
    private val MARKUP = Regex("""<[^>]*>|\{\\[^}]*\}""")
    private val SPACES = Regex("""\s+""")

    /** UTF-8 (with or without a byte-order mark) or UTF-16 with one. Other encodings come out garbled rather than failing. */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    /** 00:01:02,500 (SRT) or 01:02.500 and 00:01:02.500 (WebVTT) to milliseconds; null when it is not a time. */
    fun parseTime(raw: String): Long? {
        val m = TIME.matchEntire(raw.trim()) ?: return null
        val h = m.groupValues[1].ifEmpty { "0" }.toLong()
        val min = m.groupValues[2].toLong()
        val s = m.groupValues[3].toLong()
        if (min >= 60 || s >= 60) return null
        val ms = m.groupValues[4].padEnd(3, '0').toLong()
        return ((h * 60 + min) * 60 + s) * 1000 + ms
    }

    private fun clean(raw: String): String =
        raw.replace(MARKUP, "").replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            .replace(SPACES, " ").trim()

    fun parse(raw: String): ParsedSubtitles {
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<Cue>()
        var skipped = 0
        var truncated = false
        var i = 0
        while (i < lines.size) {
            val m = ARROW.find(lines[i].trim())
            i++
            if (m == null) continue
            if (out.size >= MAX_CUES) { truncated = true; break }
            val a = parseTime(m.groupValues[1]); val b = parseTime(m.groupValues[2])
            val body = ArrayList<String>()
            // A cue ends at a blank line, or where the next timing line starts (a missing blank line is common in hand-edited files).
            while (i < lines.size && lines[i].isNotBlank() && ARROW.find(lines[i].trim()) == null) { body += lines[i].trim(); i++ }
            if (i < lines.size && lines[i].isNotBlank() && body.lastOrNull()?.all { it.isDigit() } == true) body.removeAt(body.size - 1)
            val text = clean(body.joinToString(" "))
            if (a == null || b == null || b <= a || text.isEmpty()) { skipped++; continue }
            out += Cue(a, b, text.take(MAX_TEXT))
        }
        return ParsedSubtitles(out.sortedBy { it.startMs }, skipped, truncated)
    }

    /** The range a line becomes as a moment: at least one second long, and never past the end of a clip whose length is known. */
    fun momentRange(cue: Cue, durationMs: Long?): Pair<Long, Long> {
        var end = maxOf(cue.endMs, cue.startMs + 1000L)
        if (durationMs != null && durationMs > 0) end = minOf(end, durationMs)
        return cue.startMs to end
    }
}

object TranscriptSearch {
    const val MAX_WORDS = 5

    /** Lower-case words of a search, at most five. A line matches when it holds every word. */
    fun words(query: String): List<String> =
        query.trim().lowercase(Locale.ROOT).split(Regex("""\s+""")).filter { it.isNotEmpty() }.take(MAX_WORDS)

    fun matches(text: String, words: List<String>): Boolean {
        if (words.isEmpty()) return false
        val t = text.lowercase(Locale.ROOT)
        return words.all { t.contains(it) }
    }

    /** Makes a word safe inside a SQL LIKE pattern written with ESCAPE '\'. */
    fun likeEscape(word: String): String = word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
