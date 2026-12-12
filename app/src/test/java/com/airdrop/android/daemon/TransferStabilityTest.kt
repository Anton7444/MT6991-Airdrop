package com.airdrop.android.daemon

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class TransferStabilityTest {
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
}
