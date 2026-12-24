package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsTest {
    private fun tag(kind: TagKind, name: String, state: String = TagState.CONFIRMED, s: Long = WHOLE_CLIP, e: Long = WHOLE_CLIP) =
        MediaTag("f", kind, name, s, e, state)

    // ---- names and filters

    @Test fun cleanNames() {
        assertEquals("Street food", TagLogic.clean("  Street   food \n"))
        assertNull(TagLogic.clean("   \t "))
        assertEquals(TagLogic.MAX_NAME, TagLogic.clean("x".repeat(100))!!.length)
        assertEquals("ab", TagLogic.clean("a\u0000b"))
    }

    @Test fun builtInNamesKeepTheirGroup() {
        assertEquals(TagKind.MOOD, TagLogic.kindFor("calm"))
        assertEquals(TagKind.THEME, TagLogic.kindFor("MOUNTAINS"))
        assertEquals(TagKind.EXPRESSION, TagLogic.kindFor("Smiling"))
        assertEquals(TagKind.CUSTOM, TagLogic.kindFor("Manali 2026"))
    }

    @Test fun orInsideGroupAndAcrossGroups() {
        val tags = listOf(tag(TagKind.THEME, "Beach"), tag(TagKind.MOOD, "Calm"))
        assertTrue(TagLogic.matches(tags, false, TagFilterState(themes = setOf("Beach", "Mountains"))))
        assertTrue(TagLogic.matches(tags, false, TagFilterState(themes = setOf("beach"), moods = setOf("CALM"))))
        assertFalse("AND across groups", TagLogic.matches(tags, false, TagFilterState(themes = setOf("Beach"), moods = setOf("Happy"))))
        assertFalse(TagLogic.matches(tags, false, TagFilterState(themes = setOf("Snow"))))
    }

    @Test fun suggestionsAndRejectionsNeverChangeResults() {
        val tags = listOf(tag(TagKind.EXPRESSION, "Smiling", TagState.SUGGESTED), tag(TagKind.MOOD, "Happy", TagState.REJECTED))
        assertFalse(TagLogic.matches(tags, true, TagFilterState(expressions = setOf("Smiling"))))
        assertFalse(TagLogic.matches(tags, true, TagFilterState(moods = setOf("Happy"))))
        assertTrue("an item with only unconfirmed tags is still untagged", TagLogic.matches(tags, true, TagFilterState(untaggedOnly = true)))
    }

    @Test fun untaggedAndNotAnalysed() {
        assertTrue(TagLogic.matches(emptyList(), false, TagFilterState(untaggedOnly = true)))
        assertFalse(TagLogic.matches(listOf(tag(TagKind.THEME, "Beach")), false, TagFilterState(untaggedOnly = true)))
        assertTrue(TagLogic.matches(emptyList(), false, TagFilterState(notAnalysed = true)))
        assertFalse("analysed with no smile is different from not analysed", TagLogic.matches(emptyList(), true, TagFilterState(notAnalysed = true)))
    }

    @Test fun emptyFilterMatchesEverything() = assertTrue(TagLogic.matches(emptyList(), false, TagFilterState()))

    @Test fun toggleIsCaseInsensitiveAndCountsGroups() {
        var s = TagFilterState()
        s = s.toggled(TagKind.THEME, "Beach").toggled(TagKind.THEME, "Snow").toggled(TagKind.MOOD, "Calm")
        assertEquals(2, s.activeCount())
        s = s.toggled(TagKind.THEME, "beach")
        assertEquals(setOf("Snow"), s.themes)
        assertTrue(s.copy(untaggedOnly = true).toggled(TagKind.MOOD, "Happy").let { !it.untaggedOnly })
    }

    @Test fun namesInUseListBuiltinsFirstThenCustom() {
        val tags = listOf(tag(TagKind.THEME, "zebra crossing"), tag(TagKind.THEME, "Beach"), tag(TagKind.THEME, "Mountains"), tag(TagKind.THEME, "alley", TagState.SUGGESTED))
        assertEquals(listOf("Mountains", "Beach", "zebra crossing"), TagLogic.namesInUse(tags, TagKind.THEME))
    }

    // ---- smile prototype

    private fun obs(vararg r: Float) = r.mapIndexed { i, v -> FaceObservation(i * 2000L, v, true) }

    @Test fun smileNeedsEnoughSamples() {
        assertTrue("three samples: unclear, never neutral", SmileLogic.smileRanges(obs(0.7f, 0.95f, 0.7f), SmileLogic.Sensitivity.BALANCED, 20_000, 2000).isEmpty())
    }

    @Test fun smileIsRelativeToTheClipsOwnMedian() {
        val wide = obs(0.9f, 0.9f, 0.9f, 0.9f, 1.05f, 0.9f)   // one clearly wider mouth
        val r = SmileLogic.smileRanges(wide, SmileLogic.Sensitivity.BALANCED, 20_000, 2000)
        assertEquals(1, r.size)
        assertTrue(8000L in r[0])
        // the same shape of data at a different overall level gives the same answer: no universal number
        val shifted = obs(0.6f, 0.6f, 0.6f, 0.6f, 0.75f, 0.6f)
        assertEquals(1, SmileLogic.smileRanges(shifted, SmileLogic.Sensitivity.BALANCED, 20_000, 2000).size)
        assertTrue("flat clip has nothing", SmileLogic.smileRanges(obs(0.8f, 0.8f, 0.8f, 0.8f, 0.8f), SmileLogic.Sensitivity.LOOSE, 20_000, 2000).isEmpty())
    }

    @Test fun nearbySmilesMergeAndRangesStayInsideTheClip() {
        val o = listOf(0.8f, 0.8f, 0.8f, 0.8f, 0.8f, 0.95f, 0.95f, 0.8f, 0.8f, 0.8f, 0.8f, 0.8f, 0.95f).mapIndexed { i, v -> FaceObservation(i * 2000L, v, true) }
        val r = SmileLogic.smileRanges(o, SmileLogic.Sensitivity.BALANCED, 25_000, 2000)
        assertEquals(2, r.size)
        assertEquals(9000L..13000L, r[0])
        assertTrue(r.all { it.first >= 0 && it.last <= 25_000 })
    }

    @Test fun sidewaysFacesAreIgnored() {
        val o = obs(0.8f, 0.8f, 0.8f, 0.8f, 1.1f).map { it.copy(front = false) }
        assertTrue(SmileLogic.smileRanges(o, SmileLogic.Sensitivity.LOOSE, 20_000, 2000).isEmpty())
    }

    @Test fun mouthRatioMath() {
        assertEquals(0.5f, SmileLogic.mouthRatio(0f, 0f, 10f, 0f, 2.5f, 5f, 7.5f, 5f), 1e-5f)
        assertEquals(-1f, SmileLogic.mouthRatio(1f, 1f, 1f, 1f, 0f, 0f, 1f, 0f), 0f)
    }

    // ---- destinations

    @Test fun cropShare() {
        assertTrue(Destinations.horizontal.fits(1920f / 1080f))
        assertEquals(1f, Destinations.horizontal.keptShare(16f / 9f), 0f)
        assertEquals(0.3164f, Destinations.vertical.keptShare(16f / 9f), 0.001f)   // 9:16 out of 16:9 keeps about 32%
        assertEquals(0.3164f, Destinations.horizontal.keptShare(9f / 16f), 0.001f)
    }

    // ---- shot planning

    private fun clip(id: String, ratio: Float?, dur: Long?, at: Long, fav: Boolean = false, tags: List<MediaTag> = emptyList(), moments: List<Moment> = emptyList(), audio: Boolean? = true, name: String = "$id.mp4") =
        ShotInput(id, name, ratio, dur, at, 1080, 1920, audio, fav, tags, moments)

    @Test fun favouriteBecomesTheHookAndRowsAreExplained() {
        val plan = ShotPlanner.build(listOf(clip("a", 9f / 16f, 20_000, 1), clip("b", 9f / 16f, 20_000, 2, fav = true), clip("c", 9f / 16f, 20_000, 3)), Destinations.vertical, 15_000)
        assertEquals("Hook", plan.rows[0].role)
        assertEquals("b.mp4", plan.rows[0].sourceName)
        assertTrue(plan.rows[0].reason.contains("favourite"))
        assertEquals(15_000L, plan.totalMs)
        assertEquals(0L, plan.shortfallMs)
        assertEquals(plan.rows.map { it.no }, (1..plan.rows.size).toList())
        assertTrue(plan.rows.zipWithNext().all { (x, y) -> y.cumulativeMs == x.cumulativeMs + y.lengthMs })
    }

    @Test fun shortfallIsFlaggedNotHidden() {
        val plan = ShotPlanner.build(listOf(clip("a", 9f / 16f, 3_000, 1)), Destinations.vertical, 30_000)
        assertEquals(3_000L, plan.totalMs)
        assertEquals(27_000L, plan.shortfallMs)
        assertTrue(plan.notes.any { it.startsWith("Short by 27") })
    }

    @Test fun markedMomentsWinOverDefaultWindowsAndStayInside() {
        val m = Moment(1, "a", 8_000, 11_000, "waves")
        val plan = ShotPlanner.build(listOf(clip("a", 16f / 9f, 20_000, 1, moments = listOf(m)), clip("b", 16f / 9f, 20_000, 2)), Destinations.horizontal, 3_000)
        assertEquals(1, plan.rows.size)
        assertEquals(8_000L, plan.rows[0].startMs); assertEquals(11_000L, plan.rows[0].endMs)
        assertEquals("waves", plan.rows[0].caption)
    }

    @Test fun cropFlagsForTheOtherShapeAndOriginalsUntouched() {
        val src = listOf(clip("land", 16f / 9f, 20_000, 1), clip("port", 9f / 16f, 20_000, 2))
        val v = ShotPlanner.build(src, Destinations.vertical, 10_000)
        val h = ShotPlanner.build(src, Destinations.horizontal, 10_000)
        assertEquals("fits", v.rows.first { it.sourceName == "port.mp4" }.cropNote)
        assertTrue(v.rows.first { it.sourceName == "land.mp4" }.cropNote.startsWith("crop to 9:16 keeps 31%"))
        assertEquals("fits", h.rows.first { it.sourceName == "land.mp4" }.cropNote)
        assertEquals("native shape is preferred, so the first row of each plan fits", listOf("fits", "fits"), listOf(v.rows[0].cropNote, h.rows[0].cropNote))
    }

    @Test fun clipsWithoutDurationAreSkippedWithANote() {
        val plan = ShotPlanner.build(listOf(clip("a", 9f / 16f, null, 1), clip("b", 9f / 16f, 8_000, 2)), Destinations.vertical, 5_000)
        assertEquals(1, plan.rows.size)
        assertTrue(plan.notes.any { it.contains("no duration") })
    }

    @Test fun planIsDeterministic() {
        val src = (1..6).map { clip("c$it", 9f / 16f, 12_000, it.toLong()) }
        assertEquals(ShotPlanner.build(src, Destinations.vertical, 20_000), ShotPlanner.build(src.shuffled(java.util.Random(4)), Destinations.vertical, 20_000))
    }

    @Test fun emptyInputGivesEmptyPlan() {
        val p = ShotPlanner.build(emptyList(), Destinations.horizontal, 30_000)
        assertTrue(p.rows.isEmpty()); assertEquals(30_000L, p.shortfallMs)
    }

    // ---- export

    @Test fun csvBlocksFormulaInjectionAndQuotesCommas() {
        assertEquals("'=SUM(A1)", PlanExport.csvCell("=SUM(A1)"))
        assertEquals("'@cmd", PlanExport.csvCell("@cmd"))
        assertEquals("'-1+2", PlanExport.csvCell("-1+2"))
        assertEquals("\"a,b\"", PlanExport.csvCell("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", PlanExport.csvCell("say \"hi\""))
        assertEquals("a b", PlanExport.csvCell("a\nb"))
        assertEquals("मुस्कान", PlanExport.csvCell("मुस्कान"))
    }

    @Test fun csvAndJsonCarryNoDevicePathsAndAreVersioned() {
        val plan = ShotPlanner.build(listOf(clip("content://media/external/video/media/42", 9f / 16f, 10_000, 1, name = "clip42.mp4")), Destinations.vertical, 5_000)
        val csv = PlanExport.csv(listOf(plan))
        val json = PlanExport.json(listOf(plan), "Manali \"2026\"")
        assertTrue(csv.startsWith("\uFEFFplan,shot,role"))
        assertFalse(csv.contains("content://")); assertFalse(json.contains("content://"))
        assertTrue(json.startsWith("{\"schema\":\"framedori.shotplan\",\"version\":1"))
        assertTrue(json.contains("Manali \\\"2026\\\""))
        assertEquals(12, PlanExport.sourceKey("content://media/external/video/media/42").length)
        assertEquals(PlanExport.sourceKey("x"), PlanExport.sourceKey("x"))
        assertNotNull(PlanExport.text(listOf(plan)))
    }

    /**
     * The same values are asserted in sorter/test_library.py, so both sides hash a given string identically.
     * (The inputs differ in practice: a phone uses its content URI, the PC a relative path.)
     * The emoji case is two UTF-16 units, which is what a Python version that walks code points would get wrong.
     */
    @Test fun sourceKeyMatchesThePythonImplementation() {
        assertEquals("b0d314a6e999", PlanExport.sourceKey("VID_\uD83D\uDE00.mp4"))
        assertEquals("fffffffffd33", PlanExport.sourceKey("x"))
        assertEquals("0645f56c08d0", PlanExport.sourceKey("content://media/external/video/media/42"))
        assertEquals("0148f5830ed2", PlanExport.sourceKey("मुस्कान"))
        assertEquals("7d122f536cf3", PlanExport.sourceKey("clips/a.mp4"))
    }

    @Test fun jsonStringEscapes() = assertEquals("\"a\\\\b\\n\\u0001\"", PlanExport.jsonString("a\\b\n\u0001"))

    @Test fun boardCsvHasOneIdeaRowPerPlanAndNoDevicePaths() {
        val src = listOf(clip("content://media/external/video/media/7", 16f / 9f, 12_000, 1, name = "=cmd.mp4"), clip("content://media/external/video/media/8", 16f / 9f, 12_000, 2, name = "b.mp4"))
        val plans = listOf(ShotPlanner.build(src, Destinations.vertical, 10_000), ShotPlanner.build(src, Destinations.horizontal, 10_000))
        val csv = PlanExport.boardCsv(plans, "Manali, June")
        val lines = csv.trimEnd().split("\r\n")
        assertEquals(3, lines.size)
        assertTrue(csv.startsWith("\uFEFFName,Status,Shape,Length (s)"))
        assertTrue(lines[1].startsWith("\"Manali, June 9:16\",Idea,"))
        assertTrue(lines[2].startsWith("\"Manali, June 16:9\",Idea,"))
        assertFalse(csv.contains("content://"))
        assertTrue("a spreadsheet must not run a source name as a formula", csv.contains("'=cmd.mp4") && !csv.contains(",=cmd"))
        assertTrue("caption and posting date are left for the team", lines.drop(1).all { it.endsWith(",,") })
    }

    @Test fun checklistListsWhatThePlanKnowsThenTheUsualSteps() {
        val src = listOf(clip("land", 16f / 9f, 20_000, 1), clip("quiet", 9f / 16f, 20_000, 2, audio = false))
        val txt = PlanExport.checklist(listOf(ShotPlanner.build(src, Destinations.vertical, 10_000)))
        assertTrue(txt.startsWith("Posting checklist: ${Destinations.vertical.label} (2 shots"))
        assertTrue(txt.contains("[ ] Look at the framing: 1 shot cropped to 9:16"))
        assertTrue(txt.contains("[ ] 1 shot without sound"))
        assertTrue(txt.contains("[ ] Write the caption"))
        val body = txt.lines().filter { it.isNotBlank() }.drop(1)
        assertTrue(body.all { it.startsWith("[ ] ") })
    }

    @Test fun checklistAlsoFlagsClipsWhoseSoundIsUnknown() {
        // Android reports a clip with no audio track as "unknown", not as silent, so both must reach the checklist.
        val src = listOf(clip("a", 9f / 16f, 20_000, 1, audio = null), clip("b", 9f / 16f, 20_000, 2, audio = false), clip("c", 9f / 16f, 20_000, 3, audio = true))
        val plan = ShotPlanner.build(src, Destinations.vertical, 60_000)
        assertEquals(3, plan.rows.size)
        assertEquals(setOf("unknown", "silent", "keep"), plan.rows.map { it.audio }.toSet())
        assertTrue(PlanExport.checklist(listOf(plan)).contains("[ ] 2 shots without sound, or with sound that could not be checked"))
    }

    @Test fun checklistRepeatsThePlannersWarnings() {
        val txt = PlanExport.checklist(listOf(ShotPlanner.build(listOf(clip("a", 9f / 16f, 3_000, 1)), Destinations.vertical, 30_000)))
        assertTrue(txt.contains("[ ] Planner note: Short by 27"))
        assertFalse(txt.contains("without sound"))
    }

    // ---- dates

    @Test fun dateWindowAndParsing() {
        assertTrue(DateLogic.matches(5, null, null))
        assertFalse("unknown date never matches a real window", DateLogic.matches(null, 1, null))
        assertTrue(DateLogic.matches(5, 1, 9)); assertFalse(DateLogic.matches(10, 1, 9))
        assertEquals(1_769_817_600_000L, DateLogic.parseDay("2026-01-31", false))
        assertEquals(86_399_999L, DateLogic.parseDay("2026-01-31", true)!! - DateLogic.parseDay("2026-01-31", false)!!)
        assertNull(DateLogic.parseDay("2026-02-30", false)); assertNull(DateLogic.parseDay("tomorrow", false))
    }
}
