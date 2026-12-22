package app.findmine

import android.content.Context
import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.FaceDetectorYN
import org.opencv.objdetect.FaceRecognizerSF
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

class Face(val feature: FloatArray, val size: Float, val front: Boolean, val crop: ByteArray?, val mouth: Float = -1f)

/** YuNet finds faces, SFace (INT8, 10 MB) turns each into 128 numbers; same rules as the Windows app. One shared copy keeps RAM low. */
class Engine private constructor(ctx: Context) {
    companion object {
        init { System.loadLibrary("opencv_java4") }
        private var shared: Engine? = null
        @Synchronized fun get(ctx: Context): Engine = shared ?: Engine(ctx.applicationContext).also { shared = it }

        /** OpenCV only loads models from a path: copy out, load, delete, so the model is not stored twice. */
        private fun <T> withModel(ctx: Context, name: String, load: (String) -> T): T {
            val f = File(ctx.cacheDir, name)
            ctx.assets.open(name).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            try { return load(f.absolutePath) } finally { f.delete() }
        }
    }

    private val detector = withModel(ctx, "yunet.onnx") { FaceDetectorYN.create(it, "", Size(640.0, 640.0), 0.85f) }
    private val recognizer = withModel(ctx, "sface_int8.onnx") { FaceRecognizerSF.create(it, "") }

    /** Usable faces, biggest first. Side views and tiny or blurry faces are left out, as on the PC. */
    @Synchronized fun faces(bmp: Bitmap): List<Face> {
        val rgba = Mat(); val bgr = Mat(); val found = Mat()
        try {
            Utils.bitmapToMat(bmp, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            detector.setInputSize(Size(bgr.cols().toDouble(), bgr.rows().toDouble()))
            detector.detect(bgr, found)
            val result = ArrayList<Face>()
            for (i in 0 until found.rows()) {
                val f = FloatArray(15)
                found.get(i, 0, f)
                val w = f[2]
                val front = abs(f[6] - f[4]) / w > 0.28f && abs(f[8] - (f[4] + f[6]) / 2) / w < 0.18f
                val relaxed = abs(f[6] - f[4]) / w > 0.16f && abs(f[8] - (f[4] + f[6]) / 2) / w < 0.30f
                if (minOf(f[2], f[3]) < 24 || f[14] < 0.9f || !relaxed) continue
                val row = found.row(i); val aligned = Mat(); val feat = Mat()
                recognizer.alignCrop(bgr, row, aligned)
                recognizer.feature(aligned, feat)
                val v = FloatArray(128); feat.get(0, 0, v)
                val norm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-8f)
                for (k in v.indices) v[k] /= norm
                result.add(Face(v, minOf(f[2], f[3]), front, faceCrop(bmp, f), SmileLogic.mouthRatio(f[4], f[5], f[6], f[7], f[10], f[11], f[12], f[13])))
                row.release(); aligned.release(); feat.release()
            }
            return result.sortedByDescending { it.size }
        } finally { rgba.release(); bgr.release(); found.release() }
    }
}

/** A small square picture of one face, for the People screen. */
private fun faceCrop(bmp: Bitmap, f: FloatArray): ByteArray? = runCatching {
    val side = maxOf(f[2], f[3]) * 1.6f
    val x0 = (f[0] + f[2] / 2 - side / 2).toInt().coerceIn(0, bmp.width - 2)
    val y0 = (f[1] + f[3] / 2 - side / 2).toInt().coerceIn(0, bmp.height - 2)
    val s = minOf(side.toInt(), bmp.width - x0, bmp.height - y0).coerceAtLeast(1)
    val sq = Bitmap.createBitmap(bmp, x0, y0, s, s)
    val small = Bitmap.createScaledBitmap(sq, 96, 96, true)
    val out = ByteArrayOutputStream(); small.compress(Bitmap.CompressFormat.JPEG, 80, out)
    out.toByteArray()
}.getOrNull()

fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }

fun smallJpeg(bmp: Bitmap, longSide: Int = 160): ByteArray {
    val s = longSide.toFloat() / maxOf(bmp.width, bmp.height)
    val small = Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * s).toInt()), maxOf(1, (bmp.height * s).toInt()), true)
    val out = ByteArrayOutputStream()
    small.compress(Bitmap.CompressFormat.JPEG, 75, out)
    if (small !== bmp) small.recycle()
    return out.toByteArray()
}
