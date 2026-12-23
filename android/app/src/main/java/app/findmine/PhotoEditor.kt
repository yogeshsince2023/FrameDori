package app.findmine

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.net.Uri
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
    private val loadAtMost: (maxSide: Int) -> Bitmap? = loadBitmap,
    private val onSaved: (String) -> Unit
) {
    private val history = EditHistory()
    private var sourceBitmap: Bitmap? = null
    private var showOriginal = false
    private lateinit var preview: ImageView
    private lateinit var infoLine: TextView
    private var dialog: Dialog? = null
    private var live: EditState? = null                       // slider value while the finger is down; committed to undo on release
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val renderGen = java.util.concurrent.atomic.AtomicInteger()
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private var watermarkJob: Runnable? = null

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

        // Preview area with loading indicator
        val previewBox = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        preview = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setOnClickListener {
                if (sourceBitmap == null) return@setOnClickListener
                showOriginal = !showOriginal
                renderPreview()
                Toast.makeText(activity, if (showOriginal) "Original preview" else "Edited preview", Toast.LENGTH_SHORT).show()
            }
        }
        val loadingSpinner = android.widget.ProgressBar(activity).apply { isIndeterminate = true }
        previewBox.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        previewBox.addView(loadingSpinner, FrameLayout.LayoutParams(activity.dp(32), activity.dp(32), Gravity.CENTER))
        root.addView(previewBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        infoLine = activity.label("Loading photo…", 12f, C.muted).apply {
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

        fun toolBtn(lbl: String, tap: () -> Unit) = activity.label(lbl, 12f, C.text, true).apply {
            gravity = Gravity.CENTER; setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10))
            background = activity.shape(C.raised, 10); isClickable = true; setOnClickListener { tap() }
        }
        fun cell(i: Int) = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i < 3) rightMargin = activity.dp(6) }

        // Quick transforms are always one tap away; every other tool opens only when asked for.
        val transRow = LinearLayout(activity)
        transRow.addView(toolBtn("Rotate 90°") { history.push(history.current.copy(rotationDeg = (history.current.rotationDeg + 90) % 360)); renderPreview() }, cell(0))
        transRow.addView(toolBtn("Flip H") { history.push(history.current.copy(flipH = !history.current.flipH)); renderPreview() }, cell(1))
        transRow.addView(toolBtn("Flip V") { history.push(history.current.copy(flipV = !history.current.flipV)); renderPreview() }, cell(2))
        transRow.addView(toolBtn("Reset") { history.reset(); renderPreview() }, cell(3))
        panel.addView(transRow)

        // Each tool panel is built the first time it is opened, and only one is visible at a time.
        val shown = HashMap<String, View>()
        val toolHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var openTool: String? = null
        fun toggleTool(name: String, build: () -> View) {
            shown.values.forEach { it.visibility = View.GONE }
            if (openTool == name) { openTool = null; return }
            val v = shown.getOrPut(name) { build().also { toolHolder.addView(it) } }
            v.visibility = View.VISIBLE; openTool = name
        }
        fun slider(box: LinearLayout, title: String, initial: Int, make: (Int) -> EditState) {
            box.addView(activity.label(title, 12f, C.muted, true).apply { setPadding(0, activity.dp(10), 0, activity.dp(2)) })
            box.addView(SeekBar(activity).apply {
                max = 100; progress = initial
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) { live = make(p); renderPreview() } }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) { live?.let { history.push(it) }; live = null }
                })
            })
        }
        val toolRow = LinearLayout(activity).apply { setPadding(0, activity.dp(10), 0, 0) }
        toolRow.addView(toolBtn("Crop") {
            toggleTool("crop") {
                val row = LinearLayout(activity)
                CropPreset.entries.forEach { preset ->
                    row.addView(toolBtn(preset.label) { history.push(history.current.copy(crop = preset)); renderPreview() },
                        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = activity.dp(6) })
                }
                HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; setPadding(0, activity.dp(8), 0, 0); addView(row) }
            }
        }, cell(0))
        toolRow.addView(toolBtn("Adjust") {
            toggleTool("adjust") {
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    slider(this, "Brightness", 50) { p -> history.current.copy(brightness = (p - 50) / 50f * 0.5f) }
                    slider(this, "Contrast", 50) { p -> history.current.copy(contrast = 0.5f + p / 100f) }
                    slider(this, "Saturation", 50) { p -> history.current.copy(saturation = p / 50f) }
                    slider(this, "Quality (JPEG/WebP)", 90) { p -> history.current.copy(quality = p.coerceIn(40, 100)) }
                }
            }
        }, cell(1))
        toolRow.addView(toolBtn("Watermark") {
            toggleTool("text") {
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(EditText(activity).apply {
                        hint = "e.g. © FrameDori"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 14f; setSingleLine()
                        setText(history.current.watermark)
                        setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(8))
                        background = activity.shape(C.bg, 10, C.line)
                        addTextChangedListener(object : android.text.TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                            override fun afterTextChanged(s: android.text.Editable?) {
                                watermarkJob?.let { ui.removeCallbacks(it) }
                                val text = s?.toString().orEmpty()
                                watermarkJob = Runnable { history.push(history.current.copy(watermark = text)); renderPreview() }.also { ui.postDelayed(it, 300) }
                            }
                        })
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })
                }
            }
        }, cell(3))
        panel.addView(toolRow)
        panel.addView(toolHolder)

        controlsScroll.addView(panel)
        root.addView(controlsScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        d.setContentView(root)
        d.setOnDismissListener { renderGen.incrementAndGet(); worker.shutdown() }
        d.show()

        Thread {
            val bmp = runCatching { loadBitmap(1000) }.getOrNull()
            activity.runOnUiThread {
                loadingSpinner.visibility = View.GONE
                if (bmp == null) {
                    Toast.makeText(activity, "Could not load photo to edit (format unsupported or unavailable)", Toast.LENGTH_LONG).show()
                    d.dismiss()
                    return@runOnUiThread
                }
                sourceBitmap = bmp
                renderPreview()
            }
        }.start()
    }

    /** Renders on a worker thread; if the user keeps dragging, older requests are dropped and only the newest result is shown. */
    private fun renderPreview() {
        val src = sourceBitmap ?: return
        val state = if (showOriginal) EditState() else (live ?: history.current)
        val gen = renderGen.incrementAndGet()
        worker.execute {
            if (gen != renderGen.get()) return@execute
            val out = applyRecipe(src, state)
            if (gen != renderGen.get()) return@execute
            activity.runOnUiThread {
                if (gen != renderGen.get() || dialog?.isShowing != true) return@runOnUiThread
                preview.setImageBitmap(out)
                infoLine.text = "${if (showOriginal) "Original" else "Edited"} · ${out.width}×${out.height} (preview, the saved copy is full size)"
            }
        }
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

    /** Width and height of the original in pixels (read from the header only), or null when it cannot be read. */
    private fun originalSize(): Pair<Int, Int>? = runCatching {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        activity.contentResolver.openInputStream(Uri.parse(hit.id))!!.use { BitmapFactory.decodeStream(it, null, b) }
        if (b.outWidth > 0 && b.outHeight > 0) b.outWidth to b.outHeight else null
    }.getOrNull()

    private fun askSmallerCopy(w: Int, h: Int, allowed: Int) {
        android.app.AlertDialog.Builder(activity)
            .setTitle("Save a smaller copy?")
            .setMessage("This photo is $w × $h px. This phone's memory only allows an edited copy of about $allowed px on the long side. Your original is not changed.")
            .setPositiveButton("Save smaller copy") { _, _ -> saveCopy(accepted = true) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveCopy(accepted: Boolean = false) {
        val state = history.current
        Thread {
            val msg = try {
                val size = originalSize()
                val fullSide = size?.let { maxOf(it.first, it.second) }
                val allowed = size?.let { EditMath.exportLongSide(it.first, it.second, Runtime.getRuntime().maxMemory()) }
                if (!accepted && size != null && fullSide != null && allowed != null && allowed < fullSide) {
                    activity.runOnUiThread { askSmallerCopy(size.first, size.second, allowed) }
                    return@Thread
                }
                activity.runOnUiThread { Toast.makeText(activity, "Saving edited copy…", Toast.LENGTH_SHORT).show() }
                val hi = (if (allowed != null) loadAtMost(allowed) else loadBitmap(3200)) ?: sourceBitmap ?: throw IOException("Could not load source")
                val reduced = fullSide != null && maxOf(hi.width, hi.height) < fullSide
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
                "Saved $name (${out.width}×${out.height} px) to Pictures/Find My Photos" +
                    if (reduced) ". The original is $fullSide px on its long side; this phone's memory allowed ${maxOf(hi.width, hi.height)} px for this edit." else ""
            } catch (e: Exception) {
                "Save failed: ${e.message ?: "unknown error"}"
            } catch (e: OutOfMemoryError) {
                "Save failed: this photo is too large for the phone's memory. Nothing was written."
            }
            activity.runOnUiThread {
                onSaved(msg)
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                if (msg.startsWith("Saved ")) dialog?.dismiss()
            }
        }.start()
    }
}
