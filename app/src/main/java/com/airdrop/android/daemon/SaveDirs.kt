package com.airdrop.android.daemon

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where received files end up. The daemon always writes into [STAGING] (Download/Owly, fixed in its binary);
 * each file is moved right after it arrives, by default to [DEFAULT] (Download/AirDrop), or to the folders
 * the user picked: photos and videos to the media folder, everything else to the other folder. Moves stay on
 * the same file system, so they are instant whatever the size. Folders are paths relative to internal
 * storage, like "DCIM/AirDrop".
 */
object SaveDirs {
    /** Where the daemon writes; files only pass through it. */
    const val STAGING = "Download/Owly"

    /** Where received files go unless the user picked other folders. */
    const val DEFAULT = "Download/AirDrop"

    private const val PREFS = "airdrop"
    private const val MEDIA_KEY = "save_media_dir"
    private const val OTHER_KEY = "save_other_dir"
    private const val MOVED_KEY = "moved_files"
    private const val MOVED_MAX = 300

    private val MEDIA = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "raw", "tif", "tiff",
        "mov", "mp4", "m4v", "mkv", "3gp", "avi", "webm",
    )

    fun isMedia(name: String) = name.substringAfterLast('.', "").lowercase() in MEDIA

    /** A folder the user may pick: relative, no "." or ".." parts, nothing a shell quote could break. */
    fun clean(dir: String?): String? {
        val d = dir?.trim()?.trim('/') ?: return null
        if (d.isEmpty() || d.length > 200) return null
        if (d.any { it == '\'' || it == '\n' || it == '\r' || it == '\\' || it.code < 0x20 }) return null
        val parts = d.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return parts.joinToString("/")
    }

    /** The folder inside internal storage for a document-tree id such as "primary:DCIM/AirDrop". */
    fun fromTreeId(id: String?): String? {
        if (id == null || !id.startsWith("primary:")) return null
        return clean(id.removePrefix("primary:"))
    }

    /** The path relative to internal storage of a file given in any of the usual absolute forms. */
    fun relative(path: String): String? {
        val p = path.trim()
        for (root in listOf("/data/media/0/", "/storage/emulated/0/", "/sdcard/", "/mnt/user/0/emulated/0/")) {
            if (p.startsWith(root)) return p.removePrefix(root).trim('/').takeIf { it.isNotEmpty() }
        }
        return if (!p.startsWith("/")) p.trim('/').takeIf { it.isNotEmpty() } else null
    }

    fun mediaDir(ctx: Context): String = clean(prefs(ctx).getString(MEDIA_KEY, null)) ?: DEFAULT
    fun otherDir(ctx: Context): String = clean(prefs(ctx).getString(OTHER_KEY, null)) ?: DEFAULT

    fun setMediaDir(ctx: Context, dir: String?) = prefs(ctx).edit().putString(MEDIA_KEY, clean(dir)).apply()
    fun setOtherDir(ctx: Context, dir: String?) = prefs(ctx).edit().putString(OTHER_KEY, clean(dir)).apply()

    /** Whether received files leave the daemon's folder; true unless the user picked Download/Owly itself. */
    fun moving(ctx: Context) = mediaDir(ctx) != STAGING || otherDir(ctx) != STAGING

    fun dirFor(ctx: Context, name: String) = if (isMedia(name)) mediaDir(ctx) else otherDir(ctx)

    /** A received file moved out of [STAGING]; [from] is its name there, which differs when it was renamed to fit. */
    data class Moved(val name: String, val dir: String, val size: Long, val modified: Long, val from: String = name)

    @Synchronized
    fun moved(ctx: Context): List<Moved> = runCatching {
        val a = JSONArray(prefs(ctx).getString(MOVED_KEY, "[]"))
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            val name = o.getString("name")
            Moved(name, o.getString("dir"), o.optLong("size"), o.optLong("modified"), o.optString("from", name).ifEmpty { name })
        }
    }.getOrDefault(emptyList())

    @Synchronized
    fun record(ctx: Context, files: List<Moved>) {
        if (files.isEmpty()) return
        val names = files.map { it.dir + "/" + it.name }.toSet()
        val all = (files + moved(ctx).filterNot { it.dir + "/" + it.name in names }).take(MOVED_MAX)
        val a = JSONArray()
        all.forEach { a.put(JSONObject().put("name", it.name).put("dir", it.dir).put("size", it.size).put("modified", it.modified).put("from", it.from)) }
        prefs(ctx).edit().putString(MOVED_KEY, a.toString()).apply()
    }

    @Synchronized
    fun forget(ctx: Context, gone: Collection<Moved>) {
        if (gone.isEmpty()) return
        val keys = gone.map { it.dir + "/" + it.name }.toSet()
        val a = JSONArray()
        moved(ctx).filterNot { it.dir + "/" + it.name in keys }
            .forEach { a.put(JSONObject().put("name", it.name).put("dir", it.dir).put("size", it.size).put("modified", it.modified).put("from", it.from)) }
        prefs(ctx).edit().putString(MOVED_KEY, a.toString()).apply()
    }

    /**
     * Where a received file is now, relative to internal storage. A bare name or a path in [STAGING] that
     * was moved since resolves to its new folder.
     */
    fun locate(ctx: Context, nameOrPath: String, exact: Boolean = false): String {
        val rel = relative(nameOrPath) ?: nameOrPath.substringAfterLast('/')
        val name = rel.substringAfterLast('/')
        val dir = if (rel.contains('/')) rel.substringBeforeLast('/') else STAGING
        if (dir != STAGING || exact) return "$dir/$name"
        val all = moved(ctx)
        val m = all.firstOrNull { it.from == name } ?: all.firstOrNull { it.name == name }
        return if (m != null) "${m.dir}/${m.name}" else "$STAGING/$name"
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
