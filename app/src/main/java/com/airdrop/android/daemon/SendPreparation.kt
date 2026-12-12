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

    /** My Files may hide _data. Try the already granted descriptor before copying.
     * A pipe, slice or transformed file stays on the original bounded input stream. */
    fun stage(resolver: android.content.ContentResolver, uri: android.net.Uri, size: Long,
              target: java.io.File, link: (String, Long) -> Boolean, progress: () -> Unit = {}): Boolean {
        checkActive()
        val afd = resolver.openAssetFileDescriptor(uri, "r", signal) ?: error("Cannot open shared file")
        afd.use {
            val fd = afd.parcelFileDescriptor
            val length = fd.statSize
            if (uri.scheme == "content" && wholeSource(afd.startOffset, afd.declaredLength, length, size)) {
                val path = runCatching { android.system.Os.readlink("/proc/self/fd/${fd.fd}") }.getOrNull()
                val root = mediaRootPath(path)
                if (root != null && daemonReadsInPlace(root) && link(root, length)) return true
            }
            copy(afd.createInputStream(), target, progress)
            return false
        }
    }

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

/**
 * Whether the daemon accepts a link to [path] in a send. It resolves every link and takes only files in the
 * share app's send folder or, with the radio's patch, in the owner's shared storage (`/data/media/0/`).
 */
internal fun daemonReadsInPlace(path: String): Boolean = path.startsWith("/data/media/0/") && isMediaRootPath(path)

/** Whether [path] is a file under `/data/media/<user>/` with no step that could leave it. */
internal fun isMediaRootPath(path: String): Boolean =
    Regex("^/data/media/\\d+/.+").matches(path) && '\u0000' !in path &&
        path.split('/').none { it == ".." || it == "." }

/** Allocate names once per batch, including links that this process cannot follow. */
internal class SendNames(private val firstSuffix: Int = 1) {
    private val next = HashMap<String, Int>()

    fun claim(raw: String): String {
        val name = safeName(raw.replace('/', '_'))
        val key = name.lowercase()
        var n = next.putIfAbsent(key, firstSuffix) ?: return name
        val dot = name.lastIndexOf('.')
        val split = if (dot > 0 && dot < name.lastIndex) dot else name.length
        val stem = name.substring(0, split)
        val ext = name.substring(split)
        while (true) {
            val candidate = "$stem (${n++})$ext"
            if (next.putIfAbsent(candidate.lowercase(), firstSuffix) == null) {
                next[key] = n
                return candidate
            }
        }
    }
}

// One regular large file can go straight to /Ask with a known archive length.
private val peerMac = Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")
internal fun streamSingle(mac: String, size: Long, files: Int, urls: Int): Boolean =
    files == 1 && urls == 0 && size in 16_777_216L until (8L shl 30) && peerMac.matches(mac)

internal fun wholeSource(offset: Long, declared: Long, actual: Long, expected: Long): Boolean =
    offset == 0L && actual > 0 && (declared == -1L || declared == actual) && (expected < 0 || expected == actual)

/** Keep the original display name independent of the backing file and the shell's encoding. */
internal fun panelArguments(staged: String, direct: String?, size: Long): List<String> {
    val source = direct?.takeIf(::daemonReadsInPlace) ?: staged
    val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
    fun encode(value: String) = encoder.encodeToString(value.toByteArray())
    return listOf(size.toString(), encode(java.io.File(staged).name), encode(source))
}

/** A cancelled card stays closed until the user starts another send to that peer. */
internal class CardSends {
    enum class Owner { App, Daemon }
    private val owners = mutableMapOf<String, Owner>()
    private val cancelled = mutableSetOf<String>()

    @Synchronized fun begin(mac: String) {
        cancelled.remove(mac)
        owners.remove(mac)
    }

    @Synchronized fun blocked(mac: String) = mac in cancelled

    @Synchronized fun progress(mac: String, fromApp: Boolean): Boolean {
        if (mac in cancelled) return false
        if (fromApp || mac !in owners) owners[mac] = if (fromApp) Owner.App else Owner.Daemon
        return true
    }

    @Synchronized fun finish(mac: String) { owners.remove(mac) }

    @Synchronized fun cancel(mac: String): Owner? {
        cancelled.add(mac)
        return owners.remove(mac)
    }
}
