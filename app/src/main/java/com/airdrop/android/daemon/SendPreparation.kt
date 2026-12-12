package com.airdrop.android.daemon

/** A preparation may publish exactly once; cancellation and publication are mutually exclusive. */
internal class SendPreparation {
    @Volatile var dispatchedAt: Long? = null
        private set
    @Volatile var cancelled = false
        private set

    private val cancellation = lazy { android.os.CancellationSignal() }
    val signal get() = cancellation.value
    private var source: java.io.InputStream? = null

    @Synchronized fun attach(input: java.io.InputStream) {
        if (cancelled) {
            input.close()
            checkActive()
        }
        source = input
    }

    @Synchronized fun cancel() {
        if (cancelled) return
        cancelled = true
        val input = source
        source = null
        if (dispatchedAt == null && (input != null || cancellation.isInitialized())) {
            kotlin.concurrent.thread(name = "airdrop-cancel") {
                runCatching { input?.close() }
                if (cancellation.isInitialized()) signal.cancel()
            }
        }
    }

    @Synchronized fun dispatch(now: Long, send: () -> Unit): Boolean {
        if (cancelled || dispatchedAt != null) return false
        source = null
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
