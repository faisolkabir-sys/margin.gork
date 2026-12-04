package com.margin.reader

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** The look from the approved canvas: warm paper colours, line icons, thin borders, no heavy shadows. */
object Ui {
	const val GROUND = 0xFFE9E6DF.toInt()
	const val PANEL = 0xFFF7F5F0.toInt()
	const val INK = 0xFF1C1B19.toInt()
	const val MUTED = 0xFF6B6862.toInt()
	const val LINE = 0xFFD9D5CC.toInt()
	const val ACCENT = 0xFF0F766E.toInt()
	const val ACCENT_SOFT = 0x1F0F766E
	const val MARK = 0xFFE07B39.toInt()
	const val DARK_BAR = 0xF21C1B19.toInt()

	val SANS: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
	val SANS_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
	val SERIF: Typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)

	fun dp(c: Context, v: Float): Int =
		TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.resources.displayMetrics).toInt()

	fun dpf(c: Context, v: Float): Float =
		TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.resources.displayMetrics)

	fun round(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = LINE): GradientDrawable =
		GradientDrawable().apply {
			setColor(color)
			cornerRadius = radius
			if (stroke > 0) setStroke(stroke, strokeColor)
		}

	fun ripple(content: Drawable?, radius: Float = 0f): Drawable {
		val mask = if (radius > 0f) round(Color.WHITE, radius) else ColorDrawable(Color.WHITE)
		return RippleDrawable(ColorStateList.valueOf(0x22000000), content, mask)
	}

	fun text(c: Context, s: CharSequence, sizeSp: Float = 15f, color: Int = INK, face: Typeface = SANS): TextView =
		TextView(c).apply {
			text = s
			setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
			setTextColor(color)
			typeface = face
			includeFontPadding = false
		}

	fun icon(c: Context, res: Int, tint: Int = INK, sizeDp: Float = 44f, onClick: (View) -> Unit): ImageView =
		ImageView(c).apply {
			setImageResource(res)
			imageTintList = ColorStateList.valueOf(tint)
			scaleType = ImageView.ScaleType.CENTER
			background = ripple(null, dpf(c, sizeDp / 2))
			layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
			isClickable = true
			setOnClickListener { onClick(it) }
		}

	/** A tile with an icon over a label, for docks and sheets. */
	fun tile(c: Context, res: Int, label: String, tint: Int = INK, onClick: (View) -> Unit): LinearLayout =
		LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			background = ripple(null, dpf(c, 10f))
			setPadding(dp(c, 10f), dp(c, 6f), dp(c, 10f), dp(c, 6f))
			addView(ImageView(c).apply {
				setImageResource(res)
				imageTintList = ColorStateList.valueOf(tint)
			}, LinearLayout.LayoutParams(dp(c, 24f), dp(c, 24f)))
			addView(text(c, label, 11.5f, tint).apply { setPadding(0, dp(c, 4f), 0, 0) })
			isClickable = true
			setOnClickListener { onClick(it) }
		}

	fun button(c: Context, label: String, filled: Boolean, onClick: (View) -> Unit): TextView =
		text(c, label, 14.5f, if (filled) Color.WHITE else ACCENT, SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			val r = dpf(c, 22f)
			background = ripple(if (filled) round(ACCENT, r) else round(Color.TRANSPARENT, r, dp(c, 1f), LINE), r)
			setPadding(dp(c, 18f), 0, dp(c, 18f), 0)
			minHeight = dp(c, 44f)
			isClickable = true
			setOnClickListener { onClick(it) }
		}

	fun line(c: Context, vertical: Boolean = false): View = View(c).apply {
		setBackgroundColor(LINE)
		layoutParams = if (vertical) LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT)
		else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
	}

	fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

	fun flp(w: Int, h: Int, gravity: Int) = FrameLayout.LayoutParams(w, h, gravity)

	const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
	const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
}
