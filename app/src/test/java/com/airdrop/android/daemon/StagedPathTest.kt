package com.airdrop.android.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StagedPathTest {
    private val data = "/data/user/0/com.owly.android"

    @Test fun mapsTheAppsOwnStagedFile() {
        assertEquals(
            "$data/cache/outgoing/abc/0/IMG_0001.HEIC",
            stagedPath(data, listOf("outgoing", "abc", "0", "IMG_0001.HEIC"))?.path,
        )
    }

    @Test fun refusesAnythingThatCouldLeaveTheDirectory() {
        assertNull(stagedPath(data, listOf("outgoing", "..", "0", "x")))
        assertNull(stagedPath(data, listOf("outgoing", "abc", ".", "x")))
        assertNull(stagedPath(data, listOf("outgoing", "abc", "0", "")))
        assertNull(stagedPath(data, listOf("outgoing", "abc", "0", "a/b")))
    }

    @Test fun refusesOtherShapes() {
        assertNull(stagedPath(data, listOf("files", "abc", "0", "x")))
        assertNull(stagedPath(data, listOf("outgoing", "abc", "x")))
        assertNull(stagedPath(data, listOf("outgoing", "abc", "0", "x", "y")))
    }
}
