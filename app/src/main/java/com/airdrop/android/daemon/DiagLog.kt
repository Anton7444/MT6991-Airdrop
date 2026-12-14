package com.airdrop.android.daemon

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's own log: every line goes to logcat as before, and also to a small ring in memory and to a file
 * in the app's private storage that survives restarts. The diagnostic report is built from it, so a person
 * who hits a problem can send one file instead of being walked through adb.
 *
 * Works before [init] (and in the share app's process, where it is never initialised): lines then go to
 * logcat and the ring only.
 */
object DiagLog {
    private const val RING = 1500
    private const val FILE_MAX = 768 * 1024L

    private val ring = ArrayDeque<String>(RING)
    private val stamp = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    @Volatile private var file: File? = null
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "airdrop-diaglog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    fun init(ctx: Context) {
        if (file != null) return
        val dir = File(ctx.filesDir, "logs").apply { mkdirs() }
        file = File(dir, "app.log")
        i("AirDrop", "---- app process started: ${appVersion(ctx)} on ${android.os.Build.MODEL} " +
            "(${android.os.Build.DISPLAY}), Android ${android.os.Build.VERSION.RELEASE} API ${android.os.Build.VERSION.SDK_INT}")
    }

    fun i(tag: String, msg: String) { Log.i(tag, msg); add('I', tag, msg, null) }
    fun w(tag: String, msg: String, t: Throwable? = null) { if (t == null) Log.w(tag, msg) else Log.w(tag, msg, t); add('W', tag, msg, t) }
    fun e(tag: String, msg: String, t: Throwable? = null) { if (t == null) Log.e(tag, msg) else Log.e(tag, msg, t); add('E', tag, msg, t) }

    private fun add(level: Char, tag: String, msg: String, t: Throwable?) {
        val line = buildString {
            append(stamp.get()!!.format(Date())).append(' ').append(level).append(' ')
            append(tag).append(": ").append(msg)
            if (t != null) append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message.orEmpty())
        }
        synchronized(ring) {
            if (ring.size >= RING) ring.removeFirst()
            ring.addLast(line)
        }
        val f = file ?: return
        writer.execute {
            runCatching {
                if (f.length() > FILE_MAX) {
                    val old = File(f.parentFile, "app.1.log")
                    old.delete()
                    f.renameTo(old)
                }
                f.appendText(line + "\n")
            }
        }
    }

    /** The persisted log (previous file first), or the in-memory ring when there is no file. */
    fun dump(maxBytes: Int = 400 * 1024): String {
        val f = file
        val text = if (f == null) synchronized(ring) { ring.joinToString("\n") } else {
            // Let queued writes land first.
            runCatching { writer.submit {}.get(2, java.util.concurrent.TimeUnit.SECONDS) }
            val old = File(f.parentFile, "app.1.log")
            (if (old.exists()) old.readText() else "") + (if (f.exists()) f.readText() else "")
        }
        return if (text.length > maxBytes) "…(older lines cut)…\n" + text.takeLast(maxBytes) else text
    }

    /** The newest [lines] lines, read from the end of the file (cheap whatever the file size). */
    fun tail(lines: Int): List<String> {
        val f = file ?: return synchronized(ring) { ring.toList().takeLast(lines) }
        runCatching { writer.submit {}.get(2, java.util.concurrent.TimeUnit.SECONDS) }
        val text = runCatching {
            java.io.RandomAccessFile(f, "r").use { r ->
                val n = minOf(r.length(), 96 * 1024L)
                r.seek(r.length() - n)
                ByteArray(n.toInt()).also { r.readFully(it) }.toString(Charsets.UTF_8)
            }
        }.getOrDefault("")
        return text.lines().drop(1).filter { it.isNotBlank() }.takeLast(lines)
    }

    fun clear() {
        synchronized(ring) { ring.clear() }
        val f = file ?: return
        writer.execute { f.delete(); File(f.parentFile, "app.1.log").delete() }
    }

    fun appVersion(ctx: Context): String = runCatching {
        val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        "${p.versionName} (${p.longVersionCode})"
    }.getOrDefault("?")
}
