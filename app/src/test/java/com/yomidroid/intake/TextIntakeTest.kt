package com.yomidroid.intake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextIntakeTest {

    @Test fun analyzeActionParsesAllFields() {
        val r = TextIntake.parse(
            TextIntake.ACTION_ANALYZE, "  今日は雨が降っている。 ", source = " 13 Sentinels ", speaker = "鞍部",
            sourcePackage = "app.hookerino"
        )!!
        assertEquals("今日は雨が降っている。", r.text)
        assertEquals("13 Sentinels", r.source)
        assertEquals("鞍部", r.speaker)
        assertEquals("app.hookerino", r.sourcePackage)
        assertEquals(TextIntake.VIA_ANALYZE, r.via)
    }

    @Test fun sendAndProcessTextAreAccepted() {
        assertEquals(TextIntake.VIA_SEND, TextIntake.parse("android.intent.action.SEND", "猫")!!.via)
        assertEquals(TextIntake.VIA_PROCESS_TEXT, TextIntake.parse("android.intent.action.PROCESS_TEXT", "猫")!!.via)
    }

    @Test fun unknownActionOrBlankTextIsRejected() {
        assertNull(TextIntake.parse("android.intent.action.MAIN", "猫"))
        assertNull(TextIntake.parse(null, "猫"))
        assertNull(TextIntake.parse(TextIntake.ACTION_ANALYZE, null))
        assertNull(TextIntake.parse(TextIntake.ACTION_ANALYZE, " \n　 \r\n "))
    }

    @Test fun blankLabelsBecomeNull() {
        val r = TextIntake.parse(TextIntake.ACTION_ANALYZE, "猫", source = "  ", speaker = "")!!
        assertNull(r.source)
        assertNull(r.speaker)
    }

    @Test fun normalizeTrimsLinesAndCollapsesBlankRuns() {
        assertEquals("「行こう」\n\nうん", TextIntake.normalizeText("　「行こう」\r\n\r\n\r\n  うん  "))
        assertEquals("一\n二", TextIntake.normalizeText("一\r二"))
    }

    @Test fun normalizeCapsLength() {
        val long = "あ".repeat(TextIntake.MAX_TEXT_LENGTH + 50)
        assertEquals(TextIntake.MAX_TEXT_LENGTH, TextIntake.normalizeText(long)!!.length)
    }

    @Test fun labelIsSingleLine() {
        assertEquals("a b", TextIntake.normalizeLabel("a\nb"))
    }

    @Test fun duplicateWithinWindowIsNotRecorded() {
        val t = IncomingText("猫", source = "Game")
        assertTrue(TextIntake.shouldRecord(t, null, null, 0, 1_000))
        assertFalse(TextIntake.shouldRecord(t, "猫", "Game", 1_000, 3_000))
        assertTrue(TextIntake.shouldRecord(t, "猫", "Game", 1_000, 1_000 + TextIntake.DUPLICATE_WINDOW_MS + 1))
        assertTrue(TextIntake.shouldRecord(t, "犬", "Game", 1_000, 2_000))
        assertTrue(TextIntake.shouldRecord(t, "猫", "Other", 1_000, 2_000))
    }
}
