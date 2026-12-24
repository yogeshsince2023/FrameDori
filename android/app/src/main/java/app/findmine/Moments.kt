package app.findmine

import java.util.Locale

/**
 * Tags, moments and shot planning. Pure Kotlin so every rule is unit-tested without a phone.
 *
 * Three separate questions, never mixed:
 *  - EXPRESSION: a visible facial cue ("Smiling"). A suggestion about pixels, not a claim about feelings.
 *  - MOOD: the creative feel of a shot ("Calm", "Cinematic"). Always chosen by the user.
 *  - THEME: what is visible or happening ("Mountains", "Street food"). Always chosen by the user.
 */
enum class TagKind(val label: String) { THEME("Theme"), MOOD("Mood"), EXPRESSION("Expression"), CUSTOM("Custom") }

/** confirmed = the user's own tag. suggested = from a model, waiting for review. rejected = the user said no (kept so rescans do not ask again). */
object TagState { const val CONFIRMED = "confirmed"; const val SUGGESTED = "suggested"; const val REJECTED = "rejected" }

const val WHOLE_CLIP = -1L

data class MediaTag(
    val file: String,
    val kind: TagKind,
    val name: String,
    val startMs: Long = WHOLE_CLIP,
    val endMs: Long = WHOLE_CLIP,
    val state: String = TagState.CONFIRMED,
    val origin: String = "manual"
) {
    val wholeClip: Boolean get() = startMs < 0L
}

object TagCatalog {
    val themes = listOf("Mountains", "Beach", "Street food", "City", "Forest", "Sunset", "Temple", "Market", "Road trip", "Water", "Snow", "Night", "Family", "Food", "Wildlife", "Architecture")
    val moods = listOf("Happy", "Funny", "Emotional", "Calm", "Energetic", "Nostalgic", "Cinematic", "Adventurous", "Dramatic")
    /** Only cues a model could honestly see. "Smiling" is the one the prototype can suggest. */
    val expressions = listOf("Smiling", "Broad smile", "Surprised-looking", "Neutral-looking", "Frowning")

    fun builtins(kind: TagKind): List<String> = when (kind) {
        TagKind.THEME -> themes
        TagKind.MOOD -> moods
        TagKind.EXPRESSION -> expressions
        TagKind.CUSTOM -> emptyList()
    }
}

/** Selected tags per group. OR inside a group, AND across groups. */
data class TagFilterState(
    val themes: Set<String> = emptySet(),
    val moods: Set<String> = emptySet(),
    val expressions: Set<String> = emptySet(),
    val custom: Set<String> = emptySet(),
    /** Only items that have no confirmed tag at all. */
    val untaggedOnly: Boolean = false,
    /** Only videos nobody has analysed for expressions yet (not the same as "no smile found"). */
    val notAnalysed: Boolean = false
) {
    fun activeCount(): Int = (if (themes.isNotEmpty()) 1 else 0) + (if (moods.isNotEmpty()) 1 else 0) +
        (if (expressions.isNotEmpty()) 1 else 0) + (if (custom.isNotEmpty()) 1 else 0) +
        (if (untaggedOnly) 1 else 0) + (if (notAnalysed) 1 else 0)

    fun isEmpty() = activeCount() == 0

    fun group(kind: TagKind): Set<String> = when (kind) {
        TagKind.THEME -> themes; TagKind.MOOD -> moods; TagKind.EXPRESSION -> expressions; TagKind.CUSTOM -> custom
    }

    fun toggled(kind: TagKind, name: String): TagFilterState {
        val key = TagLogic.key(name)
        fun flip(s: Set<String>) = if (s.any { TagLogic.key(it) == key }) s.filterNot { TagLogic.key(it) == key }.toSet() else s + name
        return when (kind) {
            TagKind.THEME -> copy(themes = flip(themes), untaggedOnly = false)
            TagKind.MOOD -> copy(moods = flip(moods), untaggedOnly = false)
            TagKind.EXPRESSION -> copy(expressions = flip(expressions), untaggedOnly = false, notAnalysed = false)
            TagKind.CUSTOM -> copy(custom = flip(custom), untaggedOnly = false)
        }
    }
}

object TagLogic {
    const val MAX_NAME = 40

    /** Trimmed, single spaces, no control characters, capped. Null when nothing is left. */
    fun clean(raw: String): String? {
        val s = raw.filter { !it.isISOControl() }.trim().replace(Regex("\\s+"), " ").take(MAX_NAME).trim()
        return s.ifEmpty { null }
    }

    /** Case-insensitive comparison key, so "calm" and "Calm" are one tag. */
    fun key(name: String): String = name.trim().lowercase(Locale.ROOT)

    /** Which group a typed name belongs to: a built-in name keeps its built-in group, anything else is custom. */
    fun kindFor(name: String): TagKind {
        val k = key(name)
        return TagKind.entries.firstOrNull { kind -> TagCatalog.builtins(kind).any { key(it) == k } } ?: TagKind.CUSTOM
    }

    /**
     * Does one item satisfy the filter? Only confirmed tags count, so a model suggestion never changes results
     * until the user accepts it. A time-range tag counts for its clip.
     */
    fun matches(tags: List<MediaTag>, analysedExpressions: Boolean, state: TagFilterState): Boolean {
        if (state.isEmpty()) return true
        val own = tags.filter { it.state == TagState.CONFIRMED }
        if (state.untaggedOnly && own.isNotEmpty()) return false
        if (state.notAnalysed && analysedExpressions) return false
        fun groupOk(kind: TagKind, wanted: Set<String>): Boolean {
            if (wanted.isEmpty()) return true
            val keys = wanted.map(::key).toSet()
            return own.any { it.kind == kind && key(it.name) in keys }
        }
        return groupOk(TagKind.THEME, state.themes) && groupOk(TagKind.MOOD, state.moods) &&
            groupOk(TagKind.EXPRESSION, state.expressions) && groupOk(TagKind.CUSTOM, state.custom)
    }

    /** Tag names currently used by confirmed tags, built-ins first (catalog order), then custom names A-Z. */
    fun namesInUse(tags: Collection<MediaTag>, kind: TagKind): List<String> {
        val used = tags.filter { it.kind == kind && it.state == TagState.CONFIRMED }
            .groupBy { key(it.name) }.mapValues { it.value.first().name }
        val builtin = TagCatalog.builtins(kind).filter { key(it) in used }
        val extra = used.filterKeys { k -> TagCatalog.builtins(kind).none { key(it) == k } }.values.sortedBy { key(it) }
        return builtin + extra
    }

    /** "Calm, Mountains" for a details line. */
    fun summary(tags: List<MediaTag>): String =
        tags.filter { it.state == TagState.CONFIRMED }.map { it.name }.distinctBy(::key).joinToString(", ")
}

// ---- expression prototype ----------------------------------------------------------------------------------

/** One face seen at one moment of a video. [mouthRatio] is mouth width over eye distance, or below zero when unknown. */
data class FaceObservation(val tMs: Long, val mouthRatio: Float, val front: Boolean)

/**
 * PROTOTYPE. Uses only the five YuNet landmarks, so it can tell a wider mouth from a narrower one and nothing more.
 * It is judged against the same clip's own typical mouth width, never against a fixed universal number.
 */
object SmileLogic {
    enum class Sensitivity(val label: String, val delta: Float) { STRICT("Strict", 0.14f), BALANCED("Balanced", 0.10f), LOOSE("Loose", 0.06f) }

    const val MIN_SAMPLES = 4

    fun mouthRatio(eyeRx: Float, eyeRy: Float, eyeLx: Float, eyeLy: Float, mouthRx: Float, mouthRy: Float, mouthLx: Float, mouthLy: Float): Float {
        val eyes = Math.hypot((eyeLx - eyeRx).toDouble(), (eyeLy - eyeRy).toDouble()).toFloat()
        if (eyes < 1e-3f) return -1f
        val mouth = Math.hypot((mouthLx - mouthRx).toDouble(), (mouthLy - mouthRy).toDouble()).toFloat()
        return mouth / eyes
    }

    fun median(values: List<Float>): Float {
        val s = values.sorted()
        return if (s.isEmpty()) 0f else if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2f
    }

    /**
     * Time ranges where a front-facing mouth is clearly wider than this clip's own median. Too few samples return
     * nothing (the result is "unclear", never "neutral"). Nearby samples merge; every range is padded by half a gap.
     */
    fun smileRanges(obs: List<FaceObservation>, sensitivity: Sensitivity, durationMs: Long?, sampleGapMs: Long): List<LongRange> {
        val usable = obs.filter { it.front && it.mouthRatio > 0f }
        if (usable.size < MIN_SAMPLES) return emptyList()
        val base = median(usable.map { it.mouthRatio })
        val hits = usable.filter { it.mouthRatio >= base + sensitivity.delta }.map { it.tMs }.sorted()
        if (hits.isEmpty()) return emptyList()
        val pad = (sampleGapMs / 2).coerceAtLeast(500L)
        val merged = ArrayList<LongRange>()
        var start = hits.first(); var end = hits.first()
        for (t in hits.drop(1)) {
            if (t - end <= sampleGapMs * 3 / 2) end = t else { merged.add(start..end); start = t; end = t }
        }
        merged.add(start..end)
        val limit = durationMs ?: Long.MAX_VALUE
        return merged.map { (maxOf(0L, it.first - pad))..(minOf(limit, it.last + pad)) }.filter { it.last > it.first }
    }
}

// ---- moments + shot planning -------------------------------------------------------------------------------

data class Moment(val id: Long, val file: String, val startMs: Long, val endMs: Long, val label: String) {
    val lengthMs: Long get() = endMs - startMs
}

/** Where a plan is going. [ratio] is width over height. */
class Destination(val name: String, val label: String, val ratio: Float) {
    /** Same 3% tolerance as the shape filter. */
    fun fits(sourceRatio: Float) = kotlin.math.abs(sourceRatio / ratio - 1f) <= Shape.TOLERANCE

    /** Share of the source frame that survives a centre crop to this shape (1.0 means no crop). */
    fun keptShare(sourceRatio: Float): Float = if (fits(sourceRatio)) 1f else if (sourceRatio < ratio) sourceRatio / ratio else ratio / sourceRatio
}

object Destinations {
    val vertical = Destination("9:16", "Reels / Shorts 9:16", 9f / 16f)
    val horizontal = Destination("16:9", "YouTube 16:9", 16f / 9f)
    val feed = Destination("4:5", "Feed 4:5", 4f / 5f)
    val square = Destination("1:1", "Square 1:1", 1f)
    val all = listOf(vertical, horizontal, feed, square)
    fun byName(n: String) = all.firstOrNull { it.name == n }
}

/** What the planner knows about one video. Built by the caller from the index, tags, favourites and moments. */
data class ShotInput(
    val id: String,
    val name: String,
    val ratio: Float?,
    val durationMs: Long?,
    val capturedMs: Long?,
    val width: Int?,
    val height: Int?,
    val hasAudio: Boolean?,
    val favorite: Boolean,
    val tags: List<MediaTag>,
    val moments: List<Moment>
)

data class ShotRow(
    val no: Int, val sourceId: String, val sourceName: String, val startMs: Long, val endMs: Long, val role: String,
    val sourceRatio: Float?, val destination: String, val cropNote: String, val reason: String,
    val themes: String, val moods: String, val audio: String, val cumulativeMs: Long, val caption: String = ""
) { val lengthMs: Long get() = endMs - startMs }

data class ShotPlan(val destination: Destination, val targetMs: Long, val rows: List<ShotRow>, val shortfallMs: Long, val notes: List<String>) {
    val totalMs: Long get() = rows.lastOrNull()?.cumulativeMs ?: 0L
}

object ShotPlanner {
    const val DEFAULT_SHOT_MS = 5_000L
    const val MIN_SHOT_MS = 1_500L

    private class Seg(val input: ShotInput, val startMs: Long, val endMs: Long, val fromMoment: Boolean, val label: String?, val score: Int, val why: String)

    /** Explained, deterministic ranking. No claim about quality: only things the user or the file metadata said. */
    private fun score(i: ShotInput, dest: Destination, fromMoment: Boolean, segTags: List<MediaTag>): Pair<Int, String> {
        var s = 0
        val why = ArrayList<String>()
        if (i.favorite) { s += 3; why += "favourite" }
        if (fromMoment) { s += 3; why += "marked moment" }
        val confirmed = (i.tags + segTags).filter { it.state == TagState.CONFIRMED }.distinctBy { it.kind.name + TagLogic.key(it.name) }
        if (confirmed.isNotEmpty()) { s += minOf(confirmed.size, 3); why += "tagged " + confirmed.take(3).joinToString("/") { it.name } }
        val r = i.ratio
        if (r != null && dest.fits(r)) { s += 2; why += "fits ${dest.name} natively" }
        if (i.hasAudio == true) { s += 1; why += "has audio" }
        if (minOf(i.width ?: 0, i.height ?: 0) >= 1080) { s += 1; why += "1080p+" }
        return s to (if (why.isEmpty()) "no marks yet, default window" else why.joinToString(", "))
    }

    fun build(inputs: List<ShotInput>, dest: Destination, targetMs: Long): ShotPlan {
        val notes = ArrayList<String>()
        val segs = ArrayList<Seg>()
        for (i in inputs) {
            val dur = i.durationMs
            if (dur == null || dur <= 0L) { notes += "${i.name}: no duration, skipped"; continue }
            val usable = i.moments.filter { it.startMs in 0 until dur && it.endMs.coerceAtMost(dur) - it.startMs >= 500L }
            if (usable.isNotEmpty()) {
                for (m in usable) {
                    val a = m.startMs; val b = m.endMs.coerceAtMost(dur)
                    val st = i.tags.filter { !it.wholeClip && it.startMs < b && it.endMs > a }
                    val (sc, why) = score(i, dest, true, st)
                    segs += Seg(i, a, b, true, m.label.ifBlank { null }, sc, why)
                }
            } else {
                val (sc, why) = score(i, dest, false, emptyList())
                segs += Seg(i, 0L, minOf(dur, DEFAULT_SHOT_MS), false, null, sc, why)
            }
        }
        val ranked = segs.sortedWith(compareByDescending<Seg> { it.score }.thenBy { it.input.capturedMs ?: Long.MAX_VALUE }.thenBy { it.input.id }.thenBy { it.startMs })
        val chosen = ArrayList<Seg>()
        var total = 0L
        for (s in ranked) {
            if (total >= targetMs) break
            val room = targetMs - total
            var len = s.endMs - s.startMs
            var end = s.endMs
            if (len > room) { if (room < MIN_SHOT_MS) break; end = s.startMs + room; len = room }
            chosen += Seg(s.input, s.startMs, end, s.fromMoment, s.label, s.score, s.why)
            total += len
        }
        val shortfall = (targetMs - total).coerceAtLeast(0L)
        if (shortfall > 1_000L) notes += "Short by ${shortfall / 1000} s: not enough marked or eligible footage for ${targetMs / 1000} s"
        if (chosen.isEmpty()) return ShotPlan(dest, targetMs, emptyList(), shortfall, notes)

        val chrono = chosen.sortedWith(compareBy<Seg> { it.input.capturedMs ?: Long.MAX_VALUE }.thenBy { it.input.id }.thenBy { it.startMs })
        val hook = chosen.maxWithOrNull(compareBy<Seg> { it.score }.thenByDescending { it.input.capturedMs ?: Long.MAX_VALUE }.thenByDescending { it.input.id })!!
        val rest = chrono.filter { it !== hook }
        val ordered = listOf(hook) + rest
        val highlight = rest.maxWithOrNull(compareBy<Seg> { it.score }.thenByDescending { it.startMs })
        val detail = rest.filter { it !== highlight && it !== rest.firstOrNull() && it !== rest.lastOrNull() }.minByOrNull { it.endMs - it.startMs }
        var cum = 0L
        val rows = ordered.mapIndexed { idx, s ->
            val role = when {
                s === hook -> "Hook"
                s === rest.firstOrNull() -> "Establishing"
                s === rest.lastOrNull() -> "Ending"
                s === highlight -> "Highlight"
                s === detail -> "Detail"
                else -> "Progression"
            }
            cum += s.endMs - s.startMs
            val r = s.input.ratio
            val crop = when {
                r == null -> "ratio unknown: check framing"
                dest.fits(r) -> "fits"
                else -> "crop to ${dest.name} keeps ${(dest.keptShare(r) * 100).toInt()}% of the frame"
            }
            ShotRow(
                no = idx + 1, sourceId = s.input.id, sourceName = s.input.name, startMs = s.startMs, endMs = s.endMs, role = role,
                sourceRatio = r, destination = dest.name, cropNote = crop, reason = s.why,
                themes = s.input.tags.filter { it.kind == TagKind.THEME && it.state == TagState.CONFIRMED }.joinToString("/") { it.name },
                moods = s.input.tags.filter { it.kind == TagKind.MOOD && it.state == TagState.CONFIRMED }.joinToString("/") { it.name },
                audio = if (s.input.hasAudio == true) "keep" else if (s.input.hasAudio == false) "silent" else "unknown",
                cumulativeMs = cum, caption = s.label ?: ""
            )
        }
        return ShotPlan(dest, targetMs, rows, shortfall, notes)
    }
}

// ---- export ------------------------------------------------------------------------------------------------

object PlanExport {
    const val SCHEMA = "framedori.shotplan"
    const val VERSION = 1

    /** A spreadsheet would run a cell that starts with = + - @ as a formula, so those get a leading apostrophe. */
    fun csvCell(raw: String): String {
        var s = raw.replace("\r", " ").replace("\n", " ")
        if (s.isNotEmpty() && (s[0] == '=' || s[0] == '+' || s[0] == '-' || s[0] == '@' || s[0] == '\t')) s = "'$s"
        return if (s.contains(',') || s.contains('"')) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }

    /** Short stable id for a source: a hash of the source id, so no device path leaves the phone. */
    fun sourceKey(id: String): String {
        var h = 1125899906842597L
        for (c in id) h = 31 * h + c.code
        return java.lang.Long.toHexString(h).padStart(12, '0').takeLast(12)
    }

    private fun secs(ms: Long) = String.format(Locale.ROOT, "%.1f", ms / 1000.0)

    val CSV_HEADER = listOf("plan", "shot", "role", "source_id", "source_name", "in_s", "out_s", "length_s", "cumulative_s", "crop", "reason", "themes", "moods", "audio", "caption")

    /** UTF-8 text with a BOM so Excel reads Hindi names correctly. */
    fun csv(plans: List<ShotPlan>): String {
        val sb = StringBuilder("\uFEFF").append(CSV_HEADER.joinToString(",")).append("\r\n")
        for (p in plans) for (r in p.rows) {
            sb.append(listOf(p.destination.name, r.no.toString(), r.role, sourceKey(r.sourceId), r.sourceName, secs(r.startMs), secs(r.endMs),
                secs(r.lengthMs), secs(r.cumulativeMs), r.cropNote, r.reason, r.themes, r.moods, r.audio, r.caption).joinToString(",") { csvCell(it) }).append("\r\n")
        }
        return sb.toString()
    }

    fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\"); c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append(String.format(Locale.ROOT, "\\u%04x", c.code)); else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    /** Versioned plan. Millisecond times, portable names only: no GPS, no device paths, no face data. */
    fun json(plans: List<ShotPlan>, title: String): String {
        val sb = StringBuilder()
        sb.append("{\"schema\":").append(jsonString(SCHEMA)).append(",\"version\":").append(VERSION)
            .append(",\"title\":").append(jsonString(title)).append(",\"plans\":[")
        plans.forEachIndexed { pi, p ->
            if (pi > 0) sb.append(',')
            sb.append("{\"destination\":").append(jsonString(p.destination.name)).append(",\"target_ms\":").append(p.targetMs)
                .append(",\"total_ms\":").append(p.totalMs).append(",\"shortfall_ms\":").append(p.shortfallMs)
                .append(",\"notes\":[").append(p.notes.joinToString(",") { jsonString(it) }).append("],\"shots\":[")
            p.rows.forEachIndexed { ri, r ->
                if (ri > 0) sb.append(',')
                sb.append("{\"no\":").append(r.no).append(",\"role\":").append(jsonString(r.role))
                    .append(",\"source_id\":").append(jsonString(sourceKey(r.sourceId))).append(",\"source_name\":").append(jsonString(r.sourceName))
                    .append(",\"in_ms\":").append(r.startMs).append(",\"out_ms\":").append(r.endMs)
                    .append(",\"crop\":").append(jsonString(r.cropNote)).append(",\"reason\":").append(jsonString(r.reason))
                    .append(",\"themes\":").append(jsonString(r.themes)).append(",\"moods\":").append(jsonString(r.moods))
                    .append(",\"audio\":").append(jsonString(r.audio)).append(",\"caption\":").append(jsonString(r.caption)).append('}')
            }
            sb.append("]}")
        }
        return sb.append("]}").toString()
    }

    val BOARD_HEADER = listOf("Name", "Status", "Shape", "Length (s)", "Target (s)", "Shots", "Hook", "Sources", "Notes", "Caption", "Posting date")

    /**
     * One row per destination video, for a content board (Notion, Sheets, Airtable can import a CSV). Status starts at Idea;
     * Caption and Posting date are left empty for the team. Nothing is uploaded: this is a file.
     */
    fun boardCsv(plans: List<ShotPlan>, title: String): String {
        val sb = StringBuilder("\uFEFF").append(BOARD_HEADER.joinToString(",")).append("\r\n")
        for (p in plans) {
            val hook = p.rows.firstOrNull()
            sb.append(listOf(
                title.ifBlank { "Plan" } + " " + p.destination.name, "Idea", p.destination.label, secs(p.totalMs), secs(p.targetMs), p.rows.size.toString(),
                hook?.let { it.sourceName + " " + secs(it.startMs) + "-" + secs(it.endMs) + " s" } ?: "",
                p.rows.map { it.sourceName }.distinct().joinToString("; "), p.notes.joinToString("; "), "", ""
            ).joinToString(",") { csvCell(it) }).append("\r\n")
        }
        return sb.toString()
    }

    /** A plain checklist per plan. Items come from what the plan knows (cropped shots, silent shots, planner notes) plus the usual steps before posting. */
    fun checklist(plans: List<ShotPlan>): String {
        val sb = StringBuilder()
        for (p in plans) {
            sb.append("Posting checklist: ").append(p.destination.label).append(" (").append(p.rows.size).append(" shots, ").append(secs(p.totalMs)).append(" s)\n")
            fun item(t: String) { sb.append("[ ] ").append(t).append('\n') }
            fun shots(n: Int) = if (n == 1) "1 shot" else "$n shots"
            item("Watch it once from start to end with the sound on")
            p.rows.firstOrNull()?.let { item("Check the first seconds: the opening shot is ${it.sourceName}, ${secs(it.startMs)} to ${secs(it.endMs)} s") }
            val cropped = p.rows.count { it.cropNote.startsWith("crop") }
            if (cropped > 0) item("Look at the framing: ${shots(cropped)} cropped to ${p.destination.name}")
            val unknown = p.rows.count { it.cropNote.startsWith("ratio unknown") }
            if (unknown > 0) item("Check the framing of ${shots(unknown)} whose shape was not known")
            // "unknown" is what Android reports for a clip with no audio track, so it is listed with the silent ones.
            val silent = p.rows.count { it.audio == "silent" || it.audio == "unknown" }
            if (silent > 0) item("${shots(silent)} without sound, or with sound that could not be checked: listen, then add music or a voice-over if needed")
            p.notes.forEach { item("Planner note: $it") }
            item("Write the caption and any text on the screen")
            item("Check names, places and anything private in the picture and the caption")
            item("Check you may use the music and the footage")
            item("Save the final file where the team can find it")
            item("Post it and write the date on the board")
            sb.append('\n')
        }
        return sb.toString().trimEnd() + "\n"
    }

    /** A readable list for a person, one block per plan. */
    fun text(plans: List<ShotPlan>): String {
        val sb = StringBuilder()
        for (p in plans) {
            sb.append(p.destination.label).append(": ").append(p.rows.size).append(" shots, ").append(secs(p.totalMs)).append(" s of ").append(secs(p.targetMs)).append(" s\n")
            for (r in p.rows) sb.append("  ${r.no}. ${r.role}: ${r.sourceName} ${secs(r.startMs)}-${secs(r.endMs)} s (${r.cropNote})\n")
            p.notes.forEach { sb.append("  ! ").append(it).append('\n') }
        }
        return sb.toString().trimEnd()
    }
}

/** Date window helpers for the Library filter and trips. */
object DateLogic {
    enum class Window(val label: String, val days: Int?) { ANY("Any time", null), WEEK("Last 7 days", 7), MONTH("Last 30 days", 30), YEAR("Last year", 365) }

    fun matches(dateMs: Long?, fromMs: Long?, toMs: Long?): Boolean {
        if (fromMs == null && toMs == null) return true
        if (dateMs == null) return false
        if (fromMs != null && dateMs < fromMs) return false
        if (toMs != null && dateMs > toMs) return false
        return true
    }

    /** yyyy-mm-dd to the start (or end) of that UTC day. Null when it is not a real date. */
    fun parseDay(text: String, endOfDay: Boolean): Long? {
        val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").matchEntire(text.trim()) ?: return null
        val (y, mo, d) = m.destructured
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"), Locale.ROOT)
        cal.isLenient = false
        return runCatching {
            cal.clear(); cal.set(y.toInt(), mo.toInt() - 1, d.toInt())
            val start = cal.timeInMillis
            if (endOfDay) start + 86_400_000L - 1L else start
        }.getOrNull()
    }
}
