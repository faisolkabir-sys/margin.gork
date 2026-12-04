package com.margin.reader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * Page slider: marks in the notes' colours on pages that have notes, small dots where search found
 * something, and a page bubble while dragging. Along the bottom, or down the right edge ([vertical]).
 */
class PageSlider(ctx: Context) : View(ctx) {

	interface Listener {
		fun onSeekStart()
		fun onSeek(page: Int)
		fun onSeekEnd(page: Int)
	}

	var listener: Listener? = null
	var count = 1
		set(v) { field = maxOf(1, v); invalidate() }
	var page = 0
		set(v) { if (!dragging) { field = v.coerceIn(0, count - 1); invalidate() } }
	private var marks = IntArray(0)
	private var hits = BooleanArray(0)
	private var dragging = false
	/** Down the right edge (top = first page) instead of along the bottom. */
	var vertical = false
		set(v) { field = v; requestLayout(); invalidate() }

	private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.LINE; strokeCap = Paint.Cap.ROUND }
	private val done = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; strokeCap = Paint.Cap.ROUND }
	private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MARK }
	private val markEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dpf(ctx, 0.8f); color = 0x55000000 }
	private val hit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
	private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
	private val thumbRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
	private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.INK }
	private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = Color.WHITE
		textSize = Ui.dpf(ctx, 13f)
		typeface = Ui.SANS_MEDIUM
		textAlign = Paint.Align.CENTER
	}
	private val pad = Ui.dpf(ctx, 18f)
	private val r = RectF()

	/** Colour of the notes on each page (0: no notes). */
	fun setMarks(m: IntArray) { marks = m; invalidate() }

	/** Pages where search found something. */
	fun setHits(h: BooleanArray) { hits = h; invalidate() }

	private val len: Int get() = if (vertical) height else width

	private fun xOf(p: Int): Float {
		val w = len - 2 * pad
		return pad + if (count <= 1) 0f else w * p / (count - 1f)
	}

	private fun pageOf(x: Float): Int {
		val w = len - 2 * pad
		if (w <= 0f || count <= 1) return 0
		return Math.round((x - pad) / w * (count - 1)).coerceIn(0, count - 1)
	}

	private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Ui.PANEL and 0x00FFFFFF) or 0xE6000000.toInt() }

	private fun drawVertical(c: Canvas) {
		val cx = width - Ui.dpf(context, 20f)
		// A narrow panel along the edge; the space to its left is only for the page bubble.
		r.set(width - Ui.dpf(context, 40f), 0f, width.toFloat(), height.toFloat())
		c.drawRoundRect(r, Ui.dpf(context, 14f), Ui.dpf(context, 14f), bg)
		track.strokeWidth = Ui.dpf(context, 3f)
		done.strokeWidth = track.strokeWidth
		c.drawLine(cx, pad, cx, height - pad, track)
		val y = xOf(page)
		c.drawLine(cx, pad, cx, y, done)
		val mw = Ui.dpf(context, 2.5f); val mh = Ui.dpf(context, 8f)
		if (marks.size == count) {
			var last = -10f
			for (i in 0 until count) if (marks[i] != 0) {
				val my = xOf(i); if (my - last < mw) continue; last = my
				mark.color = marks[i] or 0xFF000000.toInt()
				r.set(cx - Ui.dpf(context, 4f) - mh, my - mw / 2, cx - Ui.dpf(context, 4f), my + mw / 2)
				c.drawRoundRect(r, mw / 2, mw / 2, mark); c.drawRoundRect(r, mw / 2, mw / 2, markEdge)
			}
		}
		if (hits.size == count) {
			var last = -10f
			for (i in 0 until count) if (hits[i]) {
				val my = xOf(i); if (my - last < Ui.dpf(context, 4f)) continue; last = my
				c.drawCircle(cx + Ui.dpf(context, 7f), my, Ui.dpf(context, 2f), hit)
			}
		}
		val tr = Ui.dpf(context, if (dragging) 9f else 7f)
		c.drawCircle(cx, y, tr + Ui.dpf(context, 2f), thumbRing)
		c.drawCircle(cx, y, tr, thumb)
		if (dragging) {
			val label = (page + 1).toString() + " / " + count
			val tw = bubbleText.measureText(label) + Ui.dpf(context, 20f)
			val bh = Ui.dpf(context, 28f)
			val by = y.coerceIn(bh / 2, height - bh / 2)
			r.set(cx - Ui.dpf(context, 22f) - tw, by - bh / 2, cx - Ui.dpf(context, 22f), by + bh / 2)
			c.drawRoundRect(r, bh / 2, bh / 2, bubble)
			c.drawText(label, r.centerX(), r.centerY() + bubbleText.textSize * 0.35f, bubbleText)
		}
	}

	override fun onDraw(c: Canvas) {
		if (vertical) { drawVertical(c); return }
		val cy = height - Ui.dpf(context, 16f)
		track.strokeWidth = Ui.dpf(context, 3f)
		done.strokeWidth = track.strokeWidth
		c.drawLine(pad, cy, width - pad, cy, track)
		val x = xOf(page)
		c.drawLine(pad, cy, x, cy, done)
		// Note marks: small orange ticks above the track (at most one per pixel column).
		if (marks.size == count && count > 0) {
			val mw = Ui.dpf(context, 2f)
			val mh = Ui.dpf(context, 7f)
			var lastX = -10f
			for (i in 0 until count) if (marks[i] != 0) {
				val mx = xOf(i)
				if (mx - lastX < mw) continue
				lastX = mx
				mark.color = marks[i] or 0xFF000000.toInt()
				r.set(mx - mw / 2, cy - mh - Ui.dpf(context, 3f), mx + mw / 2, cy - Ui.dpf(context, 3f))
				c.drawRoundRect(r, mw / 2, mw / 2, mark)
				c.drawRoundRect(r, mw / 2, mw / 2, markEdge)
			}
		}
		// Search results: small dots under the track.
		if (hits.size == count && count > 0) {
			var lastX = -10f
			for (i in 0 until count) if (hits[i]) {
				val mx = xOf(i)
				if (mx - lastX < Ui.dpf(context, 4f)) continue
				lastX = mx
				c.drawCircle(mx, cy + Ui.dpf(context, 8f), Ui.dpf(context, 2f), hit)
			}
		}
		val tr = Ui.dpf(context, if (dragging) 9f else 7f)
		c.drawCircle(x, cy, tr + Ui.dpf(context, 2f), thumbRing)
		c.drawCircle(x, cy, tr, thumb)
		if (dragging) {
			val label = (page + 1).toString() + " / " + count
			val tw = bubbleText.measureText(label) + Ui.dpf(context, 20f)
			val bh = Ui.dpf(context, 28f)
			val bx = x.coerceIn(tw / 2, width - tw / 2)
			r.set(bx - tw / 2, cy - Ui.dpf(context, 22f) - bh, bx + tw / 2, cy - Ui.dpf(context, 22f))
			c.drawRoundRect(r, bh / 2, bh / 2, bubble)
			c.drawText(label, bx, r.centerY() + bubbleText.textSize * 0.35f, bubbleText)
		}
	}

	override fun onTouchEvent(e: MotionEvent): Boolean {
		when (e.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				// Vertical: only the strip along the edge takes touches (the rest of the view is for the bubble).
				if (vertical && e.x < width - Ui.dpf(context, 44f)) return false
				parent?.requestDisallowInterceptTouchEvent(true)
				dragging = true
				listener?.onSeekStart()
				move(if (vertical) e.y else e.x)
			}
			MotionEvent.ACTION_MOVE -> move(if (vertical) e.y else e.x)
			MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
				move(if (vertical) e.y else e.x)
				dragging = false
				listener?.onSeekEnd(page)
				invalidate()
			}
		}
		return true
	}

	private fun move(x: Float) {
		val p = pageOf(x)
		if (p != pageField()) {
			setPageWhileDragging(p)
			listener?.onSeek(p)
		}
		invalidate()
	}

	private fun pageField() = page

	private fun setPageWhileDragging(p: Int) {
		val d = dragging
		dragging = false
		page = p
		dragging = d
	}
}
