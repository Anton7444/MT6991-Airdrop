package com.airdrop.android.daemon

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReceiveCardTest {
    @Test fun duplicateAndLateOffers() {
        val seen = ReceiveCards()
        assertTrue(seen.remember(7, 10))
        assertFalse(seen.remember(7, 11))
        assertTrue(seen.remember(8, 12))
        seen.retry(8)
        assertTrue(seen.remember(8, 14))
        assertFalse(seen.remember(7, 9000))
        assertTrue(seen.remember(7, 200000))
    }

    @Test fun boundedBridgeMessage() {
        val request = Incoming(12, "Phone", "iPhone", List(500) { "x".repeat(300) + ".jpg" },
            listOf("https://example.org/private"), 1234L, "x".repeat(900000))
        val text = request.cardPayload()
        assertTrue(text.length < 16000)
        assertFalse(text.contains("private"))
        val json = JSONObject(text)
        assertEquals(501, json.getInt("count"))
        val offer = (parseEvent(json) as Event.IncomingAsk).incoming
        assertEquals(12L, offer.id)
        assertEquals(1234L, offer.total)
        assertTrue(offer.fileNames.first().endsWith(".jpg"))
        assertEquals("", offer.thumbnailB64)
    }
}
