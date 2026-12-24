package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTest {
    @Test fun srtWithByteOrderMarkWindowsLineEndingsTagsAndTwoLineText() {
        val srt = "\uFEFF1\r\n00:00:01,000 --> 00:00:03,500\r\nHello <i>there</i> &amp; welcome\r\n\r\n2\r\n00:00:04,000 --> 00:00:06,250\r\n{\\an8}Two lines\r\nof text\r\n"
        val p = SubtitleParser.parse(SubtitleParser.decode(srt.toByteArray(Charsets.UTF_8)))
        assertEquals(listOf(Cue(1000, 3500, "Hello there & welcome"), Cue(4000, 6250, "Two lines of text")), p.cues)
        assertEquals(0, p.skipped); assertFalse(p.truncated)
    }

    @Test fun webVttSkipsHeaderNotesAndIdentifiersAndKeepsShortTimes() {
        val vtt = "WEBVTT\n\nNOTE a comment\n\nintro\n00:01.000 --> 00:02.500 align:start position:10%\n<v Roy>First line</v>\n\n00:00:03.000 --> 00:00:04.000\nSecond\n"
        val p = SubtitleParser.parse(vtt)
        assertEquals(listOf(Cue(1000, 2500, "First line"), Cue(3000, 4000, "Second")), p.cues)
        assertEquals(0, p.skipped)
    }

    @Test fun hindiEnglishAndMixedLinesSurviveAndAreSearchable() {
        val srt = "1\n00:00:00,500 --> 00:00:02,000\nनमस्ते दोस्तों, welcome back\n\n2\n00:00:02,500 --> 00:00:04,000\nआज हम Manali चलेंगे\n"
        val cues = SubtitleParser.parse(srt).cues
        assertEquals("नमस्ते दोस्तों, welcome back", cues[0].text)
        assertEquals("आज हम Manali चलेंगे", cues[1].text)
        assertTrue(TranscriptSearch.matches(cues[1].text, TranscriptSearch.words("manali")))
        assertTrue(TranscriptSearch.matches(cues[1].text, TranscriptSearch.words("आज हम")))
        assertTrue(TranscriptSearch.matches(cues[0].text, TranscriptSearch.words("WELCOME नमस्ते")))
        assertFalse(TranscriptSearch.matches(cues[1].text, TranscriptSearch.words("welcome")))
    }

    @Test fun malformedBlocksAreSkippedAndCounted() {
        val srt = "1\n00:00:05,000 --> 00:00:04,000\nbackwards\n\n2\noops --> 00:00:04,000\nbad start\n\n3\n00:00:06,000 --> 00:00:07,000\n\n4\n00:00:08,000 --> 00:00:09,000\ngood\n"
        val p = SubtitleParser.parse(srt)
        assertEquals(listOf(Cue(8000, 9000, "good")), p.cues)
        assertEquals(3, p.skipped)
    }

    @Test fun aMissingBlankLineBetweenCuesDoesNotSwallowTheNextOne() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nfirst\n2\n00:00:03,000 --> 00:00:04,000\nsecond\n"
        assertEquals(listOf(Cue(1000, 2000, "first"), Cue(3000, 4000, "second")), SubtitleParser.parse(srt).cues)
    }

    @Test fun cuesComeBackInTimeOrder() {
        val srt = "00:00:09,000 --> 00:00:10,000\nlate\n\n00:00:01,000 --> 00:00:02,000\nearly\n"
        assertEquals(listOf("early", "late"), SubtitleParser.parse(srt).cues.map { it.text })
    }

    @Test fun timesInEveryWrittenForm() {
        assertEquals(1500L, SubtitleParser.parseTime("00:00:01,5"))
        assertEquals(62003L, SubtitleParser.parseTime("01:02.003"))
        assertEquals(3723004L, SubtitleParser.parseTime("1:02:03,004"))
        assertNull(SubtitleParser.parseTime("00:60:00,000"))
        assertNull(SubtitleParser.parseTime("00:00:60,000"))
        assertNull(SubtitleParser.parseTime("00:00:01"))
        assertNull(SubtitleParser.parseTime("12"))
        assertNull(SubtitleParser.parseTime(""))
    }

    @Test fun lineLimitStopsAndSaysSo() {
        fun file(n: Int) = StringBuilder().also { sb -> for (i in 0 until n) sb.append("00:00:00,000 --> 00:00:01,000\nline $i\n\n") }.toString()
        val over = SubtitleParser.parse(file(SubtitleParser.MAX_CUES + 5))
        assertEquals(SubtitleParser.MAX_CUES, over.cues.size); assertTrue(over.truncated)
        val exact = SubtitleParser.parse(file(SubtitleParser.MAX_CUES))
        assertEquals(SubtitleParser.MAX_CUES, exact.cues.size); assertFalse(exact.truncated)
    }

    @Test fun veryLongTextIsCut() {
        val p = SubtitleParser.parse("00:00:01,000 --> 00:00:02,000\n" + "x".repeat(900) + "\n")
        assertEquals(SubtitleParser.MAX_TEXT, p.cues[0].text.length)
    }

    @Test fun emptyAndUnrelatedTextGiveNothing() {
        assertTrue(SubtitleParser.parse("").cues.isEmpty())
        assertTrue(SubtitleParser.parse("just some notes\nnothing timed here").cues.isEmpty())
    }

    @Test fun decodeUnderstandsUtf16WithAByteOrderMark() {
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hi".toByteArray(Charsets.UTF_16LE)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "hi".toByteArray(Charsets.UTF_16BE)
        assertEquals("hi", SubtitleParser.decode(le)); assertEquals("hi", SubtitleParser.decode(be))
        assertEquals("hi", SubtitleParser.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hi".toByteArray()))
    }

    @Test fun aLineBecomesAMomentOfAtLeastOneSecondInsideTheClip() {
        val short = Cue(1000, 1300, "x")
        assertEquals(1000L to 2000L, SubtitleParser.momentRange(short, null))
        assertEquals(1000L to 1500L, SubtitleParser.momentRange(short, 1500))
        assertEquals(1000L to 5000L, SubtitleParser.momentRange(Cue(1000, 5000, "y"), 60_000))
    }

    @Test fun searchWordsAreTrimmedLoweredAndLimited() {
        assertEquals(listOf("hello", "world"), TranscriptSearch.words("  Hello   WORLD "))
        assertEquals(TranscriptSearch.MAX_WORDS, TranscriptSearch.words("a b c d e f g").size)
        assertTrue(TranscriptSearch.words("   ").isEmpty())
        assertTrue(TranscriptSearch.matches("Hello big World", listOf("hello", "world")))
        assertFalse(TranscriptSearch.matches("anything", emptyList()))
    }

    @Test fun likePatternsAreEscaped() = assertEquals("50\\%\\_off\\\\", TranscriptSearch.likeEscape("50%_off\\"))
}
