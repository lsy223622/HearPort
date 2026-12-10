package com.hearport.android

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmPlayoutTest {
    @Test fun emptyQueueAfterCaptureBurstDoesNotSkipTheNextBlockEarly() {
        val clock = PcmPlayoutClock(5, 19)
        val firstCapture = 1_000_000_000L
        val now = firstCapture + 6_000_000L
        repeat(4) { index ->
            clock.advance(now, firstCapture + index * 2_500_000L + 19_000_000L)
        }
        assertEquals(10_000_000L, clock.missingWait(now))
        assertEquals(0L, clock.missingWait(now + 10_000_000L))
        clock.advance(now + 10_000_000L)
        assertEquals(2_500_000L, clock.missingWait(now + 10_000_000L))
    }

    @Test fun missingBlockStartsFromThePreviousStereoEndpointAndFadesToSilence() {
        val previous = FloatArray(240)
        previous[238] = .75f
        previous[239] = -.5f
        val gap = pcmGap(previous)
        assertEquals(.75f, gap[0], 0f)
        assertEquals(-.5f, gap[1], 0f)
        assertEquals(0f, gap[238], 0f)
        assertEquals(0f, gap[239], 0f)
        val restored = fadeInPcm(FloatArray(240) { if (it % 2 == 0) .75f else -.5f })
        assertEquals(0f, restored[0], 0f)
        assertEquals(0f, restored[1], 0f)
        assertEquals(.75f, restored[238], 0f)
        assertEquals(-.5f, restored[239], 0f)
    }
}
