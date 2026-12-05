package com.margin.reader

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Settings: the four colours (and colour sets), reading defaults, saving. */
class SettingsActivity : Activity() {

	private lateinit var body: LinearLayout

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		val c = this
		val root = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 12f), 0)
			minimumHeight = Ui.dp(c, 56f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { finish() })
		top.addView(Ui.text(c, "Settings", 24f, Ui.INK, Ui.SERIF).apply { setPadding(Ui.dp(c, 8f), 0, 0, 0) })
		root.addView(top)
		body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), 0, Ui.dp(c, 20f), Ui.dp(c, 40f)) }
		val sv = ScrollView(c).apply { addView(body) }
		root.addView(sv, Ui.lp(Ui.MATCH, 0, 1f))
		setContentView(root)
		window.statusBarColor = Ui.GROUND
		build()
	}

	private fun header(s: String) = Ui.text(this, s, 13f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(context, 26f), 0, Ui.dp(context, 10f)) }

	private fun card(): LinearLayout = LinearLayout(this).apply {
		orientation = LinearLayout.VERTICAL
		background = Ui.round(Ui.PANEL, Ui.dpf(context, 14f), Ui.dp(context, 1f), Ui.LINE)
		setPadding(Ui.dp(context, 16f), Ui.dp(context, 8f), Ui.dp(context, 16f), Ui.dp(context, 8f))
	}

	private fun build() {
		val c = this
		body.removeAllViews()

		/* ---------- colours ---------- */
		body.addView(header("COLOURS"))
		body.addView(Ui.text(c, "These four colours are used for highlights, underlines, the pen, notes and callouts. A name is optional; the Notes panel can filter by it.", 13f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		val cols = Store.colours(c)
		val names = Store.colourNames(c)
		val box = card()
		for (i in 0..3) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = Ui.dp(c, 56f) }
			row.addView(View(c).apply {
				background = Ui.ripple(Ui.round(cols[i], Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 16f))
				isClickable = true
				setOnClickListener { pickColour(cols[i]) { nc -> val all = Store.colours(c); all[i] = nc; Store.setColours(c, all); build() } }
			}, LinearLayout.LayoutParams(Ui.dp(c, 32f), Ui.dp(c, 32f)).apply { rightMargin = Ui.dp(c, 14f) })
			row.addView(EditText(c).apply {
				setText(names[i])
				hint = "Colour " + (i + 1) + " name (optional)"
				setSingleLine()
				textSize = 15f
				background = null
				addTextChangedListener(object : TextWatcher {
					override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
					override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
					override fun afterTextChanged(s: Editable?) { val n = Store.colourNames(c); n[i] = s?.toString()?.trim() ?: ""; Store.setColourNames(c, n) }
				})
			}, Ui.lp(0, Ui.WRAP, 1f))
			row.addView(TextView(c).apply {
				text = "Change"; setTextColor(Ui.ACCENT); textSize = 14f
				setPadding(Ui.dp(c, 10f), Ui.dp(c, 10f), 0, Ui.dp(c, 10f))
				setOnClickListener { pickColour(cols[i]) { nc -> val all = Store.colours(c); all[i] = nc; Store.setColours(c, all); build() } }
			})
			box.addView(row)
			if (i < 3) box.addView(Ui.line(c))
		}
		body.addView(box)

		body.addView(Ui.text(c, "Colour sets", 14f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 18f), 0, Ui.dp(c, 8f)) })
		val strip = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		for (s in Store.PRESETS) strip.addView(setChip(s, false))
		val favs = Store.favouriteSets(c)
		for (s in favs) strip.addView(setChip(s, true))
		body.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(strip) })
		val actions = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		actions.addView(Ui.button(c, "Save as favourite", false) { saveFavourite() })
		actions.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 10f), 1))
		actions.addView(Ui.button(c, "Reset", false) { Store.setColours(c, Store.PRESETS[0].colours.copyOf()); build() })
		body.addView(actions)
		if (favs.isNotEmpty()) body.addView(Ui.text(c, "Long-press a favourite to delete it.", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, 0) })

		/* ---------- reading ---------- */
		body.addView(header("READING"))
		val rd = card()
		rd.addView(Sheets.switchRow(c, "Find new PDFs when Margin opens (Library → ↻ does it any time)", Store.autoScan(c)) { Store.setAutoScan(c, it) })
		rd.addView(Ui.text(c, "Page slider", 14f).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		rd.addView(segment(arrayOf("Horizontal (bottom)", "Vertical (right edge)"), if (Store.sliderVertical(c)) 1 else 0) { Store.setSliderVertical(c, it == 1) })
		rd.addView(Ui.text(c, "Layout for PDFs opened for the first time (the layout button at the top changes the open PDF: layout, page colour, callouts)", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		rd.addView(segment(arrayOf("Scroll", "Single page", "Two pages"), Store.defaultLayout(c)) { Store.setDefaultLayout(c, it) })
		rd.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 8f)))
		rd.addView(Sheets.switchRow(c, "Hide bars while scrolling", Store.hideBars(c)) { Store.setHideBars(c, it) })
		rd.addView(Sheets.switchRow(c, "Keep the screen on while reading", Store.keepScreenOn(c)) { Store.setKeepScreenOn(c, it) })
		body.addView(rd)

		/* ---------- notebooks ---------- */
		body.addView(header("NOTEBOOKS"))
		val nbc = card()
		nbc.addView(Ui.text(c, "Notebook format: PDF", 14f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 4f)) })
		nbc.addView(Ui.text(c, "New notebooks are genuine PDF files. Tap a page to edit its text; the editable document is stored inside the PDF.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		nbc.addView(Ui.text(c, "Paper for new notebooks", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		nbc.addView(segment(Notebooks.PAPERS.toTypedArray(), Store.paper(c)) { Store.setPaper(c, it) })
		nbc.addView(Ui.text(c, "A book's first notebook is suggested as", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		nbc.addView(segment(arrayOf("One for the book", "One for its subject"), if (Store.subjectNotebooks(c)) 1 else 0) { Store.setSubjectNotebooks(c, it == 1) })
		nbc.addView(View(c), LinearLayout.LayoutParams(1, Ui.dp(c, 8f)))
		nbc.addView(Sheets.switchRow(c, "Highlighter: a line down the margin highlights the lines beside it", Store.marginHighlight(c)) { Store.setMarginHighlight(c, it) })

		nbc.addView(Ui.text(c, "Phone layout (width under 600 dp)", 14f).apply { setPadding(0, Ui.dp(c, 16f), 0, Ui.dp(c, 8f)) })
		nbc.addView(segment(arrayOf("Split", "Switch"), Store.phoneLayout(c)) { Store.setPhoneLayout(c, it) })
		nbc.addView(Ui.text(c, "Split: book on top, notebook below. Switch: one full screen at a time (Book | Notes).", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		nbc.addView(Sheets.switchRow(c, "Collapse notebook when I tap the book (Split mode)", Store.collapseNotebookOnTap(c)) { Store.setCollapseNotebookOnTap(c, it) })

		nbc.addView(Ui.text(c, "Draw with", 14f).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		nbc.addView(segment(arrayOf("Finger", "Stylus only", "Both"), Store.drawInput(c)) { Store.setDrawInput(c, it) })
		body.addView(nbc)

		/* ---------- the bottom bar and the long-press menus ---------- */
		body.addView(header("BOTTOM BAR"))
		body.addView(Ui.text(c, "Choose what is in the bar at the bottom of the reading screen, and its order. Everything else is under More.", 13f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		body.addView(card().apply { addView(Sheets.arrange(c, Store.BAR_ITEMS, Store.mainBar(c), 6) { Store.setMainBar(c, it) }) })
		body.addView(LinearLayout(c).apply { setPadding(0, Ui.dp(c, 8f), 0, 0); addView(Ui.button(c, "Reset", false) { Store.setMainBar(c, Store.BAR_DEFAULT); build() }) })

		body.addView(header("LONG-PRESS MENU"))
		body.addView(Ui.text(c, "On selected text: the highlight colours always come first; ⋯ holds the rest.", 13f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 8f)) })
		body.addView(card().apply { addView(Sheets.arrange(c, Store.TEXT_ITEMS, Store.textMenu(c), 7) { Store.setTextMenu(c, it) }) })
		body.addView(Ui.text(c, "On an empty place:", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 14f), 0, Ui.dp(c, 8f)) })
		body.addView(card().apply { addView(Sheets.arrange(c, Store.EMPTY_ITEMS, Store.emptyMenu(c), 8) { Store.setEmptyMenu(c, it) }) })
		body.addView(LinearLayout(c).apply { setPadding(0, Ui.dp(c, 8f), 0, 0); addView(Ui.button(c, "Reset menus", false) { Store.setTextMenu(c, Store.TEXT_DEFAULT); Store.setEmptyMenu(c, Store.EMPTY_DEFAULT); build() }) })

		/* ---------- saving ---------- */
		body.addView(header("SAVING"))
		val sv = card()
		sv.addView(Sheets.switchRow(c, "Save automatically", Store.autoSave(c)) { Store.setAutoSave(c, it) })
		sv.addView(Ui.text(c, "On: PDFs up to 80 MB are saved a few seconds after each change. Larger PDFs, and all PDFs when this is off, are saved when you switch tabs, close a PDF or leave the app.", 12.5f, Ui.MUTED).apply { setPadding(0, 0, 0, Ui.dp(c, 10f)) })
		body.addView(sv)

		/* ---------- about ---------- */
		body.addView(header("ABOUT"))
		val v = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Throwable) { "" }
		body.addView(Ui.text(c, "Margin $v — built on MuPDF. Licence: GNU AGPL 3.0. If you give this app to anyone, you must also give them its full source code.", 13f, Ui.MUTED))
	}

	private fun setChip(s: Store.ColourSet, fav: Boolean): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			background = Ui.ripple(Ui.round(Ui.PANEL, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 12f))
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			val dots = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			for (col in s.colours) dots.addView(View(c).apply { background = Ui.round(col, Ui.dpf(c, 7f), 1, Ui.LINE) },
				LinearLayout.LayoutParams(Ui.dp(c, 14f), Ui.dp(c, 14f)).apply { setMargins(Ui.dp(c, 2f), 0, Ui.dp(c, 2f), 0) })
			addView(dots)
			addView(Ui.text(c, s.name, 12.5f, Ui.INK).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) })
			isClickable = true
			setOnClickListener { Store.setColours(c, s.colours.copyOf()); build() }
			if (fav) setOnLongClickListener {
				AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete “" + s.name + "”?")
					.setPositiveButton("Delete") { _, _ -> Store.setFavouriteSets(c, Store.favouriteSets(c).filter { it.name != s.name }); build() }
					.setNegativeButton("Cancel", null).show()
				true
			}
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 8f) }
		}
	}

	private fun saveFavourite() {
		val c = this
		val e = EditText(c).apply { hint = "Name, e.g. Exam"; setSingleLine() }
		val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Save these four colours").setView(pad)
			.setPositiveButton("Save") { _, _ ->
				val name = e.text.toString().trim().ifEmpty { "My colours" }
				val sets = Store.favouriteSets(c).filter { it.name != name }.toMutableList()
				sets.add(Store.ColourSet(name, Store.colours(c)))
				Store.setFavouriteSets(c, sets)
				build()
			}
			.setNegativeButton("Cancel", null).show()
	}

	private fun segment(labels: Array<String>, selected: Int, pick: (Int) -> Unit): View {
		val c = this
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; background = Ui.round(Ui.GROUND, Ui.dpf(c, 10f)) }
		val views = ArrayList<TextView>()
		fun mark(sel: Int) {
			for ((i, v) in views.withIndex()) {
				v.background = if (i == sel) Ui.round(Color.WHITE, Ui.dpf(c, 8f), Ui.dp(c, 1f), Ui.LINE) else null
				v.setTextColor(if (i == sel) Ui.INK else Ui.MUTED)
			}
		}
		for ((i, l) in labels.withIndex()) {
			val v = Ui.text(c, l, 13.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER
				setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f))
				isClickable = true
				setOnClickListener { mark(i); pick(i) }
			}
			views.add(v)
			row.addView(v, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 3f), Ui.dp(c, 3f), Ui.dp(c, 3f), Ui.dp(c, 3f)) })
		}
		mark(selected)
		return row
	}

	private fun pickColour(initial: Int, done: (Int) -> Unit) = Sheets.pickColour(this, "Choose a colour", initial, done)
}
