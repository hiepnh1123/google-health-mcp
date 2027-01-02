package dev.cloudsaver.app

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/** Shows a whole picture; pinch or double-tap to zoom, drag to look around. */
class ZoomImageView(context: Context, attrs: AttributeSet?) : AppCompatImageView(context, attrs) {
    private val fit = Matrix()
    private val current = Matrix()
    private val area = RectF()

    /** 1 when the whole picture is visible. */
    var zoom = 1f
        private set

    private val pinch = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        },
    )
    private val taps = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                zoomTo(if (zoom > 1f) 1f else 2.5f, e.x, e.y)
                return true
            }

            override fun onScroll(from: MotionEvent?, to: MotionEvent, dx: Float, dy: Float): Boolean {
                if (zoom <= 1f) return false
                current.postTranslate(-dx, -dy)
                apply()
                return true
            }
        },
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reset()
    }

    private fun reset() {
        val picture = drawable ?: return
        if (width == 0 || picture.intrinsicWidth <= 0) return
        fit.setRectToRect(
            RectF(0f, 0f, picture.intrinsicWidth.toFloat(), picture.intrinsicHeight.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            Matrix.ScaleToFit.CENTER,
        )
        current.set(fit)
        zoom = 1f
        apply()
    }

    fun zoomTo(target: Float, x: Float, y: Float) {
        val next = target.coerceIn(1f, 6f)
        current.postScale(next / zoom, next / zoom, x, y)
        zoom = next
        if (next == 1f) current.set(fit)
        apply()
    }

    /** Draws the picture, without letting it be dragged off the screen. */
    private fun apply() {
        val picture = drawable ?: return
        area.set(0f, 0f, picture.intrinsicWidth.toFloat(), picture.intrinsicHeight.toFloat())
        current.mapRect(area)
        current.postTranslate(correction(area.left, area.right, width), correction(area.top, area.bottom, height))
        imageMatrix = current
    }

    private fun correction(start: Float, end: Float, space: Int): Float = when {
        end - start <= space -> (space - (end - start)) / 2 - start
        start > 0 -> -start
        end < space -> space - end
        else -> 0f
    }

    // Double tap has no meaning to a screen reader, which reads the description instead.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // While zoomed or pinching, the finger moves the picture and not to the next one.
        parent.requestDisallowInterceptTouchEvent(zoom > 1f || event.pointerCount > 1)
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) taps.onTouchEvent(event)
        return true
    }
}
