package com.airdrop.android.daemon

/** A preparation may publish exactly once; cancellation and publication are mutually exclusive. */
internal class SendPreparation {
    @Volatile var dispatchedAt: Long? = null
        private set
    @Volatile var cancelled = false
        private set

    @Synchronized fun cancel() { cancelled = true }

    @Synchronized fun dispatch(now: Long, send: () -> Unit): Boolean {
        if (cancelled || dispatchedAt != null) return false
        dispatchedAt = now
        send()
        return true
    }

    fun checkActive() {
        if (cancelled) throw java.util.concurrent.CancellationException("Send preparation cancelled")
    }
}

/**
 * The file behind one of the app's own share URIs (`content://<pkg>.sharefiles/outgoing/<id>/<index>/<name>`),
 * as `<dataDir>/cache/outgoing/<id>/<index>/<name>`. Anything else, or any segment that could leave that
 * directory, gives null.
 */
internal fun stagedPath(dataDir: String, segments: List<String>): java.io.File? {
    if (segments.size != 4 || segments[0] != "outgoing") return null
    if (segments.any { it.isEmpty() || it == "." || it == ".." || '/' in it || '\u0000' in it }) return null
    return java.io.File(dataDir, "cache/" + segments.joinToString("/"))
}
