package com.airdrop.android.daemon

import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PreparationCleanupTest {
    @Test fun cancellationClosesActiveStream() {
        val closed = CountDownLatch(1)
        val task = SendPreparation()
        task.attach(object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() = closed.countDown()
        })
        task.cancel()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertFalse(task.dispatch(1L) { fail() })
    }

    @Test fun streamOpenedAfterCancellationIsClosed() {
        val task = SendPreparation()
        task.cancel()
        var closed = false
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            task.attach(object : ByteArrayInputStream(byteArrayOf()) {
                override fun close() { closed = true }
            })
        }
        assertTrue(closed)
    }
}
