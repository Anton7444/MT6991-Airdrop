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

    // Allocate once per batch, only for streams that need a buffered copy.
    private val buffer by lazy { ByteArray(256 * 1024) }

    fun copy(input: java.io.InputStream, target: java.io.File, progress: () -> Unit = {}) {
        attach(input)
        try {
            input.use { src ->
                target.outputStream().use { dst ->
                    // Only plain, seekable descriptors. Asset slices and cloud pipes must
                    // keep their stream's bounds and read semantics.
                    if (src.javaClass == android.os.ParcelFileDescriptor.AutoCloseInputStream::class.java) {
                        val file = src as java.io.FileInputStream
                        val start = runCatching { file.channel.position() }.getOrNull()
                        if (start != null) {
                            try {
                                android.os.FileUtils.copy(file.fd, dst.fd, signal, direct) { progress() }
                                checkActive()
                                return
                            } catch (e: java.io.IOException) {
                                checkActive()
                                // A filesystem may reject sendfile after a partial write.
                                file.channel.position(start)
                                dst.channel.truncate(0).position(0)
                            }
                        }
                    }
                    copyBuffered(src, dst, progress)
                }
            }
        } finally {
            synchronized(this) { if (source === input) source = null }
        }
    }

    internal fun copyBuffered(src: java.io.InputStream, dst: java.io.OutputStream, progress: () -> Unit) {
        val bytes = buffer
        while (true) {
            checkActive()
            val count = src.read(bytes)
            checkActive()
            if (count < 0) return
            dst.write(bytes, 0, count)
            progress()
        }
    }

    private companion object {
        val direct = java.util.concurrent.Executor { it.run() }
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

/**
 * Where root reads a shared-storage file that MediaStore reports at [data] (its `_data` column), or null.
 * Sending such a file by path skips the full copy into a cache before the first byte goes out: the
 * daemon and the identity helper run as root and read `/data/media/<user>/…` directly, in any mount
 * namespace. Paths that could step outside shared storage give null.
 */
internal fun mediaRootPath(data: String?): String? {
    if (data.isNullOrBlank() || '\u0000' in data) return null
    if (data.split('/').any { it == ".." || it == "." }) return null
    Regex("^/storage/emulated/(\\d+)/(.+)$").find(data)?.let { return "/data/media/${it.groupValues[1]}/${it.groupValues[2]}" }
    Regex("^/sdcard/(.+)$").find(data)?.let { return "/data/media/0/${it.groupValues[1]}" }
    if (isMediaRootPath(data)) return data
    return null
}

/** Whether [path] is a file under `/data/media/<user>/` with no step that could leave it. */
internal fun isMediaRootPath(path: String): Boolean =
    Regex("^/data/media/\\d+/.+").matches(path) && '\u0000' !in path &&
        path.split('/').none { it == ".." || it == "." }
