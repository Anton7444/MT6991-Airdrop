package com.airdrop.android.daemon

import org.json.JSONArray
import org.json.JSONObject

/** Keep Binder messages small. The notification in AirDrop retains the original preview. */
internal fun Incoming.cardPayload(): String {
    val payload = JSONObject().put("ev", "incoming").put("id", id)
        .put("from", from.take(128)).put("model", model.take(128)).put("total", total)
    val files = JSONArray()
    // Never broadcast a thumbnail or URL contents. Preserve the count separately for large batches.
    for (name in fileNames.take(32)) files.put(name.takeLast(256))
    return payload.put("files", files).put("urls", JSONArray(List(urls.size.coerceAtMost(32)) { "link.url" }))
        .put("count", count).toString()
}

/** The socket and the foreground receiver can deliver the same offer on different threads. */
internal class ReceiveCards {
    private val seen = LinkedHashMap<Long, Long>()

    @Synchronized fun remember(id: Long, now: Long): Boolean {
        seen.entries.removeAll { now - it.value > 180_000 }
        if (id in seen) return false
        if (seen.size >= 128) seen.remove(seen.keys.first())
        seen[id] = now
        return true
    }

    @Synchronized fun retry(id: Long) { seen.remove(id) }
}
