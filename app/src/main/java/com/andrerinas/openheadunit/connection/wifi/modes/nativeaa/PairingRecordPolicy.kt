package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

/**
 * When this unit must be advertising the Android Auto record because a phone may be pairing.
 *
 * A phone reads this unit's service records once, at bonding, and Android Auto decides from that
 * cache whether this is a wireless head unit. A Redmi Note 13 5G paired with an SM-T290 two seconds
 * before the native listeners came back up (bonded 01:22:37, records up 01:22:39), cached a unit
 * with no Android Auto record, and logged `AAW status (NOT_SUPPORTED)` from then on, through cleared
 * app data and every wake poke. Those listeners go down with the wireless mode, which happens for
 * many reasons (a settings save, the settings screen, a mode restart), so the gap is not rare.
 *
 * The answer is a pairing window: opened by the signals that come before the phone's own service
 * discovery, and held long enough after the bond for it to finish. Inside it, whoever is not the
 * native listener holds the record in its place. Pure, so the window can be tested without a radio.
 */
object PairingRecordPolicy {

    /** What the Bluetooth stack just told us. */
    enum class Signal {
        /** The unit became discoverable: somebody is about to pair something with it. */
        DISCOVERABLE,
        /** A bond started. The phone's service discovery follows the user's confirmation. */
        BONDING,
        /** A bond completed. The phone's service discovery runs now, and some phones repeat it. */
        BONDED,
        /** Anything else: discoverability ending, a bond removed or failed. Changes nothing. */
        OTHER,
    }

    /** Covers a user walking to the phone, finding the unit in its list and confirming the code. */
    const val DISCOVERABLE_SPAN_MS = 180_000L

    /** Covers a numeric comparison the user is slow to confirm on both screens. */
    const val BONDING_SPAN_MS = 120_000L

    /** Covers the phone's service discovery after the bond and Android Auto's first look at it. */
    const val BONDED_SPAN_MS = 90_000L

    /**
     * The end of the window after [signal] arrives at [now]. A signal only ever extends the window:
     * discoverability ending in the middle of a bond must not close it under the phone.
     */
    fun windowEnd(now: Long, currentEnd: Long, signal: Signal): Long {
        val span = when (signal) {
            Signal.DISCOVERABLE -> DISCOVERABLE_SPAN_MS
            Signal.BONDING -> BONDING_SPAN_MS
            Signal.BONDED -> BONDED_SPAN_MS
            Signal.OTHER -> return currentEnd
        }
        return maxOf(currentEnd, now + span)
    }

    /**
     * Whether the stand-in must hold the record now.
     *
     * Never alongside the native listener, which serves the same UUID and must be the one a phone
     * reaches; and only where the native mode runs over this unit's own radio, because an external
     * module carries the phone's bond on a chip whose records this app does not publish.
     */
    fun shouldHold(
        now: Long,
        windowEnd: Long,
        nativeListenerHolds: Boolean,
        nativeOverOwnRadio: Boolean,
    ): Boolean = nativeOverOwnRadio && !nativeListenerHolds && now < windowEnd
}
