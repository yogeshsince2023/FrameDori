package app.findmine

import org.junit.Assert.assertTrue
import org.junit.Test

class CommandContractTest {
    @Test
    fun acceptsValidAllowlistedCommands() {
        val ok = CommandContract.validate(
            CommandContract.CommandEnvelope(1, "edit_photo", mapOf("quality" to "85", "rotation" to "90"))
        )
        assertTrue(ok is CommandContract.ValidationResult.Ok)

        val trimOk = CommandContract.validate(
            CommandContract.CommandEnvelope(1, "edit_video", mapOf("startMs" to "1000", "endMs" to "5000"))
        )
        assertTrue(trimOk is CommandContract.ValidationResult.Ok)

        val presetOk = CommandContract.validate(
            CommandContract.CommandEnvelope(1, "apply_preset", mapOf("ori" to "PORTRAIT", "shape" to "9:16"))
        )
        assertTrue(presetOk is CommandContract.ValidationResult.Ok)
    }

    @Test
    fun rejectsUnknownVerbsVersionsShellTokensAndBadRanges() {
        assertTrue(CommandContract.validate(CommandContract.CommandEnvelope(2, "filter", emptyMap())) is CommandContract.ValidationResult.Rejected)
        assertTrue(CommandContract.validate(CommandContract.CommandEnvelope(1, "exec_shell", emptyMap())) is CommandContract.ValidationResult.Rejected)
        assertTrue(CommandContract.validate(CommandContract.CommandEnvelope(1, "filter", mapOf("q" to "foo; rm -rf /"))) is CommandContract.ValidationResult.Rejected)
        assertTrue(CommandContract.validate(CommandContract.CommandEnvelope(1, "edit_photo", mapOf("quality" to "200"))) is CommandContract.ValidationResult.Rejected)
        assertTrue(CommandContract.validate(CommandContract.CommandEnvelope(1, "edit_video", mapOf("startMs" to "5000", "endMs" to "1000"))) is CommandContract.ValidationResult.Rejected)
        assertTrue(CommandContract.validate(CommandContract.CommandEnvelope(1, "apply_preset", mapOf("evil" to "1"))) is CommandContract.ValidationResult.Rejected)
    }

    @Test
    fun encodesPortablePresetJson() {
        val json = CommandContract.encodePresetJson("IG Portrait", GalleryFilterState(query = "beach", orientation = OrientationFilter.PORTRAIT), "4:5")
        assertTrue(json.contains("\"schemaVersion\":1"))
        assertTrue(json.contains("\"name\":\"IG Portrait\""))
        assertTrue(json.contains("\"shape\":\"4:5\""))
    }
}
