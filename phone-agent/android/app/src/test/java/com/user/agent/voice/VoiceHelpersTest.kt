package com.user.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceHelpersTest {
    private fun stopsAt(d: SilenceDetector, levels: List<Float>) = levels.indexOfFirst { d.add(it) } + 1

    @Test fun stopsAfterSpeechThenQuiet() {
        val d = SilenceDetector()
        assertEquals(17, stopsAt(d, List(2) { 0.002f } + List(3) { 0.2f } + List(30) { 0.002f }))
        assertTrue(d.heardSpeech)
    }

    @Test fun givesUpWhenNobodySpeaks() {
        val d = SilenceDetector()
        assertEquals(50, stopsAt(d, List(80) { 0.002f }))
        assertFalse(d.heardSpeech)
    }

    @Test fun splitsIntoSentences() {
        assertEquals(listOf("Good morning.", "Class at 9!"), splitSentences("Good morning. Class at 9!"))
        assertEquals(listOf("aaa bbb", "ccc"), splitSentences("aaa bbb ccc", max = 8))
        assertEquals(emptyList<String>(), splitSentences("  "))
    }
}
