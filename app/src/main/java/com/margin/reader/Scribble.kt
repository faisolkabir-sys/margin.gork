package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject

/**
 * Paint-like canvas for notebook scribble: pen, highlighter, eraser,
 * 4 colours, 3 thicknesses, Undo/Redo, Clear, background (plain / lines / grid).
 * Stroke data is kept so the drawing can be edited again later.
 */
class ScribbleView @JvmOverloads constructor(
	ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

	enum class Tool { PEN, HIGHLIGHTER, ERASER }

	var tool = Tool.PEN
	var colour = 0xFF1C1B19.toInt()
	var thickness = 1 // 0 thin, 1 medium, 2 thick
	var bgKind = 0 // 0 transparent, 1 lines, 2 grid

	private data class Stroke(
		val tool: Tool,
		val color: Int,
		val width: Float,
		val path: Path,
		val points: MutableList<Float> = ArrayList()
	)

	private val strokes = ArrayList<Stroke>()
	private val undone = ArrayList<Stroke>()
	private var current: Stroke? = null

	private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		style = Paint.Style.STROKE
		strokeJoin = Paint.Join.ROUND
		strokeCap = Paint.Cap.ROUND
	}
	private val bgPaint = Paint().apply { color = 0xFFE8E4DC.toInt(); style = Paint.Style.FILL }
	private val linePaint = Paint().apply { color = 0xFFD0CBC0.toInt(); strokeWidth = 1f; style = Paint.Style.STROKE }

	var onDone: ((Bitmap, String) -> Unit)? = null // bitmap + stroke JSON for re-edit

	fun undo() {
		if (strokes.isEmpty()) return
		undone.add(strokes.removeAt(strokes.lastIndex))
		invalidate()
	}

	fun redo() {
		if (undone.isEmpty()) return
		strokes.add(undone.removeAt(undone.lastIndex))
		invalidate()
	}

	fun clear() {
		strokes.clear()
		undone.clear()
		invalidate()
	}

	fun loadStrokes(json: String?) {
		strokes.clear(); undone.clear()
		if (json.isNullOrBlank()) { invalidate(); return }
		try {
			val a = JSONArray(json)
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				val pts = o.getJSONArray("p")
				val path = Path()
				val list = ArrayList<Float>()
				for (j in 0 until pts.length() step 2) {
					val x = pts.getDouble(j).toFloat()
					val y = pts.getDouble(j + 1).toFloat()
					list.add(x); list.add(y)
					if (j == 0) path.moveTo(x, y) else path.lineTo(x, y)
				}
				val t = when (o.optString("t")) { "h" -> Tool.HIGHLIGHTER; "e" -> Tool.ERASER; else -> Tool.PEN }
				strokes.add(Stroke(t, o.getInt("c"), o.getDouble("w").toFloat(), path, list))
			}
		} catch (_: Throwable) { }
		invalidate()
	}

	fun strokesJson(): String {
		val a = JSONArray()
		for (s in strokes) {
			val pts = JSONArray()
			for (v in s.points) pts.put(v.toDouble())
			a.put(JSONObject()
				.put("t", when (s.tool) { Tool.HIGHLIGHTER -> "h"; Tool.ERASER -> "e"; else -> "p" })
				.put("c", s.color).put("w", s.width.toDouble()).put("p", pts))
		}
		return a.toString()
	}

	fun exportBitmap(): Bitmap {
		val bm = Bitmap.createBitmap(maxOf(1, width), maxOf(1, height), Bitmap.Config.ARGB_8888)
		val c = Canvas(bm)
		if (bgKind == 0) c.drawColor(Color.TRANSPARENT) else {
			c.drawColor(0xFFF7F4EE.toInt())
			drawBackground(c)
		}
		drawStrokes(c)
		return bm
	}

	private fun widthFor(): Float {
		val base = when (thickness) { 0 -> 2.5f; 2 -> 8f; else -> 4.5f }
		return if (tool == Tool.HIGHLIGHTER) base * 3f else base
	}

	override fun onDraw(canvas: Canvas) {
		if (bgKind != 0) {
			canvas.drawColor(0xFFF7F4EE.toInt())
			drawBackground(canvas)
		}
		drawStrokes(canvas)
		current?.let { drawOne(canvas, it) }
	}

	private fun drawBackground(canvas: Canvas) {
		val step = Ui.dpf(context, 24f)
		if (bgKind == 1) { // lines
			var y = step
			while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, linePaint); y += step }
		} else if (bgKind == 2) { // grid
			var x = step
			while (x < width) { canvas.drawLine(x, 0f, x, height.toFloat(), linePaint); x += step }
			var y = step
			while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, linePaint); y += step }
		}
	}

	private fun drawStrokes(canvas: Canvas) {
		for (s in strokes) drawOne(canvas, s)
	}

	private fun drawOne(canvas: Canvas, s: Stroke) {
		paint.strokeWidth = s.width
		when (s.tool) {
			Tool.ERASER -> {
				paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
				paint.color = Color.BLACK
			}
			Tool.HIGHLIGHTER -> {
				paint.xfermode = null
				paint.color = (s.color and 0x00FFFFFF) or 0x66000000
			}
			else -> {
				paint.xfermode = null
				paint.color = s.color
			}
		}
		canvas.drawPath(s.path, paint)
		paint.xfermode = null
	}

	override fun onTouchEvent(event: MotionEvent): Boolean {
		val x = event.x; val y = event.y
		when (event.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				undone.clear()
				val path = Path().apply { moveTo(x, y) }
				current = Stroke(tool, colour, widthFor(), path, mutableListOf(x, y))
				invalidate()
				return true
			}
			MotionEvent.ACTION_MOVE -> {
				val s = current ?: return true
				s.path.lineTo(x, y)
				s.points.add(x); s.points.add(y)
				invalidate()
				return true
			}
			MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
				current?.let { strokes.add(it) }
				current = null
				invalidate()
				return true
			}
		}
		return super.onTouchEvent(event)
	}
}
