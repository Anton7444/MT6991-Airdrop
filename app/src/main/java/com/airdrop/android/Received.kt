package com.airdrop.android

import com.airdrop.android.daemon.DiagLog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import com.airdrop.android.daemon.RadioInstaller
import com.airdrop.android.daemon.SaveDirs
import com.airdrop.android.daemon.Redact

object Received {
    const val FOLDER = SaveDirs.STAGING

    private const val TAG = "AirDrop"

    private const val AUTHORITY = "com.android.externalstorage.documents"
    private const val DOCUMENTS_UI = "com.android.documentsui"
    private const val FILES_ACTIVITY = "com.android.documentsui.files.FilesActivity"

    private fun docUri(rel: String): Uri = DocumentsContract.buildDocumentUri(AUTHORITY, "primary:$rel")

    /** The folder received files are shown in: the one both kinds go to, else the one for other files. */
    private fun mainFolder(ctx: Context): String =
        SaveDirs.mediaDir(ctx).takeIf { it == SaveDirs.otherDir(ctx) } ?: SaveDirs.otherDir(ctx)

    fun folderIntent(ctx: Context, dir: String = mainFolder(ctx)): Intent = Intent(Intent.ACTION_VIEW)
        .setComponent(ComponentName(DOCUMENTS_UI, FILES_ACTIVITY))
        .setDataAndType(docUri(dir), DocumentsContract.Document.MIME_TYPE_DIR)
        .putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri(dir))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "airdrop-open").apply { isDaemon = true } }

    /** Root shells and media-library copies take seconds: never on the main thread. */
    private fun offMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) worker.execute(block) else block()
    }

    fun openFolder(ctx: Context, background: Boolean = false, dir: String = mainFolder(ctx)): Unit = offMain {
        if (background && RadioInstaller.showFolderAsRoot(dir)) return@offMain
        if (launch(ctx, folderIntent(ctx, dir))) return@offMain
        val implicit = Intent(Intent.ACTION_VIEW)
            .setDataAndType(docUri(dir), DocumentsContract.Document.MIME_TYPE_DIR)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch(ctx, implicit)) return@offMain
        mainHandler.post { Toast.makeText(ctx, ctx.getString(R.string.notif_saved), Toast.LENGTH_LONG).show() }
    }

    /** Opens a received file given by name (looked up where it was moved to) or by path. */
    fun openFile(ctx: Context, nameOrPath: String, exact: Boolean = false): Unit = offMain {
        val raw = nameOrPath.substringAfterLast('\\')
        if (raw.substringAfterLast('/').let { it.isBlank() || it == ".." || it == "." }) return@offMain
        val rel = SaveDirs.locate(ctx, raw, exact)
        val i = viewIntent(rel)
        if (!launch(ctx, i) && !RadioInstaller.viewAsRoot(i.data.toString(), i.type.orEmpty())) openFolder(ctx, dir = rel.substringBeforeLast('/'))
    }

    fun openReceived(ctx: Context, path: String, background: Boolean = false): Unit = offMain { openReceivedNow(ctx, path, background) }

    private fun openReceivedNow(ctx: Context, path: String, background: Boolean) {
        val rel = SaveDirs.locate(ctx, path)
        val name = rel.substringAfterLast('/')
        val dir = rel.substringBeforeLast('/')
        if (!hasViewer(name)) {
            DiagLog.i(TAG, "open ${Redact.file(name)}: no viewer for it, showing its folder")
            openFolder(ctx, background, dir)
            return
        }
        val mime = mimeOf(name)
        if (mime.startsWith("image/")) {
            val shown = runCatching { registerImage(ctx, rel, mime) }
                .onFailure { DiagLog.w(TAG, "could not add ${Redact.file(name)} to the media library: ${it.javaClass.simpleName}") }.getOrNull()
            if (shown != null) {
                DiagLog.i(TAG, "open ${Redact.file(name)} via the media library")
                if (RadioInstaller.viewAsRoot(shown.toString(), mime)) return
                val vi = Intent(Intent.ACTION_VIEW).setDataAndType(shown, mime)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (launch(ctx, vi)) return
            }
        }
        val i = viewIntent(rel)
        val seen = runCatching { ctx.packageManager.resolveActivity(i, 0)?.activityInfo?.name }.getOrNull()
        DiagLog.i(TAG, "open ${Redact.file(name)}: type=${i.type} resolves to $seen background=$background")
        if (background) {
            if (RadioInstaller.viewAsRoot(i.data.toString(), i.type.orEmpty())) return
            if (launch(ctx, i)) return
        } else {
            if (launch(ctx, i)) return
            if (RadioInstaller.viewAsRoot(i.data.toString(), i.type.orEmpty())) return
        }
        openFolder(ctx, background, dir)
    }

    /** The media-library entry of a file the scanner already knows, as for files moved into DCIM. */
    private fun scanned(ctx: Context, rel: String): Uri? = runCatching {
        val coll = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ctx.contentResolver.query(
            coll, arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "relative_path=? AND _display_name=? AND is_pending=0",
            arrayOf(rel.substringBeforeLast('/') + "/", rel.substringAfterLast('/')), null,
        )?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(coll, c.getLong(0)) else null }
    }.getOrNull()

    private fun registerImage(ctx: Context, rel: String, mime: String): Uri? {
        if (!rel.startsWith("$FOLDER/")) scanned(ctx, rel)?.let { return it }
        val name = rel.substringAfterLast('/')
        val src = "/storage/emulated/0/$rel"
        val res = ctx.contentResolver
        val coll = android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val size = RadioInstaller.fileSize(src)
        if (size <= 0) return null
        // Only reuse a candidate when its actual contents match, including after a replacement.
        val candidates = res.query(
            coll, arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "_display_name=? AND _size=? AND relative_path=? AND is_pending=0",
            arrayOf(name, size.toString(), "Pictures/Owly/"), null,
        )?.use { cursor ->
            buildList { while (cursor.moveToNext()) add(android.content.ContentUris.withAppendedId(coll, cursor.getLong(0))) }
        }.orEmpty()
        if (candidates.isNotEmpty()) {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val sink = java.security.DigestOutputStream(object : java.io.OutputStream() {
                override fun write(b: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) {}
            }, digest)
            if (!RadioInstaller.catTo(src, sink)) return null
            val expected = digest.digest()
            for (candidate in candidates) {
                digest.reset()
                val matches = runCatching {
                    res.openInputStream(candidate)?.use { it.copyTo(sink) } == size &&
                        digest.digest().contentEquals(expected)
                }.getOrDefault(false)
                if (matches) return candidate
            }
        }
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Owly")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = res.insert(coll, values) ?: return null
        try {
            val ok = res.openOutputStream(uri)?.use { out -> RadioInstaller.catTo(src, out) } ?: false
            if (!ok) { res.delete(uri, null, null); return null }
            check(res.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        } catch (t: Throwable) {
            runCatching { res.delete(uri, null, null) }
            throw t
        }
        return uri
    }

    private fun viewIntent(rel: String) = Intent(Intent.ACTION_VIEW)
        .setDataAndType(docUri(rel), mimeOf(rel.substringAfterLast('/')))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun openSent(ctx: Context, uri: String?, url: String?, knownMime: String? = null): Boolean {
        if (!url.isNullOrBlank()) {
            return launch(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val u = uri?.let(Uri::parse) ?: return false
        val mime = knownMime?.takeIf { it.isNotBlank() && it != "*/*" }
            ?: runCatching { ctx.contentResolver.getType(u) }.getOrNull()
            ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(u, mime)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        DiagLog.i(TAG, "open what was sent ($mime)")
        if (launch(ctx, i)) return true
        worker.execute { if (!RadioInstaller.viewAsRoot(u.toString(), mime)) openFolder(ctx) }
        return true
    }

    private fun launch(ctx: Context, i: Intent): Boolean = runCatching { ctx.startActivity(i) }
        .onFailure { DiagLog.w(TAG, "cannot start ${i.action} (${i.type}): ${it.javaClass.simpleName}") }
        .isSuccess

    private fun hasViewer(name: String): Boolean = mimeOf(name) != "*/*"

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "bmp" -> "image/bmp"
        "avi" -> "video/x-msvideo"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "wav" -> "audio/x-wav"
        "flac" -> "audio/flac"
        "ogg", "opus" -> "audio/ogg"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "html", "htm" -> "text/html"
        "csv" -> "text/csv"
        "vcf" -> "text/x-vcard"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "mov" -> "video/quicktime"
        "mp4", "m4v", "mkv" -> "video/*"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        else -> "*/*"
    }
}
