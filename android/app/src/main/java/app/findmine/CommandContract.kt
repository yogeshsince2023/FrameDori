package app.findmine

/**
 * Versioned, allowlisted command & preset contract for optional desktop/AI integration.
 * - Offline manual sorting and editing work without any backend.
 * - Zero API secrets are stored in the APK.
 * - Only explicitly allowlisted verbs with validated arguments are accepted; shell execution is forbidden.
 */
object CommandContract {
    const val SCHEMA_VERSION = 1

    val ALLOWED_VERBS = setOf(
        "filter",
        "sort",
        "edit_photo",
        "edit_video",
        "apply_preset"
    )

    private val ALLOWED_PRESET_KEYS = setOf("q", "ori", "fmt", "sort", "shape")
    private val DANGEROUS_TOKENS = listOf(";", "&&", "||", "|", "`", "$(", "../", "..\\")

    data class CommandEnvelope(
        val schemaVersion: Int,
        val verb: String,
        val params: Map<String, String>
    )

    sealed class ValidationResult {
        data class Ok(val envelope: CommandEnvelope) : ValidationResult()
        data class Rejected(val reason: String) : ValidationResult()
    }

    fun validate(envelope: CommandEnvelope): ValidationResult {
        if (envelope.schemaVersion != SCHEMA_VERSION) {
            return ValidationResult.Rejected("Unsupported schema version: ${envelope.schemaVersion}")
        }
        if (envelope.verb !in ALLOWED_VERBS) {
            return ValidationResult.Rejected("Command not allowlisted: ${envelope.verb}")
        }
        for ((k, v) in envelope.params) {
            if (k.isBlank() || k.length > 64) return ValidationResult.Rejected("Invalid parameter key")
            if (v.length > 256) return ValidationResult.Rejected("Parameter value too long: $k")
            if (DANGEROUS_TOKENS.any { it in v || it in k }) {
                return ValidationResult.Rejected("Unsafe token in parameter: $k")
            }
        }
        when (envelope.verb) {
            "edit_photo" -> {
                envelope.params["quality"]?.toIntOrNull()?.let { q ->
                    if (q !in 1..100) return ValidationResult.Rejected("quality must be 1..100")
                }
                envelope.params["rotation"]?.toIntOrNull()?.let { r ->
                    if (r !in setOf(0, 90, 180, 270)) return ValidationResult.Rejected("rotation must be 0, 90, 180, or 270")
                }
            }
            "edit_video" -> {
                val start = envelope.params["startMs"]?.toLongOrNull()
                val end = envelope.params["endMs"]?.toLongOrNull()
                if (start != null && start < 0L) return ValidationResult.Rejected("startMs must be >= 0")
                if (start != null && end != null && end <= start) return ValidationResult.Rejected("endMs must be > startMs")
            }
            "apply_preset" -> {
                val unknown = envelope.params.keys.filter { it !in ALLOWED_PRESET_KEYS }
                if (unknown.isNotEmpty()) return ValidationResult.Rejected("Unknown preset keys: ${unknown.joinToString()}")
            }
        }
        return ValidationResult.Ok(envelope)
    }

    /** Formats a validated preset as a portable JSON string compatible with Windows & Android. */
    fun encodePresetJson(name: String, state: GalleryFilterState, shapeName: String?): String {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("{")
            append("\"schemaVersion\":").append(SCHEMA_VERSION).append(",")
            append("\"name\":\"").append(esc(name)).append("\",")
            append("\"q\":\"").append(esc(state.query)).append("\",")
            append("\"ori\":\"").append(state.orientation.name).append("\",")
            append("\"fmt\":\"").append(state.format.name).append("\",")
            append("\"sort\":\"").append(state.sort.name).append("\",")
            append("\"shape\":\"").append(esc(shapeName.orEmpty())).append("\"")
            append("}")
        }
    }
}
