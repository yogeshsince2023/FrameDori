package app.findmine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** `ratio` is width/height of the original as shown (rotation applied), when Drive reports it. */
class DriveFile(val id: String, val name: String, val thumb: String?, val ratio: Float? = null)
class DriveError(message: String) : Exception(message)

/** Reads a Drive folder that is shared as "anyone with the link", with the app's API key (no sign-in). */
object Drive {
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val FOLDER = "application/vnd.google-apps.folder"
    const val SIZE = 2400   // photos are searched for faces at this long side, like the PC app

    fun folderId(link: String): String? {
        val t = link.trim()
        return Regex("/folders/([A-Za-z0-9_-]+)").find(t)?.groupValues?.get(1)
            ?: Regex("[?&]id=([A-Za-z0-9_-]+)").find(t)?.groupValues?.get(1)
            ?: t.takeIf { Regex("^[A-Za-z0-9_-]{20,}$").matches(it) }
    }

    fun get(url: String): ByteArray {
        var last: Exception? = null
        for (attempt in 0 until 5) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 20000; c.readTimeout = 60000
                val code = c.responseCode
                if (code in 200..299) return c.inputStream.use { it.readBytes() }
                val body = (c.errorStream ?: c.inputStream).use { it.readBytes() }.toString(Charsets.UTF_8)
                val msg = runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault("HTTP $code")
                if (code != 429 && code < 500 && !(code == 403 && "rate" in msg.lowercase())) throw DriveError(msg)
                last = DriveError(msg)
            } catch (e: DriveError) { throw e } catch (e: IOException) { last = e }
            Thread.sleep(1000L shl attempt)
        }
        throw last ?: IOException("Download failed")
    }

    fun list(root: String, key: String, progress: (Int) -> Unit): List<DriveFile> {
        val out = ArrayList<DriveFile>()
        val folders = ArrayDeque(listOf(root))
        while (folders.isNotEmpty()) {
            val folder = folders.removeLast()
            var token: String? = null
            do {
                val q = URLEncoder.encode("'$folder' in parents and trashed=false", "UTF-8")
                val fields = URLEncoder.encode("nextPageToken,files(id,name,mimeType,thumbnailLink,imageMediaMetadata(width,height,rotation))", "UTF-8")
                var url = "$API/files?q=$q&fields=$fields&pageSize=1000&supportsAllDrives=true&includeItemsFromAllDrives=true&key=$key"
                if (token != null) url += "&pageToken=$token"
                val json = JSONObject(String(get(url)))
                val files = json.getJSONArray("files")
                for (i in 0 until files.length()) {
                    val f = files.getJSONObject(i)
                    val mime = f.getString("mimeType")
                    if (mime == FOLDER) folders.add(f.getString("id"))
                    else if (mime.startsWith("image/")) {
                        val m = f.optJSONObject("imageMediaMetadata")
                        val w = m?.optInt("width") ?: 0; val h = m?.optInt("height") ?: 0
                        val ratio = if (w > 0 && h > 0) (if (m!!.optInt("rotation") % 2 == 1) h.toFloat() / w else w.toFloat() / h) else null   // odd rotation = quarter turn
                        out.add(DriveFile(f.getString("id"), f.getString("name"), f.optString("thumbnailLink").ifEmpty { null }, ratio))
                    }
                }
                progress(out.size)
                token = json.optString("nextPageToken").ifEmpty { null }
            } while (token != null)
        }
        return out.sortedBy { it.name }
    }

    /** The photo at search size: Drive's resized copy when it has one (small download), else the original. */
    fun image(f: DriveFile, key: String): Bitmap {
        var data: ByteArray? = null
        var exif = false
        if (f.thumb != null) data = runCatching { get(f.thumb.replace(Regex("=s\\d+$"), "=s$SIZE")) }.getOrNull()
        if (data == null) { data = get("$API/files/${f.id}?alt=media&key=$key"); exif = true }
        return decode(data, exif) ?: throw IOException("Not a readable image")
    }

    fun original(id: String, key: String): ByteArray = get("$API/files/$id?alt=media&key=$key")

    fun decode(data: ByteArray, useExif: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SIZE) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        if (useExif) {
            val turn = when (ExifInterface(ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f }
            if (turn != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(turn) }, true)
        }
        val long = maxOf(bmp.width, bmp.height)
        return if (long > SIZE) Bitmap.createScaledBitmap(bmp, bmp.width * SIZE / long, bmp.height * SIZE / long, true) else bmp
    }
}
