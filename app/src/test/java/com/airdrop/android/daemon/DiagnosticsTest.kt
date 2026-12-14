package com.airdrop.android.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    @Test fun redactsPersonalDetailsButKeepsThemTraceable() {
        val raw = "device list: 1 near: Anton's iPhone/aa:bb:cc:dd:ee:ff/iPhone17,1 at fe80::a8bb:ccff:fedd:eeff%awdl0 " +
            "from foo.bar@example.com +852 9123 4567 sent 12345678 bytes"
        val out = Redact.text(raw, listOf("Anton's iPhone"))
        assertFalse(out.contains("Anton"))
        assertFalse(out.contains("aa:bb:cc:dd:ee:ff"))
        assertFalse(out.contains("example.com"))
        assertFalse(out.contains("9123"))
        assertFalse(out.contains("fe80::a8bb"))
        assertTrue(out.contains("12345678 bytes"))
        assertTrue(out.contains("iPhone17,1"))
        assertTrue(out.contains(Redact.name("Anton's iPhone")))
        assertTrue(out.contains(Redact.mac("aa:bb:cc:dd:ee:ff")))
        assertEquals(Redact.mac("AA:BB:CC:DD:EE:FF"), Redact.mac("airdrop:aa:bb:cc:dd:ee:ff"))
        assertTrue(Redact.name("Someone's iPad Pro").startsWith("iPad#"))
        assertTrue(Redact.file("holiday.HEIC").endsWith(".HEIC"))
    }

    @Test fun timestampsAndVersionsSurvive() {
        val line = "12-12 10:11:12.345 I AirDrop: radio 1.0.11-mt6991 at 2026-11-21T23:13:27.955625Z"
        assertEquals(line, Redact.text(line))
    }

    @Test fun mediaPathsMapToWhatRootReads() {
        assertEquals("/data/media/0/DCIM/Camera/a.jpg", mediaRootPath("/storage/emulated/0/DCIM/Camera/a.jpg"))
        assertEquals("/data/media/10/Download/b.mp4", mediaRootPath("/storage/emulated/10/Download/b.mp4"))
        assertEquals("/data/media/0/x", mediaRootPath("/sdcard/x"))
        assertNull(mediaRootPath("/storage/emulated/0/../../data/system/x"))
        assertNull(mediaRootPath("/data/data/com.app/files/a"))
        assertNull(mediaRootPath("/storage/1234-ABCD/DCIM/a.jpg"))
        assertNull(mediaRootPath(null))
        assertTrue(isMediaRootPath("/data/media/0/DCIM/a.jpg"))
        assertFalse(isMediaRootPath("/data/media/0/../../adb/x"))
        assertFalse(isMediaRootPath("/data/adb/owly/x"))
    }

    @Test fun transferStatsSummariseASend() {
        var now = 0L
        val lines = ArrayList<String>()
        val stats = TransferStats({ now }, { lines += it })
        stats.send("m", Outgoing("m", SendState.Asking), "daemon")
        now = 2_000
        stats.send("m", Outgoing("m", SendState.Sending, 0, 10_485_760), "daemon")
        now = 7_000
        stats.send("m", Outgoing("m", SendState.Sending, 5_242_880, 10_485_760), "daemon")
        now = 12_000
        stats.send("m", Outgoing("m", SendState.Delivered), "daemon")
        assertEquals(1, lines.size)
        val l = lines[0]
        assertTrue(l, l.contains("Delivered"))
        assertTrue(l, l.contains("10.00 MB of 10.00 MB in 12.0 s"))
        assertTrue(l, l.contains("waited 2.0 s"))
        assertTrue(l, l.contains("1.00 MB/s"))
    }
}

class RedactJsonTest {
    @org.junit.Test fun hidesNamesAndPathsInJson() {
        val line = """{"ev":"received","id":7,"from":"Anna's iPhone","paths":["/data/media/0/Download/Owly/Holiday.jpg","/x/Tax 2025.pdf"],"name":"Secret.mov"}"""
        val out = Redact.json(line)
        org.junit.Assert.assertFalse(out, out.contains("Anna"))
        org.junit.Assert.assertFalse(out, out.contains("Holiday"))
        org.junit.Assert.assertFalse(out, out.contains("Tax 2025"))
        org.junit.Assert.assertFalse(out, out.contains("Secret"))
        org.junit.Assert.assertTrue(out, out.contains("\"ev\":\"received\""))
        org.junit.Assert.assertTrue(out, out.contains(".jpg"))
        org.junit.Assert.assertTrue(out, out.contains("iPhone#"))
    }

    @org.junit.Test fun hidesUrlsAndBracketsInsideNames() {
        val line = """{"ev":"send","url":"https://example.com/private","paths":["/x/Report [final].pdf","/x/b.txt"]}"""
        val out = Redact.json(line)
        org.junit.Assert.assertFalse(out, out.contains("example.com"))
        org.junit.Assert.assertFalse(out, out.contains("Report"))
        org.junit.Assert.assertFalse(out, out.contains("final"))
    }

    @org.junit.Test fun hidesShortNonAsciiNames() {
        val out = Redact.text("from 小明 and Al", listOf("小明", "Al"))
        org.junit.Assert.assertFalse(out, out.contains("小明"))
        org.junit.Assert.assertTrue(out, out.contains("Al"))
    }
}

class LogDigestTest {
    @Test fun repeatedProblemsCollapseToTheNewest() {
        val watch = listOf(
            "12-14 10:00:01 unhealthy (no awdl0); restarting the stack on channel 44",
            "12-14 10:00:05 owly up on channel 44 (light)",
            "12-14 10:03:01 unhealthy (no awdl0); restarting the stack on channel 44",
        )
        val app = listOf("12-14 10:00:00.123 I AirDrop: device list: 1 near", "12-14 10:00:02.000 W AirDrop: send failed: timed out")
        val out = LogDigest.problems(listOf("watchdog" to watch, "app" to app))
        assertEquals(2, out.size)
        assertTrue(out[0].startsWith("[watchdog] 12-14 10:03:01 unhealthy"))
        assertTrue(out[0].endsWith("(x2)"))
        assertTrue(out[1].contains("send failed"))
    }

    @Test fun routineLinesAreNotProblems() {
        assertFalse(LogDigest.isTrouble("rx: entry=5 delivered=5 nodrv=0"))
        assertFalse(LogDigest.isTrouble("transfer done, 0 failed"))
        assertTrue(LogDigest.isTrouble("ERROR radio bring-up failed"))
    }
}
