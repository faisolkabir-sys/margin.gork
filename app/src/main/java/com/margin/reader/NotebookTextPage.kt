package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Html
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import org.json.JSONObject

/** Rich text model for Margin-created PDF notebook pages. The model is stored in the PDF page dictionary. */
object NotebookTextPage {
    data class Model(
        var html: String = "<p></p>",
        var family: String = "sans-serif",
        var size: Int = 18,
        var alignment: Int = 0,
        var lineMultiplier: Float = 1.15f,
        var paragraphGap: Float = 5f
    ) {
        fun json() = JSONObject()
            .put("v", 1).put("html", html).put("family", family).put("size", size)
            .put("alignment", alignment).put("lineMultiplier", lineMultiplier.toDouble())
            .put("paragraphGap", paragraphGap.toDouble()).toString()

        companion object {
            fun parse(raw: String?): Model = try {
                val j = JSONObject(raw ?: "")
                Model(j.optString("html", "<p></p>"), j.optString("family", "sans-serif"),
                    j.optInt("size", 18), j.optInt("alignment", 0),
                    j.optDouble("lineMultiplier", 1.15).toFloat(), j.optDouble("paragraphGap", 5.0).toFloat())
            } catch (_: Throwable) { Model() }
        }
    }

    @Suppress("DEPRECATION")
    fun fromHtml(html: String): Spanned = if (android.os.Build.VERSION.SDK_INT >= 24)
        Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY) else Html.fromHtml(html)

    @Suppress("DEPRECATION")
    fun toHtml(text: Spanned): String = if (android.os.Build.VERSION.SDK_INT >= 24)
        Html.toHtml(text, Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE) else Html.toHtml(text)

    /** Render through Android's shaping engine so Bengali conjuncts and other complex scripts are shaped. */
    fun render(context: Context, model: Model, pageWidthPt: Float = Notebooks.W, pageHeightPt: Float = Notebooks.H): Bitmap {
        val scale = 2f
        val width = (pageWidthPt * scale).toInt().coerceAtLeast(1)
        val height = (pageHeightPt * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        val margin = 72f
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.rgb(28, 27, 25)
            textSize = model.size.coerceIn(6, 72) * scale
            typeface = Typeface.create(model.family, Typeface.NORMAL)
        }
        val spanned = fromHtml(model.html)
        val alignment = when (model.alignment) {
            1 -> Layout.Alignment.ALIGN_CENTER
            2 -> Layout.Alignment.ALIGN_OPPOSITE
            3 -> Layout.Alignment.ALIGN_NORMAL
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val contentWidth = (width - margin * 2).toInt().coerceAtLeast(1)
        val spacing = model.lineMultiplier.coerceIn(0.8f, 2.5f)
        val gap = model.paragraphGap.coerceIn(0f, 40f) * scale
        val layout = if (android.os.Build.VERSION.SDK_INT >= 26) {
            StaticLayout.Builder.obtain(spanned, 0, spanned.length, paint, contentWidth)
                .setAlignment(alignment)
                .setIncludePad(false)
                .setLineSpacing(gap, spacing)
                .setBreakStrategy(android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NORMAL)
                .setJustificationMode(if (model.alignment == 3) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE)
                .build()
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            StaticLayout.Builder.obtain(spanned, 0, spanned.length, paint, contentWidth)
                .setAlignment(alignment).setIncludePad(false).setLineSpacing(gap, spacing).build()
        } else {
            @Suppress("DEPRECATION")
            StaticLayout(spanned, paint, contentWidth, alignment, spacing, gap, false)
        }
        canvas.save()
        canvas.translate(margin, margin)
        layout.draw(canvas)
        canvas.restore()
        return bitmap
    }
}
