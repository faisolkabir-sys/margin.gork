package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/** A picture you can pinch, drag and double-tap to zoom; swipe sideways (when not zoomed) to go to the next one. */
class ZoomImage(ctx: Context) : View(ctx) {
	var bitmap: Bitmap? = null
		set(v) { field = v; reset(); invalidate() }
	var onSwipe: ((Int) -> Unit)? = null
	var onTap: (() -> Unit)? = null

	private val m = Matrix()
	private var scale = 1f
	private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

	private fun reset() {
		val b = bitmap ?: return
		if (width == 0 || height == 0) return
		val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
		m.reset()
		m.postScale(s, s)
		m.postTranslate((width - b.width * s) / 2f, (height - b.height * s) / 2f)
		scale = 1f
	}

	override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { reset() }

	override fun onDraw(c: Canvas) {
		val b = bitmap ?: return
		c.drawBitmap(b, m, paint)
	}

	private val scales = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
		override fun onScale(d: ScaleGestureDetector): Boolean {
			val ns = (scale * d.scaleFactor).coerceIn(1f, 6f)
			val f = ns / scale
			scale = ns
			m.postScale(f, f, d.focusX, d.focusY)
			if (scale <= 1.001f) reset()
			invalidate()
			return true
		}
	})

	private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
		override fun onDown(e: MotionEvent) = true
		override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
			if (scale > 1.01f) { m.postTranslate(-dx, -dy); invalidate() }
			return true
		}
		override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
			if (scale <= 1.01f && Math.abs(vx) > Math.abs(vy) * 1.5f && Math.abs(vx) > 600f) onSwipe?.invoke(if (vx < 0) 1 else -1)
			return true
		}
		override fun onDoubleTap(e: MotionEvent): Boolean {
			if (scale > 1.01f) reset() else { scale = 2.5f; m.postScale(2.5f, 2.5f, e.x, e.y) }
			invalidate()
			return true
		}
		override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
	})

	override fun onTouchEvent(e: MotionEvent): Boolean {
		scales.onTouchEvent(e)
		gestures.onTouchEvent(e)
		return true
	}
}

/** A text field that says when its selection moves (the text designer shows the style there). */
class RichEdit(c: android.content.Context) : android.widget.EditText(c) {
	var onSel: (() -> Unit)? = null
	override fun onSelectionChanged(selStart: Int, selEnd: Int) {
		super.onSelectionChanged(selStart, selEnd)
		onSel?.invoke()
	}
}
