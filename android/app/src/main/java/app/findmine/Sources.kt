package app.findmine

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject

const val LOCAL = "local"

class Source(val id: String, var title: String, val link: String) { val isLocal get() = id == LOCAL }

/** The Drive links and the phone, saved in preferences. */
object Sources {
    fun load(ctx: Context): MutableList<Source> {
        val raw = ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getString("sources", "[]") ?: "[]"
        val a = JSONArray(raw)
        return MutableList(a.length()) { val o = a.getJSONObject(it); Source(o.getString("id"), o.getString("title"), o.optString("link")) }
    }
    fun save(ctx: Context, list: List<Source>) {
        val a = JSONArray(); list.forEach { a.put(JSONObject().put("id", it.id).put("title", it.title).put("link", it.link)) }
        ctx.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString("sources", a.toString()).apply()
    }
}

/** Photos on this phone, newest first. Screenshots are optional (default off) and the app's own saved copies are always excluded. */
fun localImages(ctx: Context, includeScreenshots: Boolean = false): List<DriveFile> {
    val out = ArrayList<DriveFile>()
    val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH)
    ctx.contentResolver.query(base, cols, null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { c ->
        while (c.moveToNext()) {
            val path = c.getString(2) ?: ""
            if ("Find My Photos" in path) continue
            if (!includeScreenshots && "Screenshots" in path) continue
            out.add(DriveFile(ContentUris.withAppendedId(base, c.getLong(0)).toString(), c.getString(1) ?: "photo", null))
        }
    }
    return out
}

/** Reads lightweight local photo metadata for sorting, filtering, and size estimates. */
fun localItemMeta(ctx: Context, uri: String, name: String, ratio: Float? = null): ItemMeta? = runCatching {
    val u = Uri.parse(uri)
    val cols = arrayOf(
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.DATE_TAKEN,
        MediaStore.Images.Media.DATE_ADDED,
        MediaStore.Images.Media.WIDTH,
        MediaStore.Images.Media.HEIGHT,
        MediaStore.Images.Media.RELATIVE_PATH,
        MediaStore.Images.Media.MIME_TYPE
    )
    ctx.contentResolver.query(u, cols, null, null, null)?.use { c ->
        if (!c.moveToFirst()) return@runCatching null
        val size = if (c.isNull(0)) null else c.getLong(0)
        val dateTaken = if (c.isNull(1) || c.getLong(1) <= 0L) null else c.getLong(1)
        val dateAdded = if (c.isNull(2) || c.getLong(2) <= 0L) null else c.getLong(2) * 1000L
        val w = if (c.isNull(3) || c.getInt(3) <= 0) null else c.getInt(3)
        val h = if (c.isNull(4) || c.getInt(4) <= 0) null else c.getInt(4)
        val folder = c.getString(5)?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null }
        val mime = c.getString(6)
        val r = ratio ?: if (w != null && h != null && h > 0) w.toFloat() / h else null
        ItemMeta(id = uri, name = name, ratio = r, sizeBytes = size, dateMs = dateTaken ?: dateAdded, width = w, height = h, folder = folder, mime = mime)
    }
}.getOrNull()

/** Width/height of the original photo as it is shown (EXIF turn applied), not of the scaled copy. */
fun localRatio(ctx: Context, uri: String): Float? = runCatching {
    val u = Uri.parse(uri)
    val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it, null, b) }
    val turn = ctx.contentResolver.openInputStream(u)!!.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
    val quarter = turn == ExifInterface.ORIENTATION_ROTATE_90 || turn == ExifInterface.ORIENTATION_ROTATE_270
    if (b.outWidth <= 0 || b.outHeight <= 0) null
    else if (quarter) b.outHeight.toFloat() / b.outWidth else b.outWidth.toFloat() / b.outHeight
}.getOrNull()

/** A phone photo at search size, turned upright. */
fun localBitmap(ctx: Context, uri: String, max: Int = 1600): Bitmap {
    val u = Uri.parse(uri)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= max) sample *= 2
    var bmp = ctx.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        ?: throw java.io.IOException("Not a readable image")
    val turn = runCatching {
        ctx.contentResolver.openInputStream(u)!!.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f }
        }
    }.getOrDefault(0f)
    if (turn != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(turn) }, true)
    return bmp
}
