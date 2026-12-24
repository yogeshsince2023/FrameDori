package app.findmine

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Callbacks connecting the reusable viewer back to the active source and screen context. */
class ViewerCallbacks(
    val thumbOf: (String) -> Bitmap?,
    val sourceTitle: () -> String,
    val driveKey: () -> String,
    val storeProvider: () -> Store?,
    val namedPeople: () -> List<Pair<String, FloatArray>>,
    val onReject: (Hit) -> Unit,
    val onConfirm: (Hit) -> Unit,
    val onSaveSingle: (Hit, cancelFlag: AtomicBoolean, onProgress: (String) -> Unit, onDone: (Boolean, String) -> Unit) -> Unit,
    val onClosed: (lastViewedId: String?) -> Unit,
    val isFavorite: (String) -> Boolean = { false },
    val onToggleFavorite: (String) -> Boolean = { false },
    val onViewed: (String) -> Unit = {},
    val onEdit: ((Hit) -> Unit)? = null,
    val onEditVideo: ((Hit) -> Unit)? = null,
    val onPlayVideo: ((Hit) -> Unit)? = null,
    val videoDurationOf: (String) -> Long? = { null },
    val tagSummary: (String) -> String = { "" },
    val onEditTags: ((Hit) -> Unit)? = null,
    val momentsOf: (String) -> List<Moment> = { emptyList() },
    val onPlayMoment: ((Hit, Long, Long) -> Unit)? = null,
    val onDeleteMoment: ((Long) -> Unit)? = null,
    val onTranscript: ((Hit) -> Unit)? = null
)

/**
 * Full-screen swipeable, zoomable photo viewer for Android Views.
 * Stays inside the exact filtered & sorted list passed by the caller.
 */
class PhotoViewer(
    private val activity: Activity,
    initialItems: List<Hit>,
    startId: String,
    private val review: Boolean,
    private val cb: ViewerCallbacks
) {
    private val main = Handler(Looper.getMainLooper())
    private val items = ArrayList<Hit>(initialItems)
    var currentIndex: Int = initialItems.indexOfFirst { it.id == startId }.let { PhotoLogic.clampIndex(it, initialItems.size) }
        private set
    val currentHit: Hit? get() = items.getOrNull(currentIndex)
    val currentId: String? get() = currentHit?.id

    private val loadToken = AtomicInteger(0)
    private val executor = Executors.newFixedThreadPool(2)
    private val prefetchExecutor = Executors.newSingleThreadExecutor()

    private val previewCache: LruCache<String, Bitmap> = run {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val budget = (maxKb / 8).coerceIn(8 * 1024, 32 * 1024)
        object : LruCache<String, Bitmap>(budget) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    private var dialog: Dialog? = null
    private lateinit var root: FrameLayout
    private lateinit var imageView: ZoomImageView
    private lateinit var playOverlay: LinearLayout
    private lateinit var spinner: ProgressBar
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var counterView: TextView
    private lateinit var nameView: TextView
    private lateinit var metaLineView: TextView
    private lateinit var statusView: TextView
    private lateinit var driveBtn: View
    private lateinit var favIcon: ImageView
    private var openInDriveOverflow = false
    private var chromeVisible = true
    private var closed = false
    private var lastRegionKey = ""

    private var touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragMode = DragMode.NONE
    private var velocityTracker: VelocityTracker? = null
    private var metaCache = HashMap<String, PhotoMeta>()

    private enum class DragMode { NONE, HORIZONTAL, VERTICAL_DISMISS, VERTICAL_INFO }

    fun show() {
        if (items.isEmpty() || currentIndex < 0) {
            Toast.makeText(activity, "No photos to show", Toast.LENGTH_SHORT).show()
            cb.onClosed(null)
            return
        }
        val d = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            statusBarColor = Color.TRANSPARENT
            navigationBarColor = Color.TRANSPARENT
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            if (Build.VERSION.SDK_INT >= 30) setDecorFitsSystemWindows(false)
        }
        dialog = d
        root = buildView()
        d.setContentView(root)
        d.setOnDismissListener {
            if (!closed) {
                closed = true
                loadToken.incrementAndGet()
                executor.shutdownNow()
                prefetchExecutor.shutdownNow()
                velocityTracker?.recycle()
                velocityTracker = null
                cb.onClosed(currentId)
            }
        }
        d.show()
        bindCurrent(resetZoom = true)
    }

    fun dismiss() {
        dialog?.takeIf { it.isShowing }?.dismiss()
    }

    fun isShowing(): Boolean = dialog?.isShowing == true

    /** Updates the list if background refresh or filters changed; keeps current ID when possible. */
    fun updateItems(newList: List<Hit>) {
        if (!isShowing()) return
        val keptId = currentId
        items.clear()
        items.addAll(newList)
        val next = PhotoLogic.resolveIndex(keptId, currentIndex, items.map { it.id })
        if (next < 0) {
            Toast.makeText(activity, "This photo is no longer in the list", Toast.LENGTH_SHORT).show()
            dismiss()
            return
        }
        val changed = items[next].id != keptId
        currentIndex = next
        if (changed) bindCurrent(resetZoom = true) else counterView.text = PhotoLogic.counterText(currentIndex, items.size)
    }

    private fun buildView(): FrameLayout {
        val frame = object : FrameLayout(activity) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                // Keep buttons clickable; intercept drags on the canvas.
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    downX = ev.x; downY = ev.y
                    dragMode = DragMode.NONE
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    return false
                }
                if (ev.pointerCount > 1 || imageView.isZoomed()) {
                    dragMode = DragMode.NONE
                    return false
                }
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    val dx = ev.x - downX; val dy = ev.y - downY
                    if (abs(dx) > touchSlop * 1.4f && abs(dx) > abs(dy) * 1.3f) {
                        dragMode = DragMode.HORIZONTAL
                        return true
                    }
                    if (abs(dy) > touchSlop * 1.6f && abs(dy) > abs(dx) * 1.4f) {
                        dragMode = if (dy > 0) DragMode.VERTICAL_DISMISS else DragMode.VERTICAL_INFO
                        return true
                    }
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                velocityTracker?.addMovement(ev)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.x - downX; val dy = ev.y - downY
                        when (dragMode) {
                            DragMode.HORIZONTAL -> {
                                val atEdge = (currentIndex == 0 && dx > 0) || (currentIndex == items.lastIndex && dx < 0)
                                imageView.translationX = if (atEdge) dx * 0.25f else dx
                                return true
                            }
                            DragMode.VERTICAL_DISMISS -> {
                                val shift = dy.coerceAtLeast(0f)
                                imageView.translationY = shift
                                val fade = (1f - shift / (height * 0.7f)).coerceIn(0.25f, 1f)
                                setBackgroundColor(Color.argb((255 * fade).toInt(), 0, 0, 0))
                                topBar.alpha = if (chromeVisible) fade else 0f
                                bottomBar.alpha = if (chromeVisible) fade else 0f
                                return true
                            }
                            else -> Unit
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vx = velocityTracker?.xVelocity ?: 0f
                        val vy = velocityTracker?.yVelocity ?: 0f
                        val dx = ev.x - downX; val dy = ev.y - downY
                        when (dragMode) {
                            DragMode.HORIZONTAL -> {
                                val threshold = width * 0.2f
                                if ((dx < -threshold || vx < -900f) && currentIndex < items.lastIndex) {
                                    stepTo(currentIndex + 1, direction = 1)
                                } else if ((dx > threshold || vx > 900f) && currentIndex > 0) {
                                    stepTo(currentIndex - 1, direction = -1)
                                } else {
                                    imageView.animate().translationX(0f).setDuration(180).setInterpolator(EASE).start()
                                }
                            }
                            DragMode.VERTICAL_DISMISS -> {
                                if (dy > height * 0.16f || vy > 1100f) {
                                    imageView.animate().translationY(height.toFloat()).alpha(0f).setDuration(180).withEndAction { dismiss() }.start()
                                } else {
                                    imageView.animate().translationY(0f).setDuration(180).setInterpolator(EASE).start()
                                    setBackgroundColor(Color.BLACK)
                                    val target = if (chromeVisible) 1f else 0f
                                    topBar.animate().alpha(target).setDuration(150).start()
                                    bottomBar.animate().alpha(target).setDuration(150).start()
                                }
                            }
                            DragMode.VERTICAL_INFO -> {
                                if (dy < -height * 0.12f || vy < -900f) showDetailsSheet()
                            }
                            DragMode.NONE -> Unit
                        }
                        dragMode = DragMode.NONE
                        velocityTracker?.recycle()
                        velocityTracker = null
                    }
                }
                return super.onTouchEvent(ev)
            }
        }
        frame.setBackgroundColor(Color.BLACK)

        imageView = ZoomImageView(activity).apply {
            onSingleTap = { toggleChrome() }
            onRegionNeeded = { rect, zoom -> maybeLoadRegion(rect, zoom) }
        }
        frame.addView(imageView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        spinner = ProgressBar(activity).apply { isIndeterminate = true; visibility = View.GONE }
        frame.addView(spinner, FrameLayout.LayoutParams(activity.dp(30), activity.dp(30), Gravity.CENTER))

        playOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(activity.dp(20), activity.dp(14), activity.dp(20), activity.dp(14))
            background = activity.shape(0xCC0E0F10.toInt(), 20, C.line)
            isClickable = true
            isFocusable = true
            contentDescription = "Play video"
            addView(activity.label("▶  Play video", 16f, C.accent, true))
            setOnClickListener { currentHit?.let { cb.onPlayVideo?.invoke(it) } }
            pressable()
        }
        frame.addView(playOverlay, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        // Top bar: Back/Close, Counter, Overflow
        topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(activity.dp(8), activity.dp(12), activity.dp(8), activity.dp(10))
        }
        val closeBtn = iconButton("back", "Close") { dismiss() }
        counterView = activity.label("", 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            contentDescription = "Photo position"
        }
        val infoBtn = iconButton("info", "Photo details") { showDetailsSheet() }
        topBar.addView(closeBtn, LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)))
        topBar.addView(counterView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topBar.addView(infoBtn, LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)))
        frame.addView(topBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        // Bottom bar: Filename, metadata line, actions, optional review buttons
        bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            setPadding(activity.dp(16), activity.dp(12), activity.dp(16), activity.dp(16))
        }
        nameView = activity.label("", 14f, Color.WHITE, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        metaLineView = activity.label("", 12f, 0xCCFFFFFF.toInt()).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        statusView = activity.label("", 12f, C.accent).apply {
            visibility = View.GONE
            setPadding(0, activity.dp(6), 0, 0)
        }
        bottomBar.addView(nameView)
        bottomBar.addView(metaLineView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(2) })
        bottomBar.addView(statusView)

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(10), 0, 0)
        }
        actionRow.addView(viewerAction("Share", "share") { shareCurrent() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val favAct = viewerAction("Favourite", "heart") { toggleFavoriteCurrent() }
        favIcon = favAct.getChildAt(0) as ImageView
        actionRow.addView(favAct, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (cb.onEdit != null || cb.onEditVideo != null) {
            actionRow.addView(viewerAction("Edit", "edit") {
                val h = currentHit ?: return@viewerAction
                if (PhotoLogic.isVideoFile(h.name, h.id, null)) cb.onEditVideo?.invoke(h)
                else cb.onEdit?.invoke(h)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        actionRow.addView(viewerAction("Save", "download") { saveCurrent() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        driveBtn = viewerAction("Drive", "external") { openInDrive() }
        actionRow.addView(driveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bottomBar.addView(actionRow)

        if (review) {
            val reviewRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            reviewRow.addView(
                activity.button("Not me", "close", Look.OUTLINE) { rejectCurrent() },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) }
            )
            reviewRow.addView(
                activity.button("This is me", "check", Look.PRIMARY) { confirmCurrent() },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = activity.dp(6) }
            )
            bottomBar.addView(reviewRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(12) })
        }

        frame.addView(bottomBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        frame.setOnApplyWindowInsetsListener { _, insets ->
            val top = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).top else insets.systemWindowInsetTop
            val bottom = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom else insets.systemWindowInsetBottom
            topBar.setPadding(activity.dp(8), top + activity.dp(8), activity.dp(8), activity.dp(8))
            bottomBar.setPadding(activity.dp(16), activity.dp(12), activity.dp(16), bottom + activity.dp(12))
            insets
        }
        return frame
    }

    private fun iconButton(iconName: String, desc: String, onClick: (View) -> Unit): FrameLayout =
        FrameLayout(activity).apply {
            contentDescription = desc
            isClickable = true
            isFocusable = true
            addView(activity.icon(iconName, Color.WHITE, 22), FrameLayout.LayoutParams(activity.dp(22), activity.dp(22), Gravity.CENTER))
            setOnClickListener { onClick(it) }
            pressable()
        }

    private fun viewerAction(label: String, iconName: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = activity.dp(48)
            setPadding(activity.dp(4), activity.dp(6), activity.dp(4), activity.dp(6))
            isClickable = true
            isFocusable = true
            contentDescription = label
            addView(activity.icon(iconName, Color.WHITE, 20))
            addView(activity.label(label, 11f, 0xE6FFFFFF.toInt(), true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = activity.dp(4) })
            setOnClickListener { onClick() }
            pressable()
        }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        val target = if (chromeVisible) 1f else 0f
        topBar.animate().alpha(target).setDuration(180).withStartAction { if (chromeVisible) topBar.visibility = View.VISIBLE }
            .withEndAction { if (!chromeVisible) topBar.visibility = View.GONE }.start()
        bottomBar.animate().alpha(target).setDuration(180).withStartAction { if (chromeVisible) bottomBar.visibility = View.VISIBLE }
            .withEndAction { if (!chromeVisible) bottomBar.visibility = View.GONE }.start()
    }

    private fun stepTo(targetIndex: Int, direction: Int) {
        val clamped = PhotoLogic.clampIndex(targetIndex, items.size)
        if (clamped == currentIndex || clamped < 0) return
        val slideOut = -direction * root.width.toFloat() * 0.25f
        imageView.animate().translationX(slideOut).alpha(0.35f).setDuration(120).withEndAction {
            currentIndex = clamped
            imageView.translationX = direction * root.width.toFloat() * 0.22f
            imageView.alpha = 0.5f
            bindCurrent(resetZoom = true)
            imageView.animate().translationX(0f).alpha(1f).setDuration(180).setInterpolator(EASE).start()
        }.start()
    }

    private fun bindCurrent(resetZoom: Boolean) {
        val hit = currentHit ?: run { dismiss(); return }
        val token = loadToken.incrementAndGet()
        lastRegionKey = ""
        if (resetZoom) imageView.resetZoom()

        counterView.text = PhotoLogic.counterText(currentIndex, items.size)
        nameView.text = hit.name
        metaLineView.text = ""
        statusView.visibility = View.GONE
        openInDriveOverflow = !hit.id.startsWith("content://")
        driveBtn.visibility = if (openInDriveOverflow) View.VISIBLE else View.GONE
        paintFavorite(cb.isFavorite(hit.id))
        cb.onViewed(hit.id)

        // Show video overlay or load photo bitmap
        val isVideo = PhotoLogic.isVideoFile(hit.name, hit.id, null)
        playOverlay.visibility = if (isVideo && cb.onPlayVideo != null) View.VISIBLE else View.GONE
        if (isVideo) {
            imageView.setImageBitmap(cb.thumbOf(hit.id))
            spinner.visibility = View.GONE
            val dur = VideoLogic.formatDuration(cb.videoDurationOf(hit.id))
            metaLineView.text = if (dur.isNotBlank()) "Video · $dur" else "Video"
            loadMetaAsync(hit, token)
            preloadNeighbors(currentIndex, token)
            return
        }

        // Show cached high-res or thumbnail immediately.
        val cached = previewCache.get(hit.id)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            spinner.visibility = View.GONE
        } else {
            imageView.setImageBitmap(cb.thumbOf(hit.id))
            spinner.visibility = View.VISIBLE
        }

        // Load metadata line asynchronously.
        loadMetaAsync(hit, token)

        // Load full screen-sized bitmap asynchronously if not cached.
        if (cached == null) {
            val key = cb.driveKey()
            executor.execute {
                if (token != loadToken.get() || closed) return@execute
                val full = loadDisplayBitmap(hit, key, maxSide = 2048)
                if (token != loadToken.get() || closed) return@execute
                main.post {
                    if (token != loadToken.get() || closed || !isShowing()) return@post
                    spinner.visibility = View.GONE
                    if (full != null) {
                        previewCache.put(hit.id, full)
                        imageView.setImageBitmap(full)
                    } else {
                        statusView.text = if (hit.id.startsWith("content://")) "Original photo could not be opened" else "Couldn't load preview (offline or unavailable)"
                        statusView.visibility = View.VISIBLE
                    }
                }
            }
        }

        // Preload only immediate neighbors (no bulk original download).
        preloadNeighbors(currentIndex, token)
    }

    private fun preloadNeighbors(index: Int, token: Int) {
        val neighbors = listOfNotNull(items.getOrNull(index - 1), items.getOrNull(index + 1))
        val key = cb.driveKey()
        prefetchExecutor.execute {
            for (nHit in neighbors) {
                if (token != loadToken.get() || closed) return@execute
                if (previewCache.get(nHit.id) != null) continue
                // Only prefetch local photos automatically; Drive originals and videos should not be bitmap-fetched.
                if (!nHit.id.startsWith("content://") || PhotoLogic.isVideoFile(nHit.name, nHit.id, null)) continue
                val bmp = loadDisplayBitmap(nHit, key, maxSide = 1600)
                if (bmp != null && token == loadToken.get() && !closed) previewCache.put(nHit.id, bmp)
            }
        }
    }

    private fun loadDisplayBitmap(hit: Hit, driveKey: String, maxSide: Int): Bitmap? = runCatching {
        if (hit.id.startsWith("content://")) {
            localBitmap(activity, hit.id, maxSide)
        } else {
            Drive.decode(Drive.original(hit.id, driveKey), true)
        }
    }.getOrNull()

    /** Bounded region decode for crisp local zoom past 1.5×. Falls back gracefully if unsupported (e.g. HEIC). */
    private fun maybeLoadRegion(normRect: RectF, zoom: Float) {
        val hit = currentHit ?: return
        if (!hit.id.startsWith("content://") || zoom < 1.8f) return
        val key = "${hit.id}:${(normRect.left * 20).toInt()}:${(normRect.top * 20).toInt()}:${(normRect.right * 20).toInt()}:${(normRect.bottom * 20).toInt()}"
        if (key == lastRegionKey) return
        lastRegionKey = key
        val token = loadToken.get()
        executor.execute {
            if (token != loadToken.get() || closed) return@execute
            // Load a higher-resolution copy (up to 3200 px) when zoomed in deeply, bounded to stay memory-safe.
            val hiRes = loadDisplayBitmap(hit, cb.driveKey(), maxSide = 3200) ?: return@execute
            if (token != loadToken.get() || closed) return@execute
            val cur = previewCache.get(hit.id)
            if (cur == null || hiRes.width > cur.width + 100 || hiRes.height > cur.height + 100) {
                main.post {
                    if (token == loadToken.get() && !closed && isShowing()) {
                        previewCache.put(hit.id, hiRes)
                        imageView.setImageBitmap(hiRes)
                    }
                }
            }
        }
    }

    private fun loadMetaAsync(hit: Hit, token: Int) {
        metaCache[hit.id]?.let {
            metaLineView.text = compactMetaLine(it)
            return
        }
        executor.execute {
            val meta = readMeta(hit)
            metaCache[hit.id] = meta
            main.post {
                if (token == loadToken.get() && isShowing()) metaLineView.text = compactMetaLine(meta)
            }
        }
    }

    private fun compactMetaLine(m: PhotoMeta): String {
        val parts = ArrayList<String>()
        if (m.width != null && m.height != null && m.width > 0 && m.height > 0) parts.add("${m.width}×${m.height}")
        val ratioLabel = PhotoLogic.formatRatioLabel(m.ratio)
        if (ratioLabel.isNotBlank()) parts.add(ratioLabel)
        val size = PhotoLogic.formatBytes(m.sizeBytes)
        if (size.isNotBlank()) parts.add(size)
        return parts.joinToString(" · ")
    }

    private fun readMeta(hit: Hit): PhotoMeta {
        val st = cb.storeProvider()
        val (storedRatio, exact) = st?.ratioInfo(hit.id) ?: (null to false)
        var width: Int? = null
        var height: Int? = null
        var sizeBytes: Long? = null
        var dateMs: Long? = null
        var camera: String? = null
        var folder: String? = cb.sourceTitle()
        var mime: String? = PhotoLogic.mimeForName(hit.name)
        var ratio = storedRatio

        if (hit.id.startsWith("content://")) {
            val uri = Uri.parse(hit.id)
            runCatching {
                activity.contentResolver.query(
                    uri,
                    arrayOf(
                        MediaStore.Images.Media.SIZE,
                        MediaStore.Images.Media.DATE_TAKEN,
                        MediaStore.Images.Media.MIME_TYPE,
                        MediaStore.Images.Media.RELATIVE_PATH,
                        MediaStore.Images.Media.WIDTH,
                        MediaStore.Images.Media.HEIGHT
                    ), null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        if (!c.isNull(0)) sizeBytes = c.getLong(0)
                        if (!c.isNull(1) && c.getLong(1) > 0) dateMs = c.getLong(1)
                        if (!c.isNull(2)) mime = c.getString(2)
                        if (!c.isNull(3)) folder = c.getString(3)?.trimEnd('/')?.ifBlank { cb.sourceTitle() }
                        if (!c.isNull(4) && c.getInt(4) > 0) width = c.getInt(4)
                        if (!c.isNull(5) && c.getInt(5) > 0) height = c.getInt(5)
                    }
                }
            }
            runCatching {
                activity.contentResolver.openInputStream(uri)?.use { ins ->
                    val exif = ExifInterface(ins)
                    val turn = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
                    val quarter = turn == ExifInterface.ORIENTATION_ROTATE_90 || turn == ExifInterface.ORIENTATION_ROTATE_270
                    val ew = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                    val eh = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                    if (ew > 0 && eh > 0) {
                        width = if (quarter) eh else ew
                        height = if (quarter) ew else eh
                    } else if (quarter && width != null && height != null) {
                        val tmp = width; width = height; height = tmp
                    }
                    val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
                    val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
                    camera = when {
                        model.startsWith(make, ignoreCase = true) && model.isNotBlank() -> model
                        make.isNotBlank() && model.isNotBlank() -> "$make $model"
                        model.isNotBlank() -> model
                        make.isNotBlank() -> make
                        else -> null
                    }
                }
            }
            if ((width == null || height == null) || width == 0 || height == 0) {
                runCatching {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    activity.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    if (opts.outWidth > 0 && opts.outHeight > 0) {
                        width = opts.outWidth; height = opts.outHeight
                    }
                }
            }
            if (ratio == null && width != null && height != null && height!! > 0) {
                ratio = width!!.toFloat() / height!!
            }
        }

        // Detected named people matching faces stored for this photo.
        val peopleNames = runCatching {
            val faces = st?.faceFeatures(hit.id).orEmpty()
            val named = cb.namedPeople()
            if (faces.isEmpty() || named.isEmpty()) emptyList()
            else named.filter { (_, centroid) -> faces.any { dot(it, centroid) >= 0.55f } }.map { it.first }.distinct()
        }.getOrDefault(emptyList())

        return PhotoMeta(
            id = hit.id,
            name = hit.name,
            format = PhotoLogic.formatForName(hit.name, mime),
            sizeBytes = sizeBytes,
            width = width,
            height = height,
            ratio = ratio,
            dateTakenMs = dateMs,
            camera = camera,
            folderOrSource = folder,
            mimeType = mime,
            isLocal = hit.id.startsWith("content://"),
            detectedPeople = peopleNames,
            ratioFromOriginal = exact
        )
    }

    private fun showDetailsSheet() {
        val hit = currentHit ?: return
        val d = Dialog(activity).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(18), activity.dp(20), activity.dp(20))
            background = activity.shape(C.surface, 20, C.line)
        }
        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(activity.label("Photo details", 20f, C.text, true))
        scroll.addView(rows)
        box.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(12) })
        box.addView(activity.button("Close", null, Look.QUIET) { d.dismiss() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(16) })

        fun paintMeta(m: PhotoMeta) {
            rows.removeAllViews()
            fun row(title: String, value: String?) {
                if (value.isNullOrBlank()) return
                val line = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, activity.dp(6), 0, activity.dp(6))
                    addView(activity.label(title, 12f, C.muted, true))
                    addView(activity.label(value, 14f, C.text), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(2) })
                }
                rows.addView(line)
            }
            row("Filename", m.name)
            row("Format", m.format)
            row("File size", PhotoLogic.formatBytes(m.sizeBytes))
            if (m.width != null && m.height != null) {
                val mp = PhotoLogic.formatMegapixels(m.width, m.height)
                row("Dimensions", "${m.width} × ${m.height}" + if (mp.isNotBlank()) " ($mp)" else "")
            }
            row("Aspect ratio", PhotoLogic.formatRatioLabel(m.ratio).let { if (it.isNotBlank() && !m.ratioFromOriginal && m.isLocal) "$it (estimated)" else it })
            row("Orientation", PhotoLogic.orientationLabel(m.width, m.height, m.ratio))
            m.dateTakenMs?.let { row("Captured", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))) }
            row("Camera", m.camera)
            row(if (m.isLocal) "Folder" else "Source", m.folderOrSource)
            if (m.detectedPeople.isNotEmpty()) row("People", m.detectedPeople.joinToString(", "))
            row("Tags", cb.tagSummary(hit.id).ifBlank { "None yet" })
            cb.onEditTags?.let { edit ->
                rows.addView(activity.button("Edit tags", null, Look.QUIET) { d.dismiss(); edit(hit) },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(4); bottomMargin = activity.dp(8) })
            }
            val moments = cb.momentsOf(hit.id)
            if (moments.isNotEmpty()) {
                rows.addView(activity.label("Moments", 12f, C.muted, true).apply { setPadding(0, activity.dp(6), 0, activity.dp(2)) })
                moments.forEach { mo ->
                    val line = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, activity.dp(2), 0, activity.dp(2)) }
                    val title = VideoEditLogic.formatTimeMs(mo.startMs) + " – " + VideoEditLogic.formatTimeMs(mo.endMs) + if (mo.label.isNotBlank()) "  " + mo.label else ""
                    line.addView(activity.label(title, 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    cb.onPlayMoment?.let { play ->
                        line.addView(activity.label("Play", 13f, C.accent, true).apply { setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8)); isClickable = true; setOnClickListener { d.dismiss(); play(hit, mo.startMs, mo.endMs) } })
                    }
                    cb.onDeleteMoment?.let { del ->
                        line.addView(activity.label("Remove", 13f, C.bad, true).apply { setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8)); isClickable = true; setOnClickListener { del(mo.id); line.visibility = View.GONE } })
                    }
                    rows.addView(line)
                }
            }
            if (PhotoLogic.isVideoFile(hit.name, hit.id, null)) cb.onTranscript?.let { open ->
                rows.addView(activity.button("Transcript", null, Look.QUIET) { d.dismiss(); open(hit) },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(4); bottomMargin = activity.dp(8) })
            }
            val platforms = PhotoLogic.compatiblePlatforms(m.ratio)
            if (platforms.isNotEmpty()) {
                row("Compatible shapes", platforms.joinToString(", "))
                rows.addView(
                    activity.label(
                        "Shape compatibility only — upload eligibility (size, resolution, codec limits) is not verified here.",
                        12f, C.muted
                    ).apply { setPadding(0, activity.dp(2), 0, activity.dp(6)) }
                )
            }
        }

        metaCache[hit.id]?.let { paintMeta(it) } ?: run {
            rows.addView(activity.label("Loading details…", 14f, C.text2))
            executor.execute {
                val m = readMeta(hit)
                metaCache[hit.id] = m
                main.post { if (d.isShowing) paintMeta(m) }
            }
        }

        d.setContentView(box)
        d.show()
        d.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), WRAP_CONTENT)
    }

    private fun paintFavorite(fav: Boolean) {
        val resName = if (fav) "ic_heart_fill" else "ic_heart"
        favIcon.setImageResource(activity.resources.getIdentifier(resName, "drawable", activity.packageName))
        if (fav) favIcon.clearColorFilter() else favIcon.setColorFilter(Color.WHITE)
    }

    private fun toggleFavoriteCurrent() {
        val hit = currentHit ?: return
        val nowFav = cb.onToggleFavorite(hit.id)
        paintFavorite(nowFav)
        root.buzz()
        Toast.makeText(activity, if (nowFav) "Added to Favourites" else "Removed from Favourites", Toast.LENGTH_SHORT).show()
    }

    private fun openInDrive() {
        val hit = currentHit ?: return
        if (hit.id.startsWith("content://")) return
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/file/d/${hit.id}/view")))
        }.onFailure { Toast.makeText(activity, "Could not open Drive", Toast.LENGTH_SHORT).show() }
    }

    private fun shareCurrent() {
        val hit = currentHit ?: return
        val mime = PhotoLogic.mimeForName(hit.name)
        if (hit.id.startsWith("content://")) {
            launchShareChooser(Uri.parse(hit.id), mime, hit.name)
            return
        }
        // Drive photo: download original into scoped cache dir with cancel option.
        val cancelFlag = AtomicBoolean(false)
        val prog = showProgressDialog("Preparing to share", hit.name) { cancelFlag.set(true) }
        val key = cb.driveKey()
        executor.execute {
            try {
                ShareProvider.cleanupOld(activity)
                val safeName = hit.name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "photo.jpg" }
                val dest = File(ShareProvider.sharedDir(activity), safeName)
                downloadDriveToFile(hit.id, key, dest, cancelFlag) { pct ->
                    main.post { prog.second.text = if (pct >= 0) "Downloading $pct%" else "Downloading…" }
                }
                if (cancelFlag.get()) { dest.delete(); return@execute }
                main.post {
                    prog.first.dismiss()
                    launchShareChooser(ShareProvider.uriFor(safeName), mime, hit.name)
                }
            } catch (e: Exception) {
                main.post {
                    prog.first.dismiss()
                    if (!cancelFlag.get()) {
                        showRetryDialog("Share failed", e.message ?: "Offline or unavailable") { shareCurrent() }
                    }
                }
            }
        }
    }

    private fun launchShareChooser(uri: Uri, mime: String, title: String) {
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(send, "Share $title"))
        }.onFailure { Toast.makeText(activity, "No app available to share this photo", Toast.LENGTH_SHORT).show() }
    }

    private fun saveCurrent() {
        val hit = currentHit ?: return
        val cancelFlag = AtomicBoolean(false)
        val isDrive = !hit.id.startsWith("content://")
        val prog = if (isDrive) showProgressDialog("Saving original", hit.name) { cancelFlag.set(true) } else null
        cb.onSaveSingle(
            hit, cancelFlag,
            { msg -> main.post { prog?.second?.text = msg; statusView.text = msg; statusView.visibility = View.VISIBLE } },
            { ok, msg ->
                main.post {
                    prog?.first?.dismiss()
                    statusView.text = msg
                    statusView.visibility = View.VISIBLE
                    if (ok) root.buzz()
                    else if (!cancelFlag.get() && isDrive) showRetryDialog("Save failed", msg) { saveCurrent() }
                    else Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun rejectCurrent() {
        val hit = currentHit ?: return
        cb.onReject(hit)
        val removedIdx = currentIndex
        items.removeAt(removedIdx)
        val next = PhotoLogic.indexAfterRemoval(removedIdx, items.size)
        Toast.makeText(activity, "Got it. I won't show that one again.", Toast.LENGTH_SHORT).show()
        if (next < 0) { dismiss(); return }
        currentIndex = next
        bindCurrent(resetZoom = true)
    }

    private fun confirmCurrent() {
        val hit = currentHit ?: return
        cb.onConfirm(hit)
        root.buzz()
        Toast.makeText(activity, "Nice, looking for more like it.", Toast.LENGTH_SHORT).show()
    }

    private fun showProgressDialog(title: String, sub: String, onCancel: () -> Unit): Pair<Dialog, TextView> {
        val d = Dialog(activity).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setCancelable(true)
            setOnCancelListener { onCancel() }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(20), activity.dp(20), activity.dp(20))
            background = activity.shape(C.surface, 20, C.line)
        }
        box.addView(activity.label(title, 18f, C.text, true))
        val msg = activity.label(sub, 13f, C.text2)
        box.addView(msg, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(6) })
        box.addView(ProgressBar(activity).apply { isIndeterminate = true }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = activity.dp(14); gravity = Gravity.CENTER_HORIZONTAL })
        box.addView(activity.button("Cancel", null, Look.OUTLINE) { onCancel(); d.dismiss() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(14) })
        d.setContentView(box)
        d.show()
        d.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.85f).toInt(), WRAP_CONTENT)
        return d to msg
    }

    private fun showRetryDialog(title: String, msg: String, onRetry: () -> Unit) {
        val d = Dialog(activity).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(20), activity.dp(20), activity.dp(20))
            background = activity.shape(C.surface, 20, C.line)
        }
        box.addView(activity.label(title, 18f, C.text, true))
        box.addView(activity.label(msg, 14f, C.text2), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })
        val row = LinearLayout(activity)
        row.addView(activity.button("Close", null, Look.OUTLINE) { d.dismiss() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        row.addView(activity.button("Retry", null, Look.PRIMARY) { d.dismiss(); onRetry() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = activity.dp(6) })
        box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(16) })
        d.setContentView(box)
        d.show()
        d.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.85f).toInt(), WRAP_CONTENT)
    }

    private fun downloadDriveToFile(id: String, key: String, dest: File, cancelFlag: AtomicBoolean, onProgress: (Int) -> Unit) {
        val url = "https://www.googleapis.com/drive/v3/files/$id?alt=media&key=$key"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
        }
        val code = conn.responseCode
        if (code !in 200..299) throw DriveError("HTTP $code")
        val total = conn.contentLengthLong
        var readTotal = 0L
        val buf = ByteArray(16 * 1024)
        conn.inputStream.use { ins ->
            FileOutputStream(dest).use { out ->
                while (true) {
                    if (cancelFlag.get()) throw InterruptedException("Cancelled")
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    readTotal += n
                    if (total > 0) onProgress(((readTotal * 100L) / total).toInt()) else onProgress(-1)
                }
            }
        }
    }
}
