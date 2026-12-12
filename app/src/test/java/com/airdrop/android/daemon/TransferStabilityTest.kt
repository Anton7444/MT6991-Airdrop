package com.airdrop.android.daemon

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class TransferStabilityTest {
    @Test fun cancellationTargetsOwnerAndKeepsLateProgressOffCard() {
        val cards = CardSends()
        assertTrue(cards.progress("a", true))
        assertTrue(cards.progress("b", false))
        assertTrue(cards.progress("a", false)) // daemon fallback still managed by Hub
        assertEquals(CardSends.Owner.App, cards.cancel("a"))
        assertNull(cards.cancel("a"))
        cards.finish("a")
        repeat(1000) { assertFalse(cards.progress("a", it % 2 == 0)) }
        assertTrue(cards.progress("b", false))
        assertEquals(CardSends.Owner.Daemon, cards.cancel("b"))
        cards.begin("a")
        assertTrue(cards.progress("a", true))
        assertTrue(cards.blocked("b"))
    }

    @Test fun wifiPriorityOnlyOnConflictingPinnedChannels() {
        assertTrue(WifiBand.paceUpload(5240, true, true, false))
        for (mhz in listOf(0, 2417, 5745, 6055)) assertFalse(WifiBand.paceUpload(mhz, true, true, false))
        assertFalse(WifiBand.paceUpload(5240, false, true, false))
        assertFalse(WifiBand.paceUpload(5240, true, false, false))
        assertFalse(WifiBand.paceUpload(5240, true, true, true))
    }

    @Test fun retiredChannelsStayOnFiveGhz() {
        assertEquals(Hub.Channel.Ch149, Hub.Channel.stored("retired"))
        assertEquals(Hub.Channel.Auto, Hub.Channel.stored(null))
        for (channel in Hub.Channel.entries) assertEquals(channel, Hub.Channel.stored(channel.name))
    }

    @Test fun pinnedPauseIsOptInAndOnlyForLargeConflictingSends() {
        assertFalse(SendWifi.of(false, false).eligible(1_940_000_000L, 5240))
        val pause = SendWifi.of(false, true)
        assertTrue(pause.eligible(1_940_000_000L, 5240))
        assertTrue(pause.eligible(100_000_000L, 5240))
        for (mhz in listOf(0, 2417, 5745, 5955)) assertFalse(pause.eligible(1_940_000_000L, mhz))
        for (size in listOf(-1L, 0L, 99_999_999L)) assertFalse(pause.eligible(size, 5240))
        assertTrue(pause.ready(false, 500L))
        val auto = SendWifi.of(true, false)
        assertTrue(auto.eligible(-1, 5240))
        assertFalse(auto.ready(false, 500L))
        assertTrue(auto.ready(true, 500L))
    }

    @Test fun panelKeepsDisplayNameWhenPrivateLinkDisappears() {
        val name = "utf-8''木上小台龙 報全年齡.png"
        val staged = "/data/user/0/com.coloros.oshare/cache/owly-send/id/$name"
        val source = "/data/media/0/Download/真實 '檔案'.png"
        val args = panelArguments(staged, source, 1_940_000_000)
        fun decode(s: String) = java.util.Base64.getUrlDecoder().decode(s).decodeToString()
        assertEquals("1940000000", args[0])
        assertEquals(name, decode(args[1]))
        assertEquals(source, decode(args[2]))
        assertTrue(args.all { it.matches(Regex("[a-zA-Z0-9_-]+")) })
        for (bad in listOf(null, "/data/media/0/../private", "/data/media/10/a", "/etc/passwd")) {
            assertEquals(staged, decode(panelArguments(staged, bad, 42)[2]))
        }
    }

    @Test fun onlySupersededOfflineCommandsAreRemoved() {
        val send = Cmd.send("peer", listOf("a"), emptyList())
        assertTrue(supersedesQueued(Cmd.cancel("peer"), send))
        assertFalse(supersedesQueued(Cmd.cancel("other"), send))
        assertFalse(supersedesQueued(Cmd.status(), send))
        assertTrue(supersedesQueued(Cmd.discover(false), Cmd.discover(true)))
        assertTrue(supersedesQueued(Cmd.status(), Cmd.status()))
        assertFalse(supersedesQueued(send, send))
    }

    @Test fun duplicateAndOutOfOrderBytesCannotResetWatchdog() {
        assertFalse(Watchdog.acceptProgress(42, 100, 41, 100))
        assertFalse(Watchdog.acceptProgress(42, 100, 42, 100))
        assertFalse(Watchdog.acceptProgress(42, 100, 42, 0))
        assertTrue(Watchdog.acceptProgress(42, 0, 42, 100))
        assertTrue(Watchdog.acceptProgress(42, 100, 43, 100))
    }

    @Test fun mixedBatchPreservesContentsAndReusesOneBuffer() {
        val task = SendPreparation()
        var first: ByteArray? = null
        for (size in listOf(0, 3, 256 * 1024, 1024 * 1024 + 13)) {
            val bytes = ByteArray(size) { it.toByte() }
            val src = object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (first == null) first = b
                    assertSame(first, b)
                    return super.read(b, off, minOf(131, len))
                }
            }
            val dst = ByteArrayOutputStream()
            task.copyBuffered(src, dst) {}
            assertArrayEquals(bytes, dst.toByteArray())
        }
    }

    @Test fun cancellationWhileReadingDoesNotPublishBytes() {
        val task = SendPreparation()
        val src = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                task.cancel()
                return super.read(b, off, len)
            }
        }
        val dst = ByteArrayOutputStream()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            task.copyBuffered(src, dst) { fail() }
        }
        assertEquals(0, dst.size())
    }

    @Test fun receiverHasTimeToAnswerAfterSwitchAndPreparation() {
        assertNull(Watchdog.sendTimeout(SendState.Asking, true, 65_000 + 20_000 + 120_000L))
        assertEquals(Watchdog.SendTimeout.NoResponse, Watchdog.sendTimeout(SendState.Asking, false, 20_001))
        assertEquals(Watchdog.SendTimeout.Stalled, Watchdog.sendTimeout(SendState.Sending, true, 45_001))
    }

    @Test fun repeatedNamesSkipExistingSuffixesAndIgnoreCase() {
        val names = SendNames()
        assertEquals("Photo.JPG", names.claim("Photo.JPG"))
        assertEquals("photo (1).jpg", names.claim("photo (1).jpg"))
        for (i in 2..5000) assertEquals("photo ($i).jpg", names.claim("photo.jpg"))
        assertEquals("TEXT.txt", names.claim("TEXT.txt"))
        assertEquals("text (1).txt", names.claim("text.txt"))
        assertEquals("shared-file", names.claim(".."))
        val identity = SendNames(firstSuffix = 2)
        identity.claim("a")
        assertEquals("A (2)", identity.claim("A"))
    }

    @Test fun onlyWholeLocalFilesAreLinked() {
        val size = 1_940_000_000L
        assertTrue(wholeSource(0, -1, size, size))
        assertTrue(wholeSource(0, size, size, -1))
        assertFalse(wholeSource(1, size, size, size))
        assertFalse(wholeSource(0, 2048, size, -1))
        assertFalse(wholeSource(0, -1, size, size + 1))
        assertFalse(wholeSource(0, -1, -1, -1))
    }

    @Test fun largeFileRoutingPreservesMixedSharesAndOdcLimit() {
        val mac = "aa:bb:cc:dd:ee:ff"
        assertTrue(streamSingle(mac, 1_940_000_000, 1, 0))
        assertTrue(streamSingle(mac, (4L shl 30) + 123, 1, 0))
        assertFalse(streamSingle(mac, 8L shl 30, 1, 0))
        assertFalse(streamSingle(mac, 1_940_000_000, 2, 0))
        assertFalse(streamSingle(mac, 1_940_000_000, 1, 1))
        assertFalse(streamSingle("unknown", 1_940_000_000, 1, 0))
    }
}
