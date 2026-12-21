package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class DecoderPolicyTest {
    private data class Candidate(val name: String, val software: Boolean)
    private val candidates = listOf(Candidate("vendor", false), Candidate("c2.android", true), Candidate("vendor2", false))

    @Test fun automaticKeepsDeviceRanking() {
        assertEquals(candidates, DecoderPolicy.order(candidates, DecoderMode.AUTO) { it.software })
        assertEquals(DecoderMode.AUTO, DecoderPolicy.videoMode(DecoderMode.AUTO, episode = false))
    }

    @Test fun episodesPreferKnownHardwareAndRetainAllFallbacks() {
        val input = listOf("software", "unknown", "hw1", "hw2", "unknown2")
        val mode = DecoderPolicy.videoMode(DecoderMode.AUTO, episode = true)
        assertEquals(listOf("hw1", "hw2", "unknown", "unknown2", "software"),
            DecoderPolicy.order(input, mode, { it.startsWith("hw") }) { it == "software" })
        assertEquals(DecoderMode.SOFTWARE, DecoderPolicy.videoMode(DecoderMode.SOFTWARE, episode = true))
        assertEquals(DecoderMode.HARDWARE, DecoderPolicy.videoMode(DecoderMode.HARDWARE, episode = true))
    }

    @Test fun softwarePreferenceKeepsHardwareAsFallback() {
        val result = DecoderPolicy.order(candidates, DecoderMode.SOFTWARE) { it.software }
        assertEquals(listOf("c2.android", "vendor", "vendor2"), result.map { it.name })
        assertEquals(candidates.size, result.size)
    }

    @Test fun hardwarePreferenceIsStableAndEmptySafe() {
        assertEquals(listOf("vendor", "vendor2", "c2.android"), DecoderPolicy.order(candidates, DecoderMode.HARDWARE) { it.software }.map { it.name })
        assertTrue(DecoderPolicy.order(emptyList<Candidate>(), DecoderMode.HARDWARE) { it.software }.isEmpty())
    }
}
