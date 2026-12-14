package com.airdrop.android.daemon

import org.junit.Assert.*
import org.junit.Test

class NativeReceiveTest {
    private val receive = NativeReceive()

    @Test fun onlyIdleIndependentRadioYieldsWhileNativeTransferIsActive() {
        receive.signal(100, false)
        assertTrue(receive.shouldPauseRadio(101, true, true, false))
        assertFalse(receive.shouldPauseRadio(101, false, true, false))
        assertFalse(receive.shouldPauseRadio(101, true, false, false))
        assertFalse(receive.shouldPauseRadio(101, true, true, true))
        receive.signal(50000, false)
        assertTrue(receive.shouldPauseRadio(70000, true, true, false))
        receive.signal(75000, true)
        assertFalse(receive.shouldPauseRadio(77000, true, true, false))
    }

    @Test fun coversPhoneToTabletRetriesAndCardCleanup() {
        assertFalse(receive.active(0))
        receive.signal(0, false) // NFC
        receive.signal(2_149, false) // negotiation
        for (time in listOf(12_023L, 13_029L, 14_037L, 23_361L)) {
            assertTrue(receive.active(time))
        }
        receive.signal(23_382, true)
        assertEquals(2_000L, receive.remaining(23_382))
        assertTrue(receive.active(25_381))
        assertFalse(receive.active(25_382))
    }

    @Test fun staleBroadcastCannotEndNewReceiveOrRestartOldOne() {
        receive.signal(10, false)
        receive.signal(20, true)
        receive.signal(15, false)
        assertFalse(receive.active(2020))
        receive.signal(2100, false)
        receive.signal(20, true)
        assertTrue(receive.active(5000))
    }

    @Test fun missingFinishRecoversAfterLastSignal() {
        receive.signal(1, true)
        assertFalse(receive.active(2))
        receive.signal(50, false)
        receive.signal(5000, false)
        assertTrue(receive.active(60050))
        assertFalse(receive.active(65000))
        assertEquals(0L, receive.remaining(65001))
    }
}
