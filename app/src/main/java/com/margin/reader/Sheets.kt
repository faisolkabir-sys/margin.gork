package com.margin.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Bottom sheets and small dialogs in the canvas style. */
object Sheets {

	/** A sheet that slides up from the bottom, with a title and any content. */
	fun bottom(a: Activity, title: String, content: View): Dialog {
		val d = Dialog(a)
		d.requestWindowFeature(Window.FEATURE_NO_TITLE)
		val box = LinearLayout(a).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(a, 18f))
			setPadding(Ui.dp(a, 20f), Ui.dp(a, 10f), Ui.dp(a, 20f), Ui.dp(a, 24f))
		}
		box.addView(View(a).apply { background = Ui.round(Ui.LINE, Ui.dpf(a, 2f)) },
			LinearLayout.LayoutParams(Ui.dp(a, 36f), Ui.dp(a, 4f)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = Ui.dp(a, 12f) })
		box.addView(Ui.text(a, title, 17f, Ui.INK, Ui.SERIF).apply { setPadding(0, 0, 0, Ui.dp(a, 12f)) })
		box.addView(content)
		d.setContentView(box)
		d.window?.let { w ->
			w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
			w.setGravity(Gravity.BOTTOM)
			val wide = a.resources.displayMetrics.widthPixels
			w.setLayout(minOf(wide, Ui.dp(a, 560f)), WindowManager.LayoutParams.WRAP_CONTENT)
			w.setDimAmount(0.25f)
		}
		d.show()
		return d
	}

	/** A row with a label and a switch. */
	fun switchRow(c: Context, label: String, on: Boolean, change: (Boolean) -> Unit): View =
		LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			minimumHeight = Ui.dp(c, 48f)
			addView(Ui.text(c, label, 15f), Ui.lp(0, Ui.WRAP, 1f))
			val s = Switch(c).apply { isChecked = on; setOnCheckedChangeListener { _, v -> change(v) } }
			addView(s)
			setOnClickListener { s.toggle() }
		}

	/** A plain row that runs [run] when tapped. */
	fun row(c: Context, icon: Int, label: String, run: () -> Unit): View =
		LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			minimumHeight = Ui.dp(c, 50f)
			background = Ui.ripple(null, Ui.dpf(c, 10f))
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			addView(android.widget.ImageView(c).apply {
				setImageResource(icon)
				imageTintList = android.content.res.ColorStateList.valueOf(Ui.INK)
			}, LinearLayout.LayoutParams(Ui.dp(c, 24f), Ui.dp(c, 24f)).apply { rightMargin = Ui.dp(c, 16f) })
			addView(Ui.text(c, label, 15f))
			isClickable = true
			setOnClickListener { run() }
		}

	fun askNumber(a: Activity, title: String, hint: String, ok: (Int) -> Unit) {
		val e = EditText(a).apply {
			inputType = InputType.TYPE_CLASS_NUMBER
			this.hint = hint
			setSingleLine()
		}
		val pad = LinearLayout(a).apply { setPadding(Ui.dp(a, 20f), Ui.dp(a, 8f), Ui.dp(a, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		val d = AlertDialog.Builder(a, R.style.MarginDialog)
			.setTitle(title)
			.setView(pad)
			.setPositiveButton("Go") { _, _ -> e.text.toString().toIntOrNull()?.let(ok) }
			.setNegativeButton("Cancel", null)
			.create()
		e.setOnEditorActionListener { _, _, _ -> e.text.toString().toIntOrNull()?.let(ok); d.dismiss(); true }
		d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
		d.show()
	}

	fun askPassword(a: Activity, wrong: Boolean, ok: (String) -> Unit, cancel: () -> Unit) {
		val e = EditText(a).apply {
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
			hint = "Password"
			setSingleLine()
		}
		val pad = LinearLayout(a).apply { setPadding(Ui.dp(a, 20f), Ui.dp(a, 8f), Ui.dp(a, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		AlertDialog.Builder(a, R.style.MarginDialog)
			.setTitle(if (wrong) "Wrong password, try again" else "This PDF needs a password")
			.setView(pad)
			.setCancelable(false)
			.setPositiveButton("Open") { _, _ -> ok(e.text.toString()) }
			.setNegativeButton("Cancel") { _, _ -> cancel() }
			.show()
	}

	/** Long text (the Open log) with a Copy button. */
	fun textDialog(a: Activity, title: String, body: String) {
		val tv = TextView(a).apply {
			text = body
			setTextIsSelectable(true)
			typeface = android.graphics.Typeface.MONOSPACE
			textSize = 12f
			setTextColor(Ui.INK)
			setPadding(Ui.dp(a, 20f), Ui.dp(a, 8f), Ui.dp(a, 20f), Ui.dp(a, 8f))
		}
		val sv = ScrollView(a).apply { addView(tv) }
		AlertDialog.Builder(a, R.style.MarginDialog)
			.setTitle(title)
			.setView(sv)
			.setPositiveButton("Copy") { _, _ ->
				val cm = a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
				cm.setPrimaryClip(ClipData.newPlainText(title, body))
				Toast.makeText(a, "Copied", Toast.LENGTH_SHORT).show()
			}
			.setNegativeButton("Close", null)
			.show()
	}

	fun hstack(c: Context, vararg views: View): LinearLayout = LinearLayout(c).apply {
		orientation = LinearLayout.HORIZONTAL
		for (v in views) addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
	}

	/** A simple colour picker: swatches plus a hex code. */
	fun pickColour(a: Activity, title: String, initial: Int, done: (Int) -> Unit) {
		val c = a
		val swatches = intArrayOf(
			0xFFFFD60A.toInt(), 0xFFFFEB3B.toInt(), 0xFFFFE58A.toInt(), 0xFFFF9F0A.toInt(), 0xFFFF6B5E.toInt(), 0xFFFF3B30.toInt(),
			0xFFFF5FA2.toInt(), 0xFFF5B8CF.toInt(), 0xFFB07CF0.toInt(), 0xFFAF52DE.toInt(), 0xFF5E5CE6.toInt(), 0xFF1E5EFF.toInt(),
			0xFF4AA3FF.toInt(), 0xFFA9D4F5.toInt(), 0xFF64D2FF.toInt(), 0xFF30D5C8.toInt(), 0xFF0F766E.toInt(), 0xFF34C759.toInt(),
			0xFFA8E6B8.toInt(), 0xFF00E676.toInt(), 0xFF8E8E93.toInt(), 0xFFA2845E.toInt(), 0xFF1C1B19.toInt(), 0xFFD7263D.toInt()
		)
		var chosen = initial
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 10f), Ui.dp(c, 20f), 0) }
		val preview = View(c).apply { background = Ui.round(chosen, Ui.dpf(c, 10f), 1, Ui.LINE) }
		val hex = EditText(c).apply {
			setText(String.format("#%06X", chosen and 0xFFFFFF))
			setSingleLine()
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
		}
		fun set(col: Int, fromHex: Boolean) {
			chosen = col or 0xFF000000.toInt()
			preview.background = Ui.round(chosen, Ui.dpf(c, 10f), 1, Ui.LINE)
			if (!fromHex) hex.setText(String.format("#%06X", chosen and 0xFFFFFF))
		}
		var row: LinearLayout? = null
		for ((k, col) in swatches.withIndex()) {
			if (k % 6 == 0) { row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; box.addView(row) }
			row!!.addView(View(c).apply {
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 16f), 1, Ui.LINE), Ui.dpf(c, 16f))
				isClickable = true
				setOnClickListener { set(col, false) }
			}, LinearLayout.LayoutParams(0, Ui.dp(c, 36f), 1f).apply { setMargins(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f)) })
		}
		val hr = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		hr.addView(preview, LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 32f)).apply { rightMargin = Ui.dp(c, 12f) })
		hr.addView(hex, Ui.lp(0, Ui.WRAP, 1f))
		box.addView(hr)
		hex.addTextChangedListener(object : TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: Editable?) {
				val t = s?.toString()?.trim()?.removePrefix("#") ?: return
				if (t.length == 6) t.toIntOrNull(16)?.let { set(it, true) }
			}
		})
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle(title).setView(box)
			.setPositiveButton("OK") { _, _ -> done(chosen) }
			.setNegativeButton("Cancel", null).show()
	}

	/**
	 * Arranging a list: the items in [shown] (top first) are in the bar or menu, the others go under
	 * "More". Each row has a switch and ▲▼. [onChange] gets the new shown list after every change.
	 */
	fun arrange(c: Context, all: List<String>, shown: List<String>, max: Int, onChange: (List<String>) -> Unit): LinearLayout {
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val cur = shown.toMutableList()
		fun build() {
			box.removeAllViews()
			box.addView(Ui.text(c, if (max < 99) "SHOWN · TOP FIRST (UP TO $max)" else "SHOWN · TOP FIRST", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 6f), 0, Ui.dp(c, 4f)) })
			val rest = all.filter { it !in cur }
			for ((i, id) in (cur + rest).withIndex()) {
				val on = i < cur.size
				if (i == cur.size) box.addView(Ui.text(c, "UNDER “MORE”", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(0, Ui.dp(c, 14f), 0, Ui.dp(c, 4f)) })
				val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = Ui.dp(c, 46f) }
				row.addView(android.widget.ImageView(c).apply {
					setImageResource(Store.itemIcon(id))
					imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.INK else Ui.MUTED)
				}, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { rightMargin = Ui.dp(c, 14f) })
				row.addView(Ui.text(c, Store.itemLabel(id), 15f, if (on) Ui.INK else Ui.MUTED), Ui.lp(0, Ui.WRAP, 1f))
				if (on) {
					fun arrow(s: String, enabled: Boolean, move: () -> Unit) = Ui.text(c, s, 15f, if (enabled) Ui.ACCENT else Ui.LINE, Ui.SANS_MEDIUM).apply {
						gravity = Gravity.CENTER
						setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f))
						isClickable = enabled
						background = Ui.ripple(null, Ui.dpf(c, 16f))
						setOnClickListener { move(); onChange(cur.toList()); build() }
					}
					row.addView(arrow("▲", i > 0) { val x = cur.removeAt(i); cur.add(i - 1, x) })
					row.addView(arrow("▼", i < cur.size - 1) { val x = cur.removeAt(i); cur.add(i + 1, x) })
				}
				row.addView(Switch(c).apply {
					isChecked = on
					setOnCheckedChangeListener { _, v ->
						if (v) { if (cur.size >= max) { Toast.makeText(c, "At most $max here", Toast.LENGTH_SHORT).show(); isChecked = false; return@setOnCheckedChangeListener }; cur.add(id) }
						else cur.remove(id)
						onChange(cur.toList())
						box.post { build() }
					}
				})
				box.addView(row)
			}
		}
		build()
		return box
	}
}
