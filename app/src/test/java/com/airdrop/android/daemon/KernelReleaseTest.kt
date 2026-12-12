package com.airdrop.android.daemon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelReleaseTest {
    @Test fun acceptsBothBuildIds() {
        assertTrue(RadioInstaller.matchesKernelRelease("6.6.118-android15-8-o-g958f1e2e0ae5-4k"))
        assertTrue(RadioInstaller.matchesKernelRelease("6.6.118-android15-8-g9bc34d5b0c79-abogki537459655-4k"))
    }

    @Test fun rejectsOtherReleasesAndPageSizes() {
        for (release in listOf("6.6.118-android15-80-test-4k", "6.6.119-android15-8-test-4k",
            "6.6.118-android15-8-test-16k", "6.6.118-android15-8--4k", "")) {
            assertFalse(release, RadioInstaller.matchesKernelRelease(release))
        }
    }
}
