package com.airdrop.android.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryHoldsTest {
    @Test fun shareSheetClosingKeepsMainScreenDiscovery() {
        val h = DiscoveryHolds()
        h.hold("discover"); h.hold("share-sheet")
        assertFalse(h.release("share-sheet"))
        assertTrue(h.release("discover"))
    }

    @Test fun mainScreenResumingBeforeShareSheetIsDestroyed() {
        // Activity order: the main screen resumes, then the share sheet is destroyed.
        val h = DiscoveryHolds()
        h.hold("share-sheet")
        h.hold("discover")
        assertFalse(h.release("share-sheet"))
        assertFalse(h.isEmpty())
    }

    @Test fun repeatedOpenAndCloseNeverLeaksAHold() {
        val h = DiscoveryHolds()
        repeat(50) {
            h.hold("discover"); h.hold("share-sheet"); h.hold("share-sheet")
            h.release("share-sheet"); h.release("discover")
        }
        assertTrue(h.isEmpty())
        assertTrue(h.release("discover")) // releasing again is harmless
    }

    @Test fun airDropOffStopsEveryone() {
        val h = DiscoveryHolds()
        h.hold("discover"); h.hold("share-sheet")
        assertEquals(listOf("discover", "share-sheet"), h.clear())
        assertTrue(h.isEmpty())
    }

    @Test fun oneSideCannotStopTheOthersDaemonDiscovery() {
        assertFalse(mayStopDaemonDiscovery(otherSideWants = true))
        assertTrue(mayStopDaemonDiscovery(otherSideWants = false))
    }

    @Test fun concurrentHoldsAndReleasesStayConsistent() {
        val h = DiscoveryHolds()
        val threads = (0 until 8).map { t ->
            Thread { repeat(1000) { h.hold("s$t"); h.release("s$t") } }
        }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        assertTrue(h.isEmpty())
    }
}
