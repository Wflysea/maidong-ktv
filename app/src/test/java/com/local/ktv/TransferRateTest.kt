package com.local.ktv

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferRateTest {
    @Test fun rateDropsOldSamplesAndReturnsToZero() {
        val rate = TransferRate()
        assertEquals(0L, rate.bytesPerSecond(0))
        rate.record(3000, 0)
        assertEquals(3000L, rate.bytesPerSecond(1_000_000_000L))
        rate.record(6000, 2_000_000_000L)
        assertEquals(2000L, rate.bytesPerSecond(3_000_000_000L))
        assertEquals(0L, rate.bytesPerSecond(5_000_000_000L))
    }
}
