package com.airdrop.android.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveDirsTest {
    @Test fun defaultIsDownloadAirDrop() {
        assertEquals("Download/AirDrop", SaveDirs.DEFAULT)
        assertEquals("Download/Owly", SaveDirs.STAGING)
    }

    @Test fun classifiesMedia() {
        assertTrue(SaveDirs.isMedia("IMG_0001.HEIC"))
        assertTrue(SaveDirs.isMedia("clip.mov"))
        assertFalse(SaveDirs.isMedia("report.pdf"))
        assertFalse(SaveDirs.isMedia("noext"))
    }

    @Test fun cleansFolders() {
        assertEquals("DCIM/AirDrop", SaveDirs.clean("/DCIM/AirDrop/"))
        assertEquals("Download/My Files", SaveDirs.clean("Download/My Files"))
        assertNull(SaveDirs.clean("../etc"))
        assertNull(SaveDirs.clean("DCIM//x"))
        assertNull(SaveDirs.clean("it's"))
        assertNull(SaveDirs.clean(""))
    }

    @Test fun readsTreeIds() {
        assertEquals("DCIM/AirDrop", SaveDirs.fromTreeId("primary:DCIM/AirDrop"))
        assertNull(SaveDirs.fromTreeId("1234-ABCD:DCIM"))
        assertNull(SaveDirs.fromTreeId("primary:"))
    }

    @Test fun relativePaths() {
        assertEquals("Download/Owly/a.jpg", SaveDirs.relative("/data/media/0/Download/Owly/a.jpg"))
        assertEquals("DCIM/AirDrop/a.jpg", SaveDirs.relative("/storage/emulated/0/DCIM/AirDrop/a.jpg"))
        assertEquals("Download/a", SaveDirs.relative("/sdcard/Download/a"))
        assertNull(SaveDirs.relative("/data/local/tmp/x"))
    }
}

class WifiBandTest {
    @Test fun dualWifiAndActualChannelOverrideStaleProfile() {
        val radios = RadioInstaller.parseRadios("W 2437\nS 5240\nC 149\nE /data/adb/o13/profiles/6/owly")
        assertEquals(2437, radios.wifiMhz)
        assertEquals(5240, radios.secondaryMhz)
        assertEquals(149, radios.airdropChannel)
        assertEquals(true, WifiBand.conflicts(radios.secondaryMhz, radios.airdropChannel))
        assertEquals(0, RadioInstaller.parseRadios("W 5240\nC 149").airdropChannel)
        assertEquals(6, RadioInstaller.parseRadios("W 5240\nE /profiles/6/owly").airdropChannel)
    }

    @Test fun channels() {
        assertEquals(6, WifiBand.channelOf(2437))
        assertEquals(36, WifiBand.channelOf(5180))
        assertEquals(2, WifiBand.channelOf(5935))
        assertEquals(1, WifiBand.channelOf(5955))
        assertEquals(0, WifiBand.channelOf(5940))
        assertEquals(149, WifiBand.channelOf(5745))
        assertEquals(0, WifiBand.channelOf(0))
    }

    @Test fun onlyDifferentChannelsOnTheSameBandConflict() {
        for (mhz in listOf(5180, 5240, 5500)) {
            assertEquals(true, WifiBand.conflicts(mhz, 149))
            assertEquals(false, WifiBand.conflicts(mhz, 6))
        }
        // The same 80 MHz block needs no channel hop.
        for (mhz in listOf(5180, 5220, 5240)) assertEquals(false, WifiBand.conflicts(mhz, 44))
        for (mhz in listOf(5745, 5805)) assertEquals(false, WifiBand.conflicts(mhz, 149))
        assertEquals(true, WifiBand.conflicts(5745, 44))
        assertEquals(44, RadioInstaller.parseRadios("W 5240\nE /data/adb/o13/profiles/44/owly").airdropChannel)
        for (mhz in listOf(2412, 2462)) {
            assertEquals(true, WifiBand.conflicts(mhz, 6))
            assertEquals(false, WifiBand.conflicts(mhz, 149))
        }
        for (mhz in listOf(0, 2437, 5745, 5955)) {
            assertEquals(false, WifiBand.conflicts(mhz, 6))
            assertEquals(false, WifiBand.conflicts(mhz, 149))
        }
    }
}
