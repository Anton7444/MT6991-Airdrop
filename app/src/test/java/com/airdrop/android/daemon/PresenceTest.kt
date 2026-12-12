package com.airdrop.android.daemon

import com.airdrop.android.daemon.Presence.Knock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceTest {
    private val a = "aa:bb:cc:dd:ee:01"
    private val b = "aa:bb:cc:dd:ee:02"

    @Test fun nothingIsHiddenUntilSomeKnockIsAnswered() {
        val p = Presence()
        repeat(20) { p.record(a, Knock.Unreachable, it.toLong()) }
        assertTrue(p.absent().isEmpty())
        // The first answer anywhere proves the prober works; the silent device goes at once.
        assertTrue(p.record(b, Knock.Open, 100))
        assertEquals(setOf(a), p.absent())
    }

    @Test fun threeTimeoutsHideAGhost() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        assertFalse(p.record(a, Knock.Timeout, 1))
        assertFalse(p.record(a, Knock.Timeout, 2))
        assertTrue(p.record(a, Knock.Timeout, 3))
        assertEquals(setOf(a), p.absent())
    }

    @Test fun anAnswerBringsItBackAtOnce() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        repeat(3) { p.record(a, Knock.Timeout, it.toLong()) }
        assertTrue(p.record(a, Knock.Open, 10))
        assertTrue(p.absent().isEmpty())
    }

    @Test fun refusalsHideOnlyAfterALongRun() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        repeat(Presence.ANY_MISSES - 1) { p.record(a, Knock.Refused, it.toLong()) }
        assertTrue(p.absent().isEmpty())
        p.record(a, Knock.Refused, 99)
        assertEquals(setOf(a), p.absent())
    }

    @Test fun aRefusalBetweenTimeoutsResetsTheHardCount() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        p.record(a, Knock.Timeout, 1); p.record(a, Knock.Timeout, 2)
        p.record(a, Knock.Refused, 3)
        p.record(a, Knock.Timeout, 4)
        assertTrue(p.absent().isEmpty())
    }

    @Test fun aDeviceBeingSentToIsNeverHidden() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        repeat(10) { p.record(a, Knock.Timeout, it.toLong(), protectedMacs = setOf(a)) }
        assertTrue(p.absent().isEmpty())
    }

    @Test fun unlistedDevicesAreForgotten() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        repeat(3) { p.record(a, Knock.Timeout, it.toLong()) }
        p.retain(listOf(b))
        assertTrue(p.absent().isEmpty())
        p.record(a, Knock.Timeout, 5)
        assertTrue(p.absent().isEmpty())
    }

    @Test fun macsMatchWhateverTheirCase() {
        val p = Presence()
        p.record(b, Knock.Open, 0)
        repeat(3) { p.record(a.uppercase(), Knock.Timeout, it.toLong()) }
        assertEquals(setOf(a), p.absent())
    }
}
