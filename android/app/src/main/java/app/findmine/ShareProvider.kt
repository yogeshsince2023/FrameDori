package app.findmine

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal read-only ContentProvider strictly scoped to `cacheDir/shared/`.
 * Allows sharing downloaded Drive originals or edited copies without pulling in AndroidX FileProvider.
 */
class ShareProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "app.findmine.share"
        private const val SUBDIR = "shared"

        fun sharedDir(ctx: Context): File = File(ctx.cacheDir, SUBDIR).apply { mkdirs() }

        fun uriFor(fileName: String): Uri =
            Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(fileName).build()

        fun cleanupOld(ctx: Context, maxAgeMs: Long = 24L * 60 * 60 * 1000L) {
            val cutoff = System.currentTimeMillis() - maxAgeMs
            sharedDir(ctx).listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) f.delete()
            }
        }
    }

    override fun onCreate() = true

    private fun resolveFile(uri: Uri): File? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (name.isBlank() || name.contains('/') || name.contains('\\') || name == "." || name == "..") return null
        val dir = sharedDir(ctx).canonicalFile
        val target = File(dir, name).canonicalFile
        if (!target.path.startsWith(dir.path + File.separator)) return null
        return target.takeIf { it.isFile && it.exists() }
    }

    override fun getType(uri: Uri): String? = resolveFile(uri)?.let { PhotoLogic.mimeForName(it.name) }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val f = resolveFile(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols, 1)
        val row = c.newRow()
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(f.name)
                OpenableColumns.SIZE -> row.add(f.length())
                else -> row.add(null)
            }
        }
        return c
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("ShareProvider is read-only")
        val f = resolveFile(uri) ?: throw FileNotFoundException("Not found: $uri")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
