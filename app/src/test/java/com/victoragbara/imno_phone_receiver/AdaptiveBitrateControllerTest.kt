package com.victoragbara.imno_phone_receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class AdaptiveBitrateControllerTest {

    @Test
    fun backsOffOnCongestionAndRecoversWithHysteresis() {
        val clock = AtomicLong(10_000L)
        val abr = AdaptiveBitrateController(nowMs = { clock.get() })

        assertEquals(AdaptiveBitrateController.Tier.HIGH, abr.currentProfile().tier)

        // Single mild RTT sample does not prematurely downgrade
        assertNull(abr.onRttSample(55.0))
        clock.addAndGet(1_000L)
        // Second consecutive mild RTT sample steps down HIGH -> MEDIUM
        val med = abr.onRttSample(60.0)
        assertNotNull(med)
        assertEquals(AdaptiveBitrateController.Tier.MEDIUM, med!!.tier)
        assertEquals(50, med.jpegQuality)
        assertEquals(95L, med.minIntervalMs)

        // Severe RTT spike immediately steps down MEDIUM -> LOW
        clock.addAndGet(1_000L)
        val low = abr.onRttSample(260.0)
        assertNotNull(low)
        assertEquals(AdaptiveBitrateController.Tier.LOW, low!!.tier)
        assertEquals(35, low.jpegQuality)
        assertEquals(135L, low.minIntervalMs)

        // Clean samples during recovery hold window must not immediately oscillate back up
        clock.addAndGet(1_000L)
        assertNull(abr.onRttSample(10.0))
        clock.addAndGet(1_000L)
        assertNull(abr.onRttSample(10.0))

        // After quiet hold window + sustained clean RTT streak, steps up LOW -> MEDIUM -> HIGH
        clock.addAndGet(5_000L)
        var recoveredMed: AdaptiveBitrateController.StreamProfile? = null
        repeat(8) {
            clock.addAndGet(1_000L)
            abr.onRttSample(10.0)?.let { recoveredMed = it }
        }
        assertNotNull(recoveredMed)
        assertEquals(AdaptiveBitrateController.Tier.MEDIUM, recoveredMed!!.tier)

        var recoveredHigh: AdaptiveBitrateController.StreamProfile? = null
        repeat(8) {
            clock.addAndGet(1_000L)
            abr.onRttSample(8.0)?.let { recoveredHigh = it }
        }
        assertNotNull(recoveredHigh)
        assertEquals(AdaptiveBitrateController.Tier.HIGH, recoveredHigh!!.tier)
    }

    @Test
    fun frameStallsTriggerBackoffAndDisablingAbrRestoresHighProfile() {
        val clock = AtomicLong(20_000L)
        val abr = AdaptiveBitrateController(nowMs = { clock.get() })

        // Normal ~15 FPS arrival
        assertNull(abr.onFrameArrival())
        clock.addAndGet(66L)
        assertNull(abr.onFrameArrival())

        // 420 ms stall -> steps down to MEDIUM
        clock.addAndGet(420L)
        val afterFirstStall = abr.onFrameArrival()
        assertNotNull(afterFirstStall)
        assertEquals(AdaptiveBitrateController.Tier.MEDIUM, afterFirstStall!!.tier)

        // Second stall within 6s window -> steps down to LOW
        clock.addAndGet(900L)
        val afterBurstStall = abr.onFrameArrival()
        assertNotNull(afterBurstStall)
        assertEquals(AdaptiveBitrateController.Tier.LOW, afterBurstStall!!.tier)

        // Turning ABR off for Part D A/B baseline cleanly resets to HIGH
        val disabledProfile = abr.setEnabled(false)
        assertNotNull(disabledProfile)
        assertEquals(AdaptiveBitrateController.Tier.HIGH, disabledProfile!!.tier)
        assertEquals(72, disabledProfile.jpegQuality)
        assertEquals(66L, disabledProfile.minIntervalMs)
        assertNull(abr.onRttSample(500.0))
    }
}
