package com.airdrop.android.daemon

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiveModeTest {
    @Test fun shareSyncRequiresOptInAndIndependentRadio() {
        assertEquals(false, ReceivePolicy.syncShare(false, true))
        assertEquals(false, ReceivePolicy.syncShare(false, false))
        assertEquals(false, ReceivePolicy.syncShare(true, false))
        assertEquals(true, ReceivePolicy.syncShare(true, true))
    }

    @Test fun receivingFollowsModeAndIdentity() {
        assertEquals(false, ReceivePolicy.receiving(ReceiveMode.Off, true))
        assertEquals(false, ReceivePolicy.receiving(ReceiveMode.ContactsOnly, false))
        assertEquals(true, ReceivePolicy.receiving(ReceiveMode.ContactsOnly, true))
        assertEquals(true, ReceivePolicy.receiving(ReceiveMode.Everyone, false))
    }

    @Test fun radioRunsForSendsEvenWhenNotReceiving() {
        assertEquals(false, ReceivePolicy.radioOn(ReceiveMode.Off, false, sending = false))
        assertEquals(true, ReceivePolicy.radioOn(ReceiveMode.Off, false, sending = true))
        assertEquals(true, ReceivePolicy.radioOn(ReceiveMode.Everyone, false, sending = false))
    }

    @Test fun everyoneExpiresToContactsOnly() {
        val until = 1_000_000L
        assertEquals(ReceiveMode.Everyone, ReceivePolicy.effective(ReceiveMode.Everyone, until, until - 1))
        assertEquals(ReceiveMode.ContactsOnly, ReceivePolicy.effective(ReceiveMode.Everyone, until, until))
        assertEquals(ReceiveMode.Off, ReceivePolicy.effective(ReceiveMode.Off, until, until + 5))
        assertEquals(500L, ReceivePolicy.everyoneLeft(ReceiveMode.Everyone, until, until - 500))
        assertEquals(0L, ReceivePolicy.everyoneLeft(ReceiveMode.ContactsOnly, until, 0))
    }

    @Test fun parse() {
        assertEquals(ReceiveMode.ContactsOnly, ReceivePolicy.parse("ContactsOnly"))
        assertEquals(null, ReceivePolicy.parse("bogus"))
        assertEquals(null, ReceivePolicy.parse(null))
    }

    @Test fun onlyNewShareChoicesChangeAirDrop() {
        assertEquals(null, ReceivePolicy.followChange(-1, 1))
        assertEquals(null, ReceivePolicy.followChange(1, 1))
        assertEquals(ReceiveMode.Off, ReceivePolicy.followChange(1, 0))
        assertEquals(ReceiveMode.Everyone, ReceivePolicy.followChange(0, 1))
        assertEquals(ReceiveMode.ContactsOnly, ReceivePolicy.followChange(2, 2, force = true))
        assertEquals(null, ReceivePolicy.followChange(1, -1))
        assertEquals(ReceiveMode.ContactsOnly, ReceivePolicy.fromShareValue(2))
        assertEquals(null, ReceivePolicy.fromShareValue(-1))
    }
}
