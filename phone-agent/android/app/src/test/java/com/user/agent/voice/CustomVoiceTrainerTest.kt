package com.user.agent.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomVoiceTrainerTest {

    @Test
    fun wavRoundTripMonoPcm16() {
        val input = ShortArray(480) { i -> ((i * 137) % 10000 - 5000).toShort() }
        val bytes = CustomVoiceTrainer.encodeWavPcm16(input, 24_000)
        val decoded = CustomVoiceTrainer.decodeWavPcm16(bytes)
        assertNotNull(decoded)
        assertEquals(24_000, decoded!!.second)
        assertArrayEquals(input, decoded.first)
    }

    @Test
    fun resampleChangesLengthProportionally() {
        val input = ShortArray(16_000) { 1000 }
        val resampled = CustomVoiceTrainer.resampleLinear(input, 16_000, 24_000)
        assertEquals(24_000, resampled.size)
        assertTrue(resampled.all { it in 995..1005 })
    }

    @Test
    fun trimsLeadingAndTrailingSilence() {
        val rate = 24_000
        val silent = ShortArray(rate) { 0 }
        val speech = ShortArray(rate) { 4000 }
        val combined = silent + speech + silent
        val trimmed = CustomVoiceTrainer.trimSilence(combined, rate)
        assertTrue("Expected trimmed audio < combined", trimmed.size < combined.size)
        assertTrue("Expected speech preserved", trimmed.size >= rate)
    }
}
