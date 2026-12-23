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

/** Local videos on this phone, newest first. Returns empty list cleanly if video permission is not granted. */
fun localVideos(ctx: Context, includeScreenshots: Boolean = false): List<DriveFile> = runCatching {
    val out = ArrayList<DriveFile>()
    val base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.RELATIVE_PATH)
    ctx.contentResolver.query(base, cols, null, null, "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { c ->
        while (c.moveToNext()) {
            val path = c.getString(2) ?: ""
            if ("Find My Photos" in path) continue
            if (!includeScreenshots && "Screenshots" in path) continue
            out.add(DriveFile(ContentUris.withAppendedId(base, c.getLong(0)).toString(), c.getString(1) ?: "video.mp4", null))
        }
    }
    out
}.getOrDefault(emptyList())

/** Indexes video metadata & one thumbnail without loading the video into memory. Unknown values remain null. */
fun localVideoMetaAndThumb(ctx: Context, uri: String, name: String): Pair<ItemMeta, ByteArray?>? = runCatching {
    val u = Uri.parse(uri)
    var size: Long? = null; var dateMs: Long? = null; var folder: String? = null; var mime: String? = null
    ctx.contentResolver.query(
        u,
        arrayOf(MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.MIME_TYPE),
        null, null, null
    )?.use { c ->
        if (c.moveToFirst()) {
            if (!c.isNull(0)) size = c.getLong(0)
            if (!c.isNull(1) && c.getLong(1) > 0L) dateMs = c.getLong(1) * 1000L
            folder = c.getString(2)?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null }
            mime = c.getString(3)
        }
    }
    val r = android.media.MediaMetadataRetriever()
    var w: Int? = null; var h: Int? = null; var rot = 0; var dur: Long? = null; var hasAudio: Boolean? = null; var fps: Float? = null
    var thumb: ByteArray? = null
    try {
        r.setDataSource(ctx, u)
        w = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
        h = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
        rot = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        dur = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        hasAudio = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)?.let { it.equals("yes", true) }
        val frameCount = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
        if (frameCount != null && dur != null && dur > 0L) fps = (frameCount * 1000f) / dur
        val bmp = r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        if (bmp != null) { thumb = smallJpeg(bmp); bmp.recycle() }
    } finally { r.release() }
    val ratio = VideoLogic.displayRatio(w, h, rot)
    val meta = ItemMeta(
        id = uri, name = name, ratio = ratio, sizeBytes = size, dateMs = dateMs,
        width = if ((rot % 180) != 0) h else w,
        height = if ((rot % 180) != 0) w else h,
        folder = folder, mime = mime ?: PhotoLogic.mimeForName(name),
        mediaType = "video", durationMs = dur, fps = fps, hasAudio = hasAudio
    )
    meta to thumb
}.getOrNull()

/** Result of one video scan: the distinct people seen (for People / Find me) and the main face at each sampled time. */
class VideoScan(val faces: List<Face>, val observations: List<FaceObservation>, val framesRead: Int)

/**
 * Samples a local video and finds faces with the same YuNet+SFace engine. With [intervalMs] set it samples evenly
 * (the optional "Detailed moments" scan); otherwise it takes a few keyframes as before.
 */
fun localVideoScan(
    ctx: Context,
    uri: String,
    durationMs: Long?,
    engine: Engine,
    maxFrames: Int = 6,
    intervalMs: Long? = null,
    isCancelled: () -> Boolean = { false }
): VideoScan = runCatching {
    val timestamps = if (intervalMs != null) VideoLogic.intervalTimestampsUs(durationMs, intervalMs, maxFrames) else VideoLogic.sampleTimestampsUs(durationMs, maxFrames)
    val option = if (intervalMs != null) android.media.MediaMetadataRetriever.OPTION_CLOSEST else android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
    val r = android.media.MediaMetadataRetriever()
    val kept = ArrayList<Face>()
    val obs = ArrayList<FaceObservation>()
    var frames = 0
    try {
        r.setDataSource(ctx, Uri.parse(uri))
        for (tUs in timestamps) {
            if (isCancelled()) break
            val raw = r.getFrameAtTime(tUs, option) ?: continue
            frames++
            val longSide = maxOf(raw.width, raw.height)
            val frame = if (longSide > 1280) {
                Bitmap.createScaledBitmap(raw, raw.width * 1280 / longSide, raw.height * 1280 / longSide, true)
            } else raw
            try {
                val found = engine.faces(frame)
                found.firstOrNull()?.let { obs.add(FaceObservation(tUs / 1000L, it.mouth, it.front)) }
                for (f in found) {
                    // Keep the clearest face per distinct person in this video.
                    val dupIdx = kept.indexOfFirst { dot(it.feature, f.feature) >= 0.72f }
                    if (dupIdx < 0) kept.add(f)
                    else if (f.size > kept[dupIdx].size) kept[dupIdx] = f
                }
            } finally {
                if (frame !== raw) frame.recycle()
                raw.recycle()
            }
        }
    } finally {
        runCatching { r.release() }
    }
    VideoScan(kept, obs, frames)
}.getOrDefault(VideoScan(emptyList(), emptyList(), 0))

/** Samples keyframes from a local video and returns deduplicated faces found using the same YuNet+SFace engine. */
fun localVideoFaces(
    ctx: Context,
    uri: String,
    durationMs: Long?,
    engine: Engine,
    maxFrames: Int = 6,
    isCancelled: () -> Boolean = { false }
): List<Face> = localVideoScan(ctx, uri, durationMs, engine, maxFrames, null, isCancelled).faces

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
/** [max] is a floor by default (the result is at least that big, up to twice as big); with [atMost] it is a ceiling. */
fun localBitmap(ctx: Context, uri: String, max: Int = 1600, atMost: Boolean = false): Bitmap {
    val u = Uri.parse(uri)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    if (atMost) { while (longSide / sample > max) sample *= 2 } else { while (longSide / (sample * 2) >= max) sample *= 2 }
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
