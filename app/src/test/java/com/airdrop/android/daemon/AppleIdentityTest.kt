package com.airdrop.android.daemon

import org.junit.Assert.assertEquals
import org.junit.Test

class AppleIdentityTest {
    @Test fun scopedAddressMergesWithDaemonPeer() {
        assertEquals("00:11:22:33:44:55", AppleIdentity.macOf("fe80::211:22ff:fe33:4455%awdl0"))
    }

    @Test fun privateAddressIsKept() {
        assertEquals("fe80::1", AppleIdentity.macOf("fe80::1"))
    }

    @Test fun fileNameIsOneArgument() {
        assertEquals("'a b'", AppleIdentity.quote("a b"))
    }
}
