package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.PairingRecordPolicy.Signal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingRecordPolicyTest {

    private val now = 1_000_000L

    @Test
    fun `becoming discoverable opens the window`() {
        assertEquals(
            now + PairingRecordPolicy.DISCOVERABLE_SPAN_MS,
            PairingRecordPolicy.windowEnd(now, 0L, Signal.DISCOVERABLE)
        )
    }

    @Test
    fun `a bond starting opens the window`() {
        assertEquals(
            now + PairingRecordPolicy.BONDING_SPAN_MS,
            PairingRecordPolicy.windowEnd(now, 0L, Signal.BONDING)
        )
    }

    @Test
    fun `a completed bond keeps the window open for the phone's service discovery`() {
        assertEquals(
            now + PairingRecordPolicy.BONDED_SPAN_MS,
            PairingRecordPolicy.windowEnd(now, now + 1_000L, Signal.BONDED)
        )
    }

    @Test
    fun `a signal never shortens the window`() {
        val far = now + 10 * PairingRecordPolicy.DISCOVERABLE_SPAN_MS
        assertEquals(far, PairingRecordPolicy.windowEnd(now, far, Signal.BONDED))
    }

    @Test
    fun `discoverability ending in the middle of a bond does not close the window`() {
        val open = PairingRecordPolicy.windowEnd(now, 0L, Signal.BONDING)
        assertEquals(open, PairingRecordPolicy.windowEnd(now + 5_000L, open, Signal.OTHER))
    }

    @Test
    fun `the stand-in holds inside the window while the native listener is down`() {
        assertTrue(PairingRecordPolicy.shouldHold(now, now + 1L, nativeListenerHolds = false, nativeOverOwnRadio = true))
    }

    @Test
    fun `the stand-in never holds beside the native listener`() {
        assertFalse(PairingRecordPolicy.shouldHold(now, now + 1L, nativeListenerHolds = true, nativeOverOwnRadio = true))
    }

    @Test
    fun `the stand-in lets go when the window closes`() {
        assertFalse(PairingRecordPolicy.shouldHold(now, now, nativeListenerHolds = false, nativeOverOwnRadio = true))
    }

    @Test
    fun `an external module or another mode never gets the stand-in`() {
        assertFalse(PairingRecordPolicy.shouldHold(now, now + 1L, nativeListenerHolds = false, nativeOverOwnRadio = false))
    }
}
