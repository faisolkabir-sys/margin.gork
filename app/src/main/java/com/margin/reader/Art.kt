package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.MetricAffectingSpan
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/* ---------- rich text: a base style plus styled parts ---------- */

/** One styled part of a text: [type] 'c' colour, 'b' bold (1/0), 'i' italic (1/0), 'p' size in points,
 *  'u' underline (1/0), 's' strike (1/0), 'h' highlight colour. */
class TSpan(var start: Int, var end: Int, val type: Char, val v: Int)

/** Text colour (on the whole text) for a part. */
class ColSpan(val c: Int) : CharacterStyle() {
	override fun updateDrawState(tp: TextPaint) { tp.color = c }
}

/** Bold on or off for a part. */
class BoldSpan(val on: Boolean) : MetricAffectingSpan() {
	override fun updateDrawState(tp: TextPaint) = apply(tp)
	override fun updateMeasureState(tp: TextPaint) = apply(tp)
	private fun apply(tp: TextPaint) = Art.face(tp, on, null)
}

/** Italic on or off for a part. */
class ItalSpan(val on: Boolean) : MetricAffectingSpan() {
	override fun updateDrawState(tp: TextPaint) = apply(tp)
	override fun updateMeasureState(tp: TextPaint) = apply(tp)
	private fun apply(tp: TextPaint) = Art.face(tp, null, on)
}

/** Size in points for a part; [k] turns points into the units being drawn in (1 on the page). */
class PtSpan(val pt: Int, val k: Float = 1f) : MetricAffectingSpan() {
	override fun updateDrawState(tp: TextPaint) { tp.textSize = pt * k }
	override fun updateMeasureState(tp: TextPaint) { tp.textSize = pt * k }
}

/** Underline for a part. */
class UnderlineSpan(val on: Boolean) : CharacterStyle() {
	override fun updateDrawState(tp: TextPaint) { tp.isUnderlineText = on }
}

/** Strike-through for a part. */
class StrikeSpan(val on: Boolean) : CharacterStyle() {
	override fun updateDrawState(tp: TextPaint) { tp.isStrikeThruText = on }
}

/** Background highlight colour for a part. */
class HighlightSpan(val c: Int) : CharacterStyle() {
	override fun updateDrawState(tp: TextPaint) { tp.bgColor = c }
}

/** How a piece of text looks: colour, bold, italic, size in points, and styled parts. */
class TextStyle(
	var color: Int = 0xFF1C1B19.toInt(),
	var bold: Boolean = false,
	var italic: Boolean = false,
	var pt: Int = 11,
	val spans: MutableList<TSpan> = ArrayList(),
	/** 0 sans, 1 comic (hand-written look), 2 serif. */
	var font: Int = 0,
) {
	fun copy() = TextStyle(color, bold, italic, pt, spans.map { TSpan(it.start, it.end, it.type, it.v) }.toMutableList(), font)

	/** Only the base look (no styled parts), e.g. to remember for the next note. */
	fun base() = TextStyle(color, bold, italic, pt, ArrayList(), font)

	fun json(): String {
		val o = JSONObject().put("c", color).put("b", if (bold) 1 else 0).put("i", if (italic) 1 else 0).put("pt", pt)
		if (font != 0) o.put("f", font)
		if (spans.isNotEmpty()) {
			val a = JSONArray()
			for (s in spans) a.put(JSONArray().put(s.start).put(s.end).put(s.type.toString()).put(s.v))
			o.put("sp", a)
		}
		return o.toString()
	}

	/** Colour, bold, italic, size, underline, strike, highlight at [pos] (the last styled part wins).
	 *  Indices: 0 colour, 1 bold, 2 italic, 3 pt, 4 underline, 5 strike, 6 highlight colour (0 = none). */
	fun at(pos: Int): IntArray {
		val r = intArrayOf(color, if (bold) 1 else 0, if (italic) 1 else 0, pt, 0, 0, 0)
		for (s in spans) if (pos >= s.start && pos < s.end) when (s.type) {
			'c' -> r[0] = s.v
			'b' -> r[1] = s.v
			'i' -> r[2] = s.v
			'p' -> r[3] = s.v
			'u' -> r[4] = s.v
			's' -> r[5] = s.v
			'h' -> r[6] = s.v
		}
		return r
	}

	/** The text as PDF rich text (XHTML), so Adobe and others show the same style. */
	fun rich(text: String): String {
		val cuts = sortedSetOf(0, text.length)
		for (s in spans) { cuts.add(s.start.coerceIn(0, text.length)); cuts.add(s.end.coerceIn(0, text.length)) }
		val sb = StringBuilder()
		val list = cuts.toList()
		for (k in 0 until list.size - 1) {
			val a = list[k]; val b = list[k + 1]
			if (a >= b) continue
			val v = at(a)
			var css = "font-size:" + v[3] + "pt;color:" + String.format("#%06X", v[0] and 0xFFFFFF) +
				(if (v[1] == 1) ";font-weight:bold" else "") + (if (v[2] == 1) ";font-style:italic" else "") +
				(if (v[4] == 1) ";text-decoration:underline" else "") + (if (v[5] == 1) ";text-decoration:line-through" else "")
			if (v[6] != 0) css += ";background-color:" + String.format("#%06X", v[6] and 0xFFFFFF)
			sb.append("<span style=\"").append(css).append("\">").append(esc(text.substring(a, b))).append("</span>")
		}
		val base = "font-size:" + pt + "pt;color:" + String.format("#%06X", color and 0xFFFFFF)
		return "<?xml version=\"1.0\"?><body xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:xfa=\"http://www.xfa.org/schema/xfa-data/1.0/\" xfa:APIVersion=\"Acrobat:11.0.0\" xfa:spec=\"2.0.2\"><p style=\"$base\">$sb</p></body>"
	}

	private fun esc(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br/>")

	/** [text] with this style's parts as Android spans; [k] turns points into drawing units. */
	fun spanned(text: String, k: Float = 1f): SpannableString {
		val sp = SpannableString(text)
		for (s in spans) {
			val a = s.start.coerceIn(0, text.length); val b = s.end.coerceIn(0, text.length)
			if (a >= b) continue
			val span: Any = when (s.type) {
				'c' -> ColSpan(s.v)
				'b' -> BoldSpan(s.v == 1)
				'i' -> ItalSpan(s.v == 1)
				'u' -> UnderlineSpan(s.v == 1)
				's' -> StrikeSpan(s.v == 1)
				'h' -> HighlightSpan(s.v)
				else -> PtSpan(s.v, k)
			}
			sp.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
		}
		return sp
	}

	companion object {
		const val KEY = "MgnStyle"

		fun parse(js: String?): TextStyle? = try {
			if (js.isNullOrEmpty()) null else JSONObject(js).let { o ->
				val pt = if (o.has("pt")) o.optInt("pt", 11) else when (o.optInt("s", 1)) { 0 -> 8; 2 -> 15; else -> 11 }
				val st = TextStyle(o.optInt("c", 0xFF1C1B19.toInt()), o.optInt("b") == 1, o.optInt("i") == 1, pt.coerceIn(4, 96), ArrayList(), o.optInt("f"))
				val a = o.optJSONArray("sp")
				if (a != null) for (k in 0 until a.length()) {
					val x = a.getJSONArray(k)
					st.spans.add(TSpan(x.getInt(0), x.getInt(1), x.getString(2).firstOrNull() ?: 'c', x.getInt(3)))
				}
				st
			}
		} catch (_: Throwable) { null }

		/** Reads the styled parts back from an edited text (Margin's own spans). */
		fun fromSpanned(s: Spanned, base: TextStyle): TextStyle {
			val st = base.base()
			for (x in s.getSpans(0, s.length, Any::class.java)) {
				val a = s.getSpanStart(x); val b = s.getSpanEnd(x)
				if (a < 0 || b <= a) continue
				when (x) {
					is ColSpan -> st.spans.add(TSpan(a, b, 'c', x.c))
					is BoldSpan -> st.spans.add(TSpan(a, b, 'b', if (x.on) 1 else 0))
					is ItalSpan -> st.spans.add(TSpan(a, b, 'i', if (x.on) 1 else 0))
					is PtSpan -> st.spans.add(TSpan(a, b, 'p', x.pt))
					is UnderlineSpan -> st.spans.add(TSpan(a, b, 'u', if (x.on) 1 else 0))
					is StrikeSpan -> st.spans.add(TSpan(a, b, 's', if (x.on) 1 else 0))
					is HighlightSpan -> st.spans.add(TSpan(a, b, 'h', x.c))
				}
			}
			return st
		}
	}
}

/** Where a note points: a website, or a place in this or another PDF (known by its Library key). */
class NoteLink(val kind: Char, val url: String = "", val key: String = "", val name: String = "", val page: Int = 0, val y: Float = 0f, val label: String = "",
	/** The PDF's address (content:// or file://), to find it when its Library key changed. */
	val uri: String = "") {
	val isWeb: Boolean get() = kind == 'u'

	/** What the chip shows. */
	fun chip(currentKey: String?): String = when {
		isWeb -> url.removePrefix("https://").removePrefix("http://").take(40)
		label.isNotEmpty() && key == currentKey -> label
		label.isNotEmpty() -> Files.prettyName(name).take(24) + " · " + label
		key == currentKey -> "p." + (page + 1)
		else -> Files.prettyName(name).take(24) + " · p." + (page + 1)
	}

	fun json(): String = Art.ascii(JSONObject().put("k", kind.toString()).put("u", url).put("key", key).put("n", name)
		.put("p", page).put("y", y.toDouble()).put("l", label).put("uri", uri).toString())

	/** As clipboard text. */
	fun clip(): String = if (isWeb) url else "margin://link?d=" + Uri.encode(json())

	companion object {
		const val KEY = "MgnLink"
		fun parse(js: String?): NoteLink? = try {
			if (js.isNullOrEmpty()) null else JSONObject(js).let { o ->
				NoteLink(o.optString("k", "p").firstOrNull() ?: 'p', o.optString("u"), o.optString("key"), o.optString("n"),
					o.optInt("p"), o.optDouble("y", 0.0).toFloat(), o.optString("l"), o.optString("uri"))
			}
		} catch (_: Throwable) { null }

		/** A link from clipboard text: a Margin place link or a web address. */
		fun fromClip(t: String?): NoteLink? {
			val s = t?.trim() ?: return null
			if (s.startsWith("margin://link?d=")) return parse(Uri.decode(s.removePrefix("margin://link?d=")))
			if ((s.startsWith("http://") || s.startsWith("https://")) && !s.contains(' ') && s.length < 2000) return NoteLink('u', url = s)
			return null
		}
	}
}

/**
 * Margin's own objects on a page: callouts, text boxes, typewriter text, pictures and stamps.
 * They are saved as standard annotations (FreeText or Stamp) whose look Margin draws itself;
 * these details are kept in the annotation (key [KEY]) so Margin can edit them again.
 */
class Obj(
	var kind: Int,
	var box: RectF,
	var tipX: Float = Float.NaN,
	var tipY: Float = Float.NaN,
	var color: Int = Color.BLACK,
	var style: TextStyle = TextStyle(),
	var solid: Boolean = false,
	var design: Int = 0,
	/** A text box that belongs to a picture (moves with it): the picture's annotation id. */
	var group: Int = 0,
	var label: String = "",
	var text: String = "",
	var pics: Int = 0,
	/** Pointer end: 0 arrowhead, 1 dot. */
	var tipStyle: Int = 0,
	/** A callout made from a highlight's note: the highlight's id (the note goes back there). */
	var src: Int = 0,
	/** Pointer line: 0 straight, 1 curved, 2 elbow (two straight parts at a right angle). */
	var lineKind: Int = 0,
	/** The curve's control point (NaN: a gentle curve chosen by Margin). */
	var cx: Float = Float.NaN,
	var cy: Float = Float.NaN,
	var dashed: Boolean = false,
	/** Line thickness 0 thin, 1 normal, 2 bold; arrowhead size 0 S, 1 M, 2 L. */
	var lineW: Int = 1,
	var head: Int = 1,
	/** A label on the box ("Exam", "Tip"…) and its colour. */
	var tag: String = "",
	var tagColor: Int = 0,
) {
	val hasTip: Boolean get() = !tipX.isNaN()
	val isText: Boolean get() = kind == CALLOUT || kind == TEXTBOX || kind == TYPEWRITER

	fun copy() = Obj(kind, RectF(box), tipX, tipY, color, style.copy(), solid, design, group, label, text, pics, tipStyle, src,
		lineKind, cx, cy, dashed, lineW, head, tag, tagColor)

	/** Bubbles draw a tail to the point instead of a line. */
	val bubbly: Boolean get() = kind == CALLOUT && design in 4..8

	fun json(): String = JSONObject()
		.put("v", 3).put("k", kind)
		.put("bx", box.left.toDouble()).put("by", box.top.toDouble()).put("bw", box.width().toDouble()).put("bh", box.height().toDouble())
		.put("t", if (hasTip) 1 else 0).put("tx", if (hasTip) tipX.toDouble() else 0.0).put("ty", if (hasTip) tipY.toDouble() else 0.0)
		.put("c", color).put("st", style.json()).put("so", if (solid) 1 else 0).put("d", design).put("g", group)
		.put("ts", tipStyle).put("src", src)
		.put("lk", lineKind).put("cx", if (cx.isNaN()) -99999.0 else cx.toDouble()).put("cy", if (cy.isNaN()) -99999.0 else cy.toDouble())
		.put("da", if (dashed) 1 else 0).put("lw", lineW).put("hd", head).put("tg", tag).put("tc", tagColor)
		.put("l", label)
		.toString().let { Art.ascii(it) }

	companion object {
		const val KEY = "MgnObj"
		const val CALLOUT = 0
		const val TEXTBOX = 1
		const val TYPEWRITER = 2
		const val PICTURE = 3
		const val STAMP = 4

		/** Designs: 0 Box, 1 Rounded (older), 2 Tag (older), 3 Minimal, 4 Bubble (older), 5 Speech, 6 Thought, 7 Shout, 8 Whisper, 9 Caption, 10 Paper. */
		val DESIGNS = arrayOf("Box", "Rounded", "Tag", "Minimal", "Bubble", "Speech", "Thought", "Shout", "Whisper", "Caption", "Paper")
		/** The designs offered for new callouts, in order. */
		val CHOICES = intArrayOf(3, 0, 5, 6, 7, 8, 9, 10)

		fun parse(js: String?, text: String): Obj? = try {
			if (js.isNullOrEmpty()) null else {
				val o = JSONObject(js)
				val bx = o.getDouble("bx").toFloat(); val by = o.getDouble("by").toFloat()
				val tip = o.optInt("t") == 1
				Obj(o.optInt("k"), RectF(bx, by, bx + o.getDouble("bw").toFloat(), by + o.getDouble("bh").toFloat()),
					if (tip) o.getDouble("tx").toFloat() else Float.NaN, if (tip) o.getDouble("ty").toFloat() else Float.NaN,
					o.optInt("c", Color.BLACK), TextStyle.parse(o.optString("st")) ?: TextStyle(), o.optInt("so") == 1,
					o.optInt("d"), o.optInt("g"),
					o.optString("l").replace(Regex("\\\\u([0-9a-fA-F]{4})")) { m -> m.groupValues[1].toInt(16).toChar().toString() },
					text, 0, o.optInt("ts"), o.optInt("src"),
					o.optInt("lk"), o.optDouble("cx", -99999.0).let { if (it < -99998) Float.NaN else it.toFloat() },
					o.optDouble("cy", -99999.0).let { if (it < -99998) Float.NaN else it.toFloat() },
					o.optInt("da") == 1, o.optInt("lw", 1), o.optInt("hd", 1),
					o.optString("tg").replace(Regex("\\\\u([0-9a-fA-F]{4})")) { m -> m.groupValues[1].toInt(16).toChar().toString() }, o.optInt("tc"))
			}
		} catch (_: Throwable) { null }

		/** Older callouts (saved by the first version) as objects. */
		fun parseOld(js: String?, text: String): Obj? = try {
			if (js.isNullOrEmpty()) null else {
				val o = JSONObject(js)
				val bx = o.getDouble("bx").toFloat(); val by = o.getDouble("by").toFloat()
				val tip = o.optInt("t", 1) == 1
				val pt = when (o.optInt("s", 1)) { 0 -> 8; 2 -> 15; else -> 11 }
				Obj(CALLOUT, RectF(bx, by, bx + o.getDouble("bw").toFloat(), by + o.getDouble("bh").toFloat()),
					if (tip) o.getDouble("tx").toFloat() else Float.NaN, if (tip) o.getDouble("ty").toFloat() else Float.NaN,
					o.optInt("c", Color.BLACK), TextStyle(pt = pt), o.optInt("cl", 0) == 0, 0, 0, "", text)
			}
		} catch (_: Throwable) { null }
	}
}

/** Drawing Margin's objects (used for the saved look and for the live preview while editing or dragging). */
object Art {
	const val INK = 0xFF1C1B19.toInt()
	const val PAD = 4f

	/** JSON with every non-ASCII character escaped (PDF strings stay plain ASCII). */
	fun ascii(s: String): String {
		val sb = StringBuilder(s.length + 16)
		for (ch in s) if (ch.code < 128) sb.append(ch) else sb.append(String.format("\\u%04x", ch.code))
		return sb.toString()
	}

	/** Sets bold and/or italic on a paint, keeping what is not given. */
	fun face(tp: TextPaint, bold: Boolean?, italic: Boolean?) {
		val cur = tp.typeface?.style ?: 0
		var s = cur
		if (bold != null) s = if (bold) s or Typeface.BOLD else s and Typeface.BOLD.inv()
		if (italic != null) s = if (italic) s or Typeface.ITALIC else s and Typeface.ITALIC.inv()
		if (s != cur) tp.typeface = Typeface.create(tp.typeface ?: Typeface.SANS_SERIF, s)
	}

	/** The font family: 0 sans, 1 comic ("casual", hand-written look), 2 serif. */
	fun family(font: Int): Typeface = when (font) {
		1 -> Typeface.create("casual", Typeface.NORMAL) ?: Typeface.SANS_SERIF
		2 -> Typeface.SERIF
		else -> Typeface.SANS_SERIF
	}

	fun paint(st: TextStyle): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
		textSize = st.pt.toFloat()
		color = st.color
		val f = (if (st.bold) Typeface.BOLD else 0) or (if (st.italic) Typeface.ITALIC else 0)
		typeface = Typeface.create(family(st.font), f)
	}

	@Suppress("DEPRECATION")
	fun layout(text: String, st: TextStyle, width: Float): StaticLayout =
		StaticLayout(if (text.isEmpty()) SpannableString(" ") else st.spanned(text), paint(st), Math.ceil(maxOf(10f, width).toDouble()).toInt(),
			Layout.Alignment.ALIGN_NORMAL, 1.15f, 0f, false)

	private fun pad(o: Obj) = when {
		o.kind == Obj.TYPEWRITER -> 1f
		o.kind == Obj.CALLOUT && o.design == 3 -> PAD + 2f
		o.kind == Obj.CALLOUT && (o.design == 5 || o.design == 8 || o.design == 4) -> PAD + 2f
		o.kind == Obj.CALLOUT && o.tag.isNotEmpty() -> PAD + 1.5f
		o.kind == Obj.TEXTBOX && o.design == EXCERPT -> PAD + 2.5f
		else -> PAD
	}

	/** The width the text wants on one line per paragraph (plus padding). */
	fun naturalWidth(o: Obj): Float {
		val p = paint(o.style)
		val sp = o.style.spanned(o.text.ifEmpty { "  " })
		var w = 0f
		var a = 0
		val s = sp.toString()
		while (a <= s.length) {
			var b = s.indexOf('\n', a)
			if (b < 0) b = s.length
			w = maxOf(w, Layout.getDesiredWidth(sp, a, b, p))
			a = b + 1
		}
		return w + 2 * pad(o) + 2f
	}

	/** Width from the text (between [minW] and [maxW]), then the height. */
	fun autoSize(o: Obj, minW: Float, maxW: Float) {
		val w = naturalWidth(o).coerceIn(minW, maxOf(minW, maxW))
		o.box.right = o.box.left + w
		fit(o)
	}

	/** Sets the box height to fit the text (text objects), or the stamp's size to its label. */
	fun fit(o: Obj) {
		when (o.kind) {
			Obj.CALLOUT, Obj.TEXTBOX, Obj.TYPEWRITER -> {
				val pad = pad(o)
				val l = layout(o.text, o.style, o.box.width() - 2 * pad)
				o.box.bottom = o.box.top + l.height + 2 * pad + (if (o.label.isNotEmpty()) CHIP_H + 2f else 0f)
			}
			Obj.STAMP -> {
				val h = if (o.box.height() >= 8f) o.box.height() else 24f
				val p = paint(TextStyle(o.color, true, false, 14)).apply { textSize = h * 0.58f }
				var w = p.measureText(o.label) + h * (if (o.design == 2) 0.9f else 0.67f)
				if (o.design == 2) w = maxOf(w, h)
				o.box.right = o.box.left + w
				o.box.bottom = o.box.top + h
			}
		}
	}

	/** Everything the object draws, including the pointer and arrowhead. */
	fun bounds(o: Obj): RectF {
		val r = RectF(o.box)
		if (o.kind == Obj.CALLOUT) {
			// Clouds, bursts and shadows reach outside the box.
			val out = when (o.design) { 6 -> o.box.height().coerceAtMost(o.box.width()) * 0.4f + 2f; 7 -> 11f; 10 -> 4f; else -> 0f }
			r.inset(-out, -out)
			if (o.tag.isNotEmpty()) r.top = minOf(r.top, o.box.top - 8f)
			if (o.hasTip) {
				r.union(o.tipX, o.tipY)
				// The curve itself, not its control point (which can lie far away, even off the page).
				control(o)?.let { (cx, cy) ->
					val (sx, sy) = edgePoint(o.box, cx, cy)
					for (i in 1..15) {
						val t = i / 16f; val u = 1f - t
						r.union(u * u * sx + 2 * u * t * cx + t * t * o.tipX, u * u * sy + 2 * u * t * cy + t * t * o.tipY)
					}
				}
			}
		}
		r.inset(-6f, -6f)
		return r
	}

	private fun light(c: Int, a: Float): Int {
		val w = 1f - a
		return Color.rgb((Color.red(c) * a + 255 * w).toInt(), (Color.green(c) * a + 255 * w).toInt(), (Color.blue(c) * a + 255 * w).toInt())
	}

	/** Where the pointer leaves the box: the nearest point on its edge (so the line never crosses the box). */
	fun edgePoint(b: RectF, x: Float, y: Float): Pair<Float, Float> {
		val ex = x.coerceIn(b.left, b.right)
		val ey = y.coerceIn(b.top, b.bottom)
		if (!b.contains(x, y)) {
			if (ex == x) return Pair(ex, if (y < b.top) b.top else b.bottom)
			if (ey == y) return Pair(if (x < b.left) b.left else b.right, ey)
			return Pair(ex, ey)
		}
		return Pair(ex, ey)
	}

	private fun arrowhead(c: Canvas, fromX: Float, fromY: Float, x: Float, y: Float, paint: Paint, len: Float, open: Boolean, lw: Float) {
		val ang = Math.atan2((y - fromY).toDouble(), (x - fromX).toDouble())
		val w = len * 0.45f
		val bx = x - (len * Math.cos(ang)).toFloat()
		val by = y - (len * Math.sin(ang)).toFloat()
		val ax = bx + (w * Math.sin(ang)).toFloat(); val ay = by - (w * Math.cos(ang)).toFloat()
		val cx = bx - (w * Math.sin(ang)).toFloat(); val cy = by + (w * Math.cos(ang)).toFloat()
		if (open) {
			val s = Paint(paint).apply { style = Paint.Style.STROKE; strokeWidth = lw; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; pathEffect = null }
			val p = Path(); p.moveTo(ax, ay); p.lineTo(x, y); p.lineTo(cx, cy)
			c.drawPath(p, s)
		} else {
			val p = Path(); p.moveTo(x, y); p.lineTo(ax, ay); p.lineTo(cx, cy); p.close()
			c.drawPath(p, paint)
		}
	}

	private val LINE_W = floatArrayOf(0.7f, 1.1f, 1.8f)
	private val HEAD_LEN = floatArrayOf(5f, 7f, 10f)

	/** The curve's control point: the user's, or a gentle bend Margin chooses. NaN for other lines. */
	fun control(o: Obj): Pair<Float, Float>? {
		if (o.lineKind != 1 || !o.hasTip) return null
		if (!o.cx.isNaN()) return Pair(o.cx, o.cy)
		val (sx, sy) = edgePoint(o.box, o.tipX, o.tipY)
		val mx = (sx + o.tipX) / 2f; val my = (sy + o.tipY) / 2f
		val dx = o.tipX - sx; val dy = o.tipY - sy
		return Pair(mx - dy * 0.3f, my + dx * 0.3f)
	}

	/** Where the handle that bends the line is drawn (page points). */
	fun bendHandle(o: Obj): Pair<Float, Float>? {
		if (!o.hasTip || o.kind != Obj.CALLOUT || o.lineKind == 2) return null
		val c = control(o)
		val (sx, sy) = edgePoint(o.box, c?.first ?: o.tipX, c?.second ?: o.tipY)
		return if (c == null) Pair((sx + o.tipX) / 2f, (sy + o.tipY) / 2f)
		else Pair(0.25f * sx + 0.5f * c.first + 0.25f * o.tipX, 0.25f * sy + 0.5f * c.second + 0.25f * o.tipY)
	}

	/** The pointer line as a path, and the point the last part comes from (for the arrowhead's direction). */
	private fun leaderPath(o: Obj): Pair<Path, Pair<Float, Float>> {
		val p = Path()
		val c = control(o)
		when {
			c != null -> {
				val (sx, sy) = edgePoint(o.box, c.first, c.second)
				p.moveTo(sx, sy); p.quadTo(c.first, c.second, o.tipX, o.tipY)
				return Pair(p, c)
			}
			o.lineKind == 2 -> {
				val (sx, sy) = edgePoint(o.box, o.tipX, o.tipY)
				val side = sx == o.box.left || sx == o.box.right
				val kx = if (side) o.tipX else sx
				val ky = if (side) sy else o.tipY
				p.moveTo(sx, sy)
				if (Math.abs(kx - o.tipX) + Math.abs(ky - o.tipY) > 1f && Math.abs(kx - sx) + Math.abs(ky - sy) > 1f) { p.lineTo(kx, ky); p.lineTo(o.tipX, o.tipY); return Pair(p, Pair(kx, ky)) }
				p.lineTo(o.tipX, o.tipY)
				return Pair(p, Pair(sx, sy))
			}
			else -> {
				val (sx, sy) = edgePoint(o.box, o.tipX, o.tipY)
				p.moveTo(sx, sy); p.lineTo(o.tipX, o.tipY)
				return Pair(p, Pair(sx, sy))
			}
		}
	}

	/** The pointer: line (straight, curved or elbow, solid or dashed) and its end (arrowhead, open arrow, dot or nothing). */
	fun drawLeader(c: Canvas, o: Obj, strong: Boolean, widthScale: Float = 1f) {
		if (o.kind != Obj.CALLOUT || !o.hasTip || o.bubbly) return
		val lw = LINE_W[o.lineW.coerceIn(0, 2)] * widthScale * (if (strong) 1.15f else 1f)
		val col = o.color or 0xFF000000.toInt()
		val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
			style = Paint.Style.STROKE; strokeWidth = lw; color = col; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
			if (o.dashed) pathEffect = android.graphics.DashPathEffect(floatArrayOf(lw * 3.5f + 1.5f, lw * 2.5f + 1.2f), 0f)
		}
		val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = col }
		val (path, from) = leaderPath(o)
		c.drawPath(path, stroke)
		val len = HEAD_LEN[o.head.coerceIn(0, 2)] * (0.85f + 0.15f * o.lineW) * widthScale
		when (o.tipStyle) {
			1 -> c.drawCircle(o.tipX, o.tipY, len * 0.32f, fill)
			2 -> arrowhead(c, from.first, from.second, o.tipX, o.tipY, fill, len, true, lw)
			3 -> { }
			else -> arrowhead(c, from.first, from.second, o.tipX, o.tipY, fill, len, false, lw)
		}
	}

	/* ----- comic shapes ----- */

	/** A speech-bubble tail from the box edge to the tip (curving through the control point when there is one). */
	private fun tailPath(o: Obj, width: Float): Path {
		val b = o.box
		val c = control(o)
		val (ex, ey) = edgePoint(b, c?.first ?: o.tipX, c?.second ?: o.tipY)
		// Move the base a little inside the box so the tail joins the bubble.
		val ix = ex.coerceIn(b.left + width + 3f, maxOf(b.left + width + 3f, b.right - width - 3f))
		val iy = ey.coerceIn(b.top + width + 3f, maxOf(b.top + width + 3f, b.bottom - width - 3f))
		val side = ex == b.left || ex == b.right
		val ax: Float; val ay: Float; val bx: Float; val by: Float
		if (side) { val x0 = if (ex == b.left) b.left + 4f else b.right - 4f; ax = x0; ay = iy - width; bx = x0; by = iy + width }
		else { val y0 = if (ey == b.top) b.top + 4f else b.bottom - 4f; ax = ix - width; ay = y0; bx = ix + width; by = y0 }
		val p = Path()
		p.moveTo(ax, ay)
		if (c != null) {
			p.quadTo(c.first - (bx - ax) * 0.3f, c.second - (by - ay) * 0.3f, o.tipX, o.tipY)
			p.quadTo(c.first + (bx - ax) * 0.3f, c.second + (by - ay) * 0.3f, bx, by)
		} else {
			val mx = (ax + bx) / 2f; val my = (ay + by) / 2f
			p.quadTo((mx + o.tipX) / 2f - (bx - ax) * 0.15f, (my + o.tipY) / 2f - (by - ay) * 0.15f, o.tipX, o.tipY)
			p.lineTo(bx, by)
		}
		p.close()
		return p
	}

	/** A cloud around the box: round bumps along its edge. */
	private fun cloudPath(b: RectF): Path {
		val r = maxOf(4f, minOf(b.height(), b.width()) * 0.28f)
		val out = Path()
		out.addRoundRect(b, r, r, Path.Direction.CW)
		val stepX = maxOf(1, Math.round(b.width() / (r * 1.5f)))
		val stepY = maxOf(1, Math.round(b.height() / (r * 1.5f)))
		for (k in 0..stepX) {
			val x = b.left + b.width() * k / stepX
			val c1 = Path(); c1.addCircle(x, b.top + r * 0.35f, r, Path.Direction.CW); out.op(c1, Path.Op.UNION)
			val c2 = Path(); c2.addCircle(x, b.bottom - r * 0.35f, r, Path.Direction.CW); out.op(c2, Path.Op.UNION)
		}
		for (k in 1 until stepY) {
			val y = b.top + b.height() * k / stepY
			val c1 = Path(); c1.addCircle(b.left + r * 0.35f, y, r, Path.Direction.CW); out.op(c1, Path.Op.UNION)
			val c2 = Path(); c2.addCircle(b.right - r * 0.35f, y, r, Path.Direction.CW); out.op(c2, Path.Op.UNION)
		}
		return out
	}

	/** A burst (shout) around the box: points out from its edge; one long point reaches the tip. */
	private fun burstPath(o: Obj): Path {
		val b = RectF(o.box); b.inset(-3f, -3f)
		val spike = 7f
		val pts = ArrayList<FloatArray>()
		val per = 2f * (b.width() + b.height())
		val n = maxOf(12, Math.round(per / 10f) / 2 * 2)
		for (k in 0 until n) {
			var d = per * k / n
			val x: Float; val y: Float; var nx = 0f; var ny = 0f
			when {
				d < b.width() -> { x = b.left + d; y = b.top; ny = -1f }
				d < b.width() + b.height() -> { d -= b.width(); x = b.right; y = b.top + d; nx = 1f }
				d < 2 * b.width() + b.height() -> { d -= b.width() + b.height(); x = b.right - d; y = b.bottom; ny = 1f }
				else -> { d -= 2 * b.width() + b.height(); x = b.left; y = b.bottom - d; nx = -1f }
			}
			val out = if (k % 2 == 0) spike else 0f
			pts.add(floatArrayOf(x + nx * out, y + ny * out))
		}
		if (o.hasTip) {
			// The point nearest the tip becomes the long one.
			var best = 0; var bd = Float.MAX_VALUE
			for ((i, q) in pts.withIndex()) if (i % 2 == 0) { val dd = Math.hypot((q[0] - o.tipX).toDouble(), (q[1] - o.tipY).toDouble()).toFloat(); if (dd < bd) { bd = dd; best = i } }
			pts[best] = floatArrayOf(o.tipX, o.tipY)
		}
		val p = Path()
		p.moveTo(pts[0][0], pts[0][1])
		for (i in 1 until pts.size) p.lineTo(pts[i][0], pts[i][1])
		p.close()
		return p
	}

	/** A small label on the box's top edge ("Exam", "Tip"…). */
	private fun drawTag(c: Canvas, o: Obj) {
		if (o.tag.isEmpty()) return
		val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 7f; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); color = Color.WHITE }
		val w = tp.measureText(o.tag) + 7f
		val h = 10f
		val x = o.box.left + 5f
		val y = o.box.top - h * 0.6f
		val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (if (o.tagColor != 0) o.tagColor else o.color) or 0xFF000000.toInt() }
		c.drawRoundRect(RectF(x, y, x + w, y + h), h / 2f, h / 2f, bg)
		c.drawText(o.tag, x + 3.5f, y + h * 0.72f, tp)
	}

	/** Draws [o] on a canvas whose units are page points. [picture] is used for PICTURE objects. */
	fun draw(c: Canvas, o: Obj, picture: Bitmap? = null, withText: Boolean = true) {
		val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.9f; color = o.color; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
		val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
		val b = o.box
		when (o.kind) {
			Obj.CALLOUT -> {
				drawLeader(c, o, false)
				stroke.strokeWidth = LINE_W[o.lineW.coerceIn(0, 2)] * 0.85f
				when (o.design) {
					1 -> { // Rounded (older)
						if (o.solid) { fill.color = Color.WHITE; c.drawRoundRect(b, 5f, 5f, fill) }
						c.drawRoundRect(b, 5f, 5f, stroke)
					}
					2 -> { // Tag (older): a light fill in the colour
						fill.color = light(o.color, 0.85f)
						c.drawRoundRect(b, 2.5f, 2.5f, fill)
					}
					3 -> { // Minimal: no border, a thin bar in the colour on the left
						if (o.solid) { fill.color = Color.WHITE; c.drawRect(b, fill) }
						fill.color = o.color
						c.drawRoundRect(RectF(b.left, b.top + 1f, b.left + 2f, b.bottom - 1f), 1f, 1f, fill)
					}
					4, 5, 8 -> { // Speech bubble (and whisper: dashed), the tail reaches the tip
						val r = minOf(9f, b.height() / 2f)
						val shape = Path(); shape.addRoundRect(b, r, r, Path.Direction.CW)
						if (o.hasTip) shape.op(tailPath(o, minOf(6f, b.height() / 3f)), Path.Op.UNION)
						fill.color = if (o.solid || o.design != 4) Color.WHITE else light(o.color, 0.18f)
						if (o.design == 8) fill.color = if (o.solid) Color.WHITE else light(o.color, 0.08f)
						if (o.solid || o.design != 8) c.drawPath(shape, fill)
						if (o.design == 8) stroke.pathEffect = android.graphics.DashPathEffect(floatArrayOf(3f, 2.2f), 0f)
						c.drawPath(shape, stroke)
						stroke.pathEffect = null
					}
					6 -> { // Thought: a cloud, small round puffs lead to the tip
						val shape = cloudPath(b)
						fill.color = Color.WHITE
						c.drawPath(shape, fill)
						c.drawPath(shape, stroke)
						if (o.hasTip) {
							val ctl = control(o)
							val (ex, ey) = edgePoint(b, ctl?.first ?: o.tipX, ctl?.second ?: o.tipY)
							val big = minOf(4f, b.height() / 4f)
							for ((k, t) in floatArrayOf(0.3f, 0.62f, 0.9f).withIndex()) {
								val px: Float; val py: Float
								if (ctl != null) { val u = 1 - t; px = u * u * ex + 2 * u * t * ctl.first + t * t * o.tipX; py = u * u * ey + 2 * u * t * ctl.second + t * t * o.tipY }
								else { px = ex + (o.tipX - ex) * t; py = ey + (o.tipY - ey) * t }
								val rr = big * (1f - k * 0.3f)
								c.drawCircle(px, py, rr, fill); c.drawCircle(px, py, rr, stroke)
							}
						}
					}
					7 -> { // Shout: a burst, filled light, one long point to the tip
						val shape = burstPath(o)
						fill.color = if (o.solid) Color.WHITE else light(o.color, 0.28f)
						c.drawPath(shape, fill)
						stroke.strokeWidth = maxOf(stroke.strokeWidth, 1.1f)
						stroke.strokeJoin = Paint.Join.MITER
						c.drawPath(shape, stroke)
					}
					9 -> { // Comic caption: a box filled with a light colour, dark border
						fill.color = light(o.color, 0.35f)
						c.drawRect(b, fill)
						stroke.color = 0xFF2A2A2A.toInt()
						c.drawRect(b, stroke)
					}
					10 -> { // Paper note: light paper with a shadow and a folded corner
						val sh = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x30000000 }
						c.drawRect(RectF(b.left + 2f, b.top + 2.5f, b.right + 2f, b.bottom + 2.5f), sh)
						val fold = minOf(7f, b.height() / 3f)
						val paper = Path(); paper.moveTo(b.left, b.top); paper.lineTo(b.right, b.top); paper.lineTo(b.right, b.bottom - fold); paper.lineTo(b.right - fold, b.bottom); paper.lineTo(b.left, b.bottom); paper.close()
						fill.color = light(o.color, 0.3f)
						c.drawPath(paper, fill)
						val f2 = Path(); f2.moveTo(b.right, b.bottom - fold); f2.lineTo(b.right - fold, b.bottom - fold); f2.lineTo(b.right - fold, b.bottom); f2.close()
						fill.color = light(o.color, 0.55f)
						c.drawPath(f2, fill)
					}
					else -> { // Box
						if (o.solid) { fill.color = Color.WHITE; c.drawRect(b, fill) }
						c.drawRect(b, stroke)
					}
				}
				if (withText) drawText(c, o.text, o.style, b, pad(o))
				drawTag(c, o)
				if (o.pics > 0) picBadge(c, b.right, b.top, o.color)
			}
			Obj.TEXTBOX -> {
				if (o.design == EXCERPT) {
					// A piece taken from a PDF: a soft tint and a bar down its left side, no frame.
					fill.color = (o.color and 0x00FFFFFF) or 0x12000000
					c.drawRect(b, fill)
					fill.color = o.color or 0xFF000000.toInt()
					c.drawRect(b.left, b.top, b.left + 1.6f, b.bottom, fill)
				} else {
					if (o.solid) { fill.color = Color.WHITE; c.drawRect(b, fill) }
					c.drawRect(b, stroke)
				}
				if (withText) drawText(c, o.text, o.style, b, pad(o))
				drawBackChip(c, o)
				if (o.pics > 0) picBadge(c, b.right, b.top, o.color)
			}
			Obj.TYPEWRITER -> {
				if (o.solid) { fill.color = Color.WHITE; c.drawRect(b, fill) }
				if (withText) drawText(c, o.text, o.style, b, 1f)
			}
			Obj.STAMP -> {
				// Design: 0 box, 1 text only, 2 round. Everything scales with the box height.
				val h = b.height()
				stroke.strokeWidth = maxOf(1.1f, h * 0.067f)
				val inner = RectF(b.left + stroke.strokeWidth / 2f, b.top + stroke.strokeWidth / 2f, b.right - stroke.strokeWidth / 2f, b.bottom - stroke.strokeWidth / 2f)
				if (o.solid) { fill.color = Color.WHITE; if (o.design == 2) c.drawOval(inner, fill) else c.drawRoundRect(inner, h * 0.17f, h * 0.17f, fill) }
				when (o.design) {
					1 -> { }
					2 -> c.drawOval(inner, stroke)
					else -> c.drawRoundRect(inner, h * 0.17f, h * 0.17f, stroke)
				}
				val p = paint(TextStyle(o.color, true, false, 14)).apply { textSize = h * 0.58f; textAlign = Paint.Align.CENTER }
				c.drawText(o.label, b.centerX(), b.centerY() + h * 0.2f, p)
			}
			Obj.PICTURE -> {
				if (picture != null) c.drawBitmap(picture, null, b, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
				stroke.color = 0x55000000; stroke.strokeWidth = 0.6f
				c.drawRect(b, stroke)
				drawBackChip(c, o)
			}
		}
	}

	/** Text box design for a piece taken from a PDF into a notebook. */
	const val EXCERPT = 1
	const val CHIP_H = 9f

	/** The small "↩ Book · p.42" label of a piece in a notebook (its [Obj.label]): where it is drawn. */
	fun chipRect(o: Obj): RectF? {
		if (o.label.isEmpty() || !(o.kind == Obj.TEXTBOX || o.kind == Obj.PICTURE)) return null
		val p = chipPaint(o)
		val w = p.measureText(o.label) + 6f
		val x = o.box.left + (if (o.kind == Obj.PICTURE) 3f else pad(o))
		val y = o.box.bottom - CHIP_H - (if (o.kind == Obj.PICTURE) 3f else 2f)
		return RectF(x, y, minOf(o.box.right - 2f, x + w), y + CHIP_H)
	}

	private fun chipPaint(o: Obj) = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 6.2f; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); color = o.color or 0xFF000000.toInt() }

	private fun drawBackChip(c: Canvas, o: Obj) {
		val r = chipRect(o) ?: return
		val p = chipPaint(o)
		val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
		val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.5f; color = (o.color and 0x00FFFFFF) or 0x99000000.toInt() }
		c.drawRoundRect(r, CHIP_H / 2f, CHIP_H / 2f, bg)
		c.drawRoundRect(r, CHIP_H / 2f, CHIP_H / 2f, line)
		c.save()
		c.clipRect(r)
		c.drawText(o.label, r.left + 3f, r.centerY() + 2.2f, p)
		c.restore()
	}

	/** Where the text starts inside the box (page points from the box's top-left corner). */
	fun textInset(o: Obj): Float = pad(o)

	private fun drawText(c: Canvas, text: String, st: TextStyle, b: RectF, pad: Float) {
		val l = layout(text, st, b.width() - 2 * pad)
		c.save()
		c.translate(b.left + pad, b.top + pad)
		l.draw(c)
		c.restore()
	}

	/** A small picture symbol in a corner: this object holds pictures. */
	private fun picBadge(c: Canvas, x: Float, y: Float, col: Int) {
		val r = RectF(x - 9f, y - 5f, x + 3f, y + 4f)
		val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
		val s = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f; color = col }
		c.drawRoundRect(r, 1.5f, 1.5f, bg)
		c.drawRoundRect(r, 1.5f, 1.5f, s)
		val m = Path()
		m.moveTo(r.left + 1.5f, r.bottom - 1.5f); m.lineTo(r.left + 4.5f, r.top + 4f); m.lineTo(r.left + 7f, r.bottom - 3f)
		m.lineTo(r.left + 8.5f, r.bottom - 4.5f); m.lineTo(r.right - 1.5f, r.bottom - 1.5f)
		c.drawPath(m, s)
		c.drawCircle(r.right - 3f, r.top + 2.6f, 0.9f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col })
	}

	/** Renders [o] (with its pointer) to a transparent picture; returns it with the page area it covers. */
	fun render(o: Obj, picture: Bitmap? = null, maxPx: Float = 1600f): Pair<Bitmap, RectF> {
		val r = bounds(o)
		val k = minOf(4f, maxPx / maxOf(r.width(), r.height()))
		val bm = Bitmap.createBitmap(maxOf(1, Math.ceil((r.width() * k).toDouble()).toInt()), maxOf(1, Math.ceil((r.height() * k).toDouble()).toInt()), Bitmap.Config.ARGB_8888)
		val c = Canvas(bm)
		c.scale(k, k)
		c.translate(-r.left, -r.top)
		draw(c, o, picture)
		return Pair(bm, r)
	}

	fun png(bm: Bitmap): ByteArray = ByteArrayOutputStream().also { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

	/* ---------- placing a callout ---------- */

	/**
	 * Places for a callout box of [w]×[h] pointing at ([tx], [ty]) on a page whose area is [page],
	 * best first: beside the text in a margin, above or below the line, then diagonals. [lines] are
	 * the page's text lines; places that cover text come last.
	 */
	fun places(tx: Float, ty: Float, w: Float, h: Float, page: RectF, lines: List<RectF>): List<RectF> {
		val m = 6f
		val textL = lines.minOfOrNull { it.left } ?: (page.left + 50f)
		val textR = lines.maxOfOrNull { it.right } ?: (page.right - 50f)
		fun at(l: Float, t: Float): RectF {
			val x = l.coerceIn(page.left + m, maxOf(page.left + m, page.right - m - w))
			val y = t.coerceIn(page.top + m, maxOf(page.top + m, page.bottom - m - h))
			return RectF(x, y, x + w, y + h)
		}
		val c = listOf(
			at(maxOf(textR + 8f, tx + 24f), ty - h / 2f),          // right margin
			at(minOf(textL - 8f - w, tx - 24f - w), ty - h / 2f),  // left margin
			at(tx - w / 2f, ty - h - 26f),                          // above
			at(tx - w / 2f, ty + 26f),                              // below
			at(tx + 24f, ty - h - 26f), at(tx - w - 24f, ty - h - 26f),
			at(tx + 24f, ty + 26f), at(tx - w - 24f, ty + 26f),
		)
		fun covered(r: RectF): Float {
			var s = 0f
			val x = RectF()
			for (l in lines) if (x.setIntersect(r, l)) s += x.width() * x.height()
			return s
		}
		val unique = ArrayList<RectF>()
		for (r in c) if (unique.none { Math.abs(it.left - r.left) < 4f && Math.abs(it.top - r.top) < 4f } && !r.contains(tx, ty)) unique.add(r)
		return unique.withIndex().sortedBy { (i, r) -> covered(r) * 4f + i * 30f + Math.hypot((r.centerX() - tx).toDouble(), (r.centerY() - ty).toDouble()).toFloat() * 0.2f }.map { it.value }
	}

	/* ---------- pictures ---------- */

	/** A picture prepared for saving in the PDF: at most [max] pixels on its long side, JPEG. */
	fun jpeg(bm: Bitmap, max: Int = 1600): ByteArray {
		val s = minOf(1f, max.toFloat() / maxOf(bm.width, bm.height))
		val b = if (s < 1f) Bitmap.createScaledBitmap(bm, maxOf(1, (bm.width * s).toInt()), maxOf(1, (bm.height * s).toInt()), true) else bm
		// JPEG has no transparency: put the picture on white.
		val flat = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
		Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
		val out = ByteArrayOutputStream()
		flat.compress(Bitmap.CompressFormat.JPEG, 86, out)
		if (b !== bm) b.recycle()
		flat.recycle()
		return out.toByteArray()
	}

	/** Reads a picture from any content address (gallery, clipboard, camera), turned upright and not too large. */
	fun load(ctx: Context, uri: Uri, max: Int = 2400): Bitmap? = try {
		val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
		var sample = 1
		while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
		val bm = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
		if (bm == null) null else {
			var deg = 0
			try {
				ctx.contentResolver.openInputStream(uri)?.use {
					val ex = android.media.ExifInterface(it)
					deg = when (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
				}
			} catch (_: Throwable) { }
			if (deg == 0) bm else Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
		}
	} catch (_: Throwable) { null }

	fun decode(bytes: ByteArray, max: Int = 0): Bitmap? = try {
		if (max <= 0) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else {
			val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
			BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
			var sample = 1
			while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
			BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
		}
	} catch (_: Throwable) { null }
}

/** The last 20 captures, kept in the app's own storage, to put into any note in any PDF. */
object Clips {
	private const val MAX = 20

	private fun dir(ctx: Context) = java.io.File(ctx.filesDir, "clips").apply { mkdirs() }

	fun list(ctx: Context): List<java.io.File> =
		(dir(ctx).listFiles() ?: emptyArray()).filter { it.name.endsWith(".jpg") }.sortedByDescending { it.lastModified() }

	fun add(ctx: Context, bm: Bitmap) {
		try {
			val f = java.io.File(dir(ctx), "clip-" + System.currentTimeMillis() + ".jpg")
			java.io.FileOutputStream(f).use { it.write(Art.jpeg(bm, 1800)) }
			for (old in list(ctx).drop(MAX)) old.delete()
		} catch (_: Throwable) { }
	}

	fun load(f: java.io.File, max: Int = 2400): Bitmap? = try { Art.decode(f.readBytes(), max) } catch (_: Throwable) { null }
}
