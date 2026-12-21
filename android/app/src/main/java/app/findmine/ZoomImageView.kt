package app.findmine

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.abs

/**
 * Pinch-to-zoom, double-tap zoom around tap focus, bounded pan, and clean gesture disambiguation.
 * Reports `isZoomed()` so the parent pager knows whether horizontal drags should pan or page.
 */
class ZoomImageView(ctx: Context) : ImageView(ctx) {
    private val imgMatrix = Matrix()
    private val savedMatrix = Matrix()
    private val values = FloatArray(9)
    private val displayRect = RectF()

    private var fitScale = 1f
    private var currentScale = 1f
    private val maxZoomFactor = 5f
    private val doubleTapFactor = 2.6f

    private var lastX = 0f
    private var lastY = 0f
    private var isDragging = false
    private var isScaling = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    var onSingleTap: (() -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onRegionNeeded: ((RectF, Float) -> Unit)? = null

    private var zoomAnimator: ValueAnimator? = null

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            isScaling = true
            zoomAnimator?.cancel()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor
            if (factor.isNaN() || factor <= 0f) return false
            val target = (currentScale * factor).coerceIn(fitScale * 0.9f, fitScale * maxZoomFactor)
            val delta = target / currentScale
            imgMatrix.postScale(delta, delta, detector.focusX, detector.focusY)
            currentScale = target
            constrainTranslation()
            imageMatrix = imgMatrix
            onZoomChanged?.invoke(zoomFactor())
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isScaling = false
            if (currentScale < fitScale) {
                animateScale(currentScale, fitScale, width / 2f, height / 2f)
            } else {
                notifyRegionIfNeeded()
            }
        }
    })

    private val gestureDetector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            performClick()
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomAnimator?.cancel()
            val target = if (isZoomed()) fitScale else fitScale * doubleTapFactor
            animateScale(currentScale, target, e.x, e.y)
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
        isFocusable = true
    }

    fun zoomFactor(): Float = if (fitScale > 0f) currentScale / fitScale else 1f
    fun isZoomed(): Boolean = zoomFactor() > 1.04f

    fun resetZoom() {
        zoomAnimator?.cancel()
        fitImage()
    }

    fun zoomIn() {
        if (drawable == null || width == 0 || height == 0) return
        val next = (zoomFactor() * 1.6f).coerceAtMost(maxZoomFactor)
        animateScale(currentScale, fitScale * next, width / 2f, height / 2f)
    }

    fun zoomOut() {
        if (drawable == null || width == 0 || height == 0) return
        val next = (zoomFactor() / 1.6f).coerceAtLeast(1f)
        animateScale(currentScale, fitScale * next, width / 2f, height / 2f)
    }

    fun toggleZoom() {
        if (drawable == null || width == 0 || height == 0) return
        val target = if (isZoomed()) fitScale else fitScale * doubleTapFactor
        animateScale(currentScale, target, width / 2f, height / 2f)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun setImageBitmap(bm: Bitmap?) {
        val hadDrawable = drawable != null
        val prevZoom = zoomFactor()
        super.setImageBitmap(bm)
        if (!hadDrawable || prevZoom <= 1.04f) {
            fitImage()
        } else {
            // Preserve approximate visual frame when swapping thumbnail -> higher-res bitmap.
            val prevRect = RectF(displayRect)
            fitImage()
            if (prevZoom > 1.04f && prevRect.width() > 0f) {
                val target = (fitScale * prevZoom).coerceIn(fitScale, fitScale * maxZoomFactor)
                val delta = target / currentScale
                imgMatrix.postScale(delta, delta, width / 2f, height / 2f)
                currentScale = target
                constrainTranslation()
                imageMatrix = imgMatrix
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) fitImage()
    }

    private fun fitImage() {
        val d = drawable ?: return
        val vw = width.toFloat(); val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat(); val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return
        val scale = minOf(vw / dw, vh / dh)
        fitScale = scale
        currentScale = scale
        val dx = (vw - dw * scale) / 2f
        val dy = (vh - dh * scale) / 2f
        imgMatrix.reset()
        imgMatrix.postScale(scale, scale)
        imgMatrix.postTranslate(dx, dy)
        imageMatrix = imgMatrix
        updateDisplayRect()
        onZoomChanged?.invoke(1f)
    }

    private fun animateScale(from: Float, to: Float, fx: Float, fy: Float) {
        zoomAnimator?.cancel()
        savedMatrix.set(imgMatrix)
        zoomAnimator = ValueAnimator.ofFloat(from, to).apply {
            duration = 220
            interpolator = EASE
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                val delta = v / currentScale
                imgMatrix.postScale(delta, delta, fx, fy)
                currentScale = v
                constrainTranslation()
                imageMatrix = imgMatrix
                onZoomChanged?.invoke(zoomFactor())
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    notifyRegionIfNeeded()
                }
            })
            start()
        }
    }

    private fun updateDisplayRect() {
        val d = drawable ?: return
        displayRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        imgMatrix.mapRect(displayRect)
    }

    private fun constrainTranslation() {
        updateDisplayRect()
        val vw = width.toFloat(); val vh = height.toFloat()
        val dx = when {
            displayRect.width() <= vw -> (vw - displayRect.width()) / 2f - displayRect.left
            displayRect.left > 0f -> -displayRect.left
            displayRect.right < vw -> vw - displayRect.right
            else -> 0f
        }
        val dy = when {
            displayRect.height() <= vh -> (vh - displayRect.height()) / 2f - displayRect.top
            displayRect.top > 0f -> -displayRect.top
            displayRect.bottom < vh -> vh - displayRect.bottom
            else -> 0f
        }
        if (dx != 0f || dy != 0f) {
            imgMatrix.postTranslate(dx, dy)
            updateDisplayRect()
        }
    }

    private fun notifyRegionIfNeeded() {
        val z = zoomFactor()
        if (z < 1.5f || drawable == null) return
        val d = drawable ?: return
        val dw = d.intrinsicWidth.toFloat(); val dh = d.intrinsicHeight.toFloat()
        if (dw <= 0f || dh <= 0f) return
        val vis = RectF(
            ((0f - displayRect.left) / displayRect.width()).coerceIn(0f, 1f),
            ((0f - displayRect.top) / displayRect.height()).coerceIn(0f, 1f),
            ((width - displayRect.left) / displayRect.width()).coerceIn(0f, 1f),
            ((height - displayRect.top) / displayRect.height()).coerceIn(0f, 1f)
        )
        onRegionNeeded?.invoke(vis, z)
    }

    fun canPanHorizontally(dx: Float): Boolean {
        if (!isZoomed()) return false
        updateDisplayRect()
        val eps = 2f
        return if (dx > 0f) displayRect.left < -eps else displayRect.right > width + eps
    }

    fun handleTouchEvent(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        gestureDetector.onTouchEvent(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = e.getPointerId(0)
                lastX = e.x; lastY = e.y
                isDragging = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isScaling && isZoomed()) {
                    val idx = e.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val x = e.getX(idx); val y = e.getY(idx)
                        val dx = x - lastX; val dy = y - lastY
                        if (isDragging || abs(dx) > 4f || abs(dy) > 4f) {
                            isDragging = true
                            imgMatrix.postTranslate(dx, dy)
                            constrainTranslation()
                            imageMatrix = imgMatrix
                            lastX = x; lastY = y
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging && isZoomed()) notifyRegionIfNeeded()
                isDragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = e.actionIndex
                val pointerId = e.getPointerId(pointerIndex)
                if (pointerId == activePointerId) {
                    val newIdx = if (pointerIndex == 0) 1 else 0
                    if (newIdx < e.pointerCount) {
                        lastX = e.getX(newIdx); lastY = e.getY(newIdx)
                        activePointerId = e.getPointerId(newIdx)
                    }
                }
            }
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = handleTouchEvent(event)
}
