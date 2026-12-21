package app.findmine

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.IOException

/**
 * Non-destructive copy-only photo editor built on Android Canvas + ColorMatrix.
 * Never overwrites originals; saves a new file to Pictures/Find My Photos.
 */
class PhotoEditorDialog(
    private val activity: Activity,
    private val hit: Hit,
    private val loadBitmap: (maxSide: Int) -> Bitmap?,
    private val onSaved: (String) -> Unit
) {
    private val history = EditHistory()
    private var sourceBitmap: Bitmap? = null
    private var showOriginal = false
    private lateinit var preview: ImageView
    private lateinit var infoLine: TextView
    private var dialog: Dialog? = null

    fun show() {
        val d = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.window?.setBackgroundDrawable(ColorDrawable(C.bg))
        dialog = d

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.bg)
        }

        // Top bar
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.surface); setPadding(activity.dp(8), activity.dp(28), activity.dp(12), activity.dp(8))
        }
        top.addView(activity.label("Cancel", 14f, C.text2, true).apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10)); isClickable = true
            setOnClickListener { d.dismiss() }
        })
        top.addView(activity.label("Edit copy", 16f, C.text, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(activity.label("Undo", 13f, C.text2, true).apply {
            setPadding(activity.dp(8), activity.dp(10), activity.dp(8), activity.dp(10)); isClickable = true
            setOnClickListener { history.undo(); renderPreview() }
        })
        top.addView(activity.label("Redo", 13f, C.text2, true).apply {
            setPadding(activity.dp(8), activity.dp(10), activity.dp(8), activity.dp(10)); isClickable = true
            setOnClickListener { history.redo(); renderPreview() }
        })
        top.addView(activity.button("Save copy", null, Look.PRIMARY) { saveCopy() }.apply {
            minimumHeight = activity.dp(38); setPadding(activity.dp(12), 0, activity.dp(12), 0)
        })
        root.addView(top)

        // Preview area
        preview = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setOnClickListener {
                showOriginal = !showOriginal
                renderPreview()
                Toast.makeText(activity, if (showOriginal) "Original preview" else "Edited preview", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        infoLine = activity.label("Tap preview for Before / After · Original is never changed", 12f, C.muted).apply {
            gravity = Gravity.CENTER; setPadding(activity.dp(12), activity.dp(6), activity.dp(12), activity.dp(6))
            setBackgroundColor(C.surface)
        }
        root.addView(infoLine)

        // Controls panel
        val controlsScroll = ScrollView(activity).apply { setBackgroundColor(C.surface); isVerticalScrollBarEnabled = false }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(10), activity.dp(16), activity.dp(20))
        }

        // Transform row
        val transRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun toolBtn(lbl: String, tap: () -> Unit) = activity.label(lbl, 12f, C.text, true).apply {
            gravity = Gravity.CENTER; setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10))
            background = activity.shape(C.raised, 10); isClickable = true; setOnClickListener { tap() }
        }
        transRow.addView(toolBtn("Rotate 90°") { history.push(history.current.copy(rotationDeg = (history.current.rotationDeg + 90) % 360)); renderPreview() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        transRow.addView(toolBtn("Flip H") { history.push(history.current.copy(flipH = !history.current.flipH)); renderPreview() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        transRow.addView(toolBtn("Flip V") { history.push(history.current.copy(flipV = !history.current.flipV)); renderPreview() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        transRow.addView(toolBtn("Reset") { history.reset(); renderPreview() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        panel.addView(transRow)

        // Crop presets
        panel.addView(activity.label("Crop ratio", 12f, C.muted, true).apply { setPadding(0, activity.dp(12), 0, activity.dp(6)) })
        val cropRow = LinearLayout(activity)
        CropPreset.entries.forEach { preset ->
            cropRow.addView(toolBtn(preset.label) {
                history.push(history.current.copy(crop = preset)); renderPreview()
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = activity.dp(6) })
        }
        panel.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(cropRow) })

        // Sliders
        fun slider(title: String, initial: Int, onChange: (Int) -> Unit) {
            panel.addView(activity.label(title, 12f, C.muted, true).apply { setPadding(0, activity.dp(10), 0, activity.dp(2)) })
            panel.addView(SeekBar(activity).apply {
                max = 100; progress = initial
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) { onChange(p); renderPreview() } }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            })
        }
        slider("Brightness", 50) { p -> history.push(history.current.copy(brightness = (p - 50) / 50f * 0.5f)) }
        slider("Contrast", 50) { p -> history.push(history.current.copy(contrast = 0.5f + p / 100f)) }
        slider("Saturation", 50) { p -> history.push(history.current.copy(saturation = p / 50f)) }
        slider("Quality (JPEG/WebP)", 90) { p -> history.push(history.current.copy(quality = p.coerceIn(40, 100))) }

        // Watermark
        panel.addView(activity.label("Watermark text (optional)", 12f, C.muted, true).apply { setPadding(0, activity.dp(10), 0, activity.dp(4)) })
        val wm = EditText(activity).apply {
            hint = "e.g. © FrameDori"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 14f; setSingleLine()
            setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(8))
            background = activity.shape(C.bg, 10, C.line)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    history.push(history.current.copy(watermark = s?.toString().orEmpty()))
                    renderPreview()
                }
            })
        }
        panel.addView(wm)

        controlsScroll.addView(panel)
        root.addView(controlsScroll, LinearLayout.LayoutParams(MATCH_PARENT, (activity.resources.displayMetrics.heightPixels * 0.36f).toInt()))

        d.setContentView(root)
        d.show()

        Thread {
            val bmp = loadBitmap(1600)
            activity.runOnUiThread {
                if (bmp == null) { Toast.makeText(activity, "Could not load photo to edit", Toast.LENGTH_SHORT).show(); d.dismiss(); return@runOnUiThread }
                sourceBitmap = bmp
                renderPreview()
            }
        }.start()
    }

    private fun renderPreview() {
        val src = sourceBitmap ?: return
        val state = if (showOriginal) EditState() else history.current
        val out = applyRecipe(src, state)
        preview.setImageBitmap(out)
        val est = EditMath.estimateBytes(out.width, out.height, state.format, state.quality)
        infoLine.text = "${if (showOriginal) "Original" else "Edited"} · ${out.width}×${out.height} · ~${PhotoLogic.formatBytes(est)}"
    }

    private fun applyRecipe(src: Bitmap, st: EditState): Bitmap {
        val m = Matrix().apply {
            if (st.flipH || st.flipV) postScale(if (st.flipH) -1f else 1f, if (st.flipV) -1f else 1f)
            if (st.rotationDeg != 0) postRotate(st.rotationDeg.toFloat())
        }
        val transformed = if (!m.isIdentity) Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true) else src
        val rect = EditMath.centerCropRect(transformed.width, transformed.height, st.crop.ratio)
        val cropped = if (st.crop != CropPreset.ORIGINAL && st.fitMode == FitMode.CROP_FILL) {
            Bitmap.createBitmap(transformed, rect[0], rect[1], rect[2], rect[3])
        } else transformed

        val result = Bitmap.createBitmap(cropped.width, cropped.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val sat = ColorMatrix().apply { setSaturation(st.saturation) }
        val c = st.contrast
        val b = st.brightness * 255f
        val bc = ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, b,
            0f, c, 0f, 0f, b,
            0f, 0f, c, 0f, b,
            0f, 0f, 0f, 1f, 0f
        ))
        sat.postConcat(bc)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { colorFilter = ColorMatrixColorFilter(sat) }
        canvas.drawBitmap(cropped, 0f, 0f, paint)

        if (st.watermark.isNotBlank()) {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xCCFFFFFF.toInt()
                textSize = (minOf(result.width, result.height) * 0.045f).coerceAtLeast(20f)
                textAlign = Paint.Align.RIGHT
                setShadowLayer(4f, 0f, 2f, Color.BLACK)
            }
            canvas.drawText(st.watermark, result.width - tp.textSize * 0.6f, result.height - tp.textSize * 0.6f, tp)
        }
        return result
    }

    private fun saveCopy() {
        val state = history.current
        Toast.makeText(activity, "Saving edited copy…", Toast.LENGTH_SHORT).show()
        Thread {
            val msg = try {
                val hi = loadBitmap(3200) ?: sourceBitmap ?: throw IOException("Could not load source")
                val out = applyRecipe(hi, state)
                val name = EditMath.editedFilename(hit.name, state.format)
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, state.format.mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Find My Photos")
                }
                val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Not enough storage")
                val compressFmt = when (state.format) {
                    ExportFormat.PNG -> Bitmap.CompressFormat.PNG
                    ExportFormat.WEBP -> if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
                    ExportFormat.JPEG -> Bitmap.CompressFormat.JPEG
                }
                activity.contentResolver.openOutputStream(uri)?.use { out.compress(compressFmt, state.quality, it) }
                    ?: throw IOException("Write failed")
                "Saved $name to Pictures/Find My Photos"
            } catch (e: Exception) {
                "Save failed: ${e.message ?: "unknown error"}"
            }
            activity.runOnUiThread {
                onSaved(msg)
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                if (msg.startsWith("Saved ")) dialog?.dismiss()
            }
        }.start()
    }
}
