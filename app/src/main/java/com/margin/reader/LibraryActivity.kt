package com.margin.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

/** Home screen: shows at once. Continue reading, Recent / Favourites / Folders, and Open PDF. */
class LibraryActivity : Activity() {

	companion object {
		const val EXTRA_PICK = "pick"
		const val EXTRA_EXIT = "exit"
		private const val REQ_OPEN = 11
		private const val REQ_FOLDER = 12
		private const val REQ_PERM = 13
		/* Tab numbers (kept so the saved tab still works): shown as Recent · All · Favourites · Folders · Subjects. */
		private const val T_RECENT = 0; private const val T_FAV = 1; private const val T_FOLDERS = 2; private const val T_ALL = 3; private const val T_SUBJECTS = 4
		private val TAB_ORDER = listOf(T_RECENT, T_ALL, T_FAV, T_FOLDERS, T_SUBJECTS)
	}

	/** An open folder or subject group (Folders / Subjects tabs). */
	private var group: String? = null
	private var scanning = false
	private var scanAfterPerm = false
	private val prepTried = HashSet<String>()
	private val prepIo = Executors.newSingleThreadExecutor()

	private lateinit var search: EditText
	private lateinit var cont: LinearLayout
	private lateinit var tabViews: List<TextView>
	private lateinit var body: FrameLayout
	private var tab = 0
	private var filter = ""

	/* Folders tab: the folder being browsed (null = list of added folders). */
	private var folder: FolderRef? = null
	private val folderPath = ArrayList<Pair<String, String>>() // (documentId, name)
	private var folderEntries: List<Entry> = emptyList()

	private class Entry(val name: String, val docId: String, val dir: Boolean, val size: Long)

	private val main = Handler(Looper.getMainLooper())
	private val io = Executors.newSingleThreadExecutor()
	private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
		override fun sizeOf(key: String, value: Bitmap) = value.byteCount
	}

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		if (intent?.getBooleanExtra(EXTRA_EXIT, false) == true) { finishAndRemoveTask(); return }
		tab = Store.libraryTab(this).let { if (it in TAB_ORDER) it else T_RECENT }
		buildUi()
		if (saved == null && intent?.getBooleanExtra(EXTRA_PICK, false) == true) pickPdf()
		else if (saved == null && Store.autoScan(this) && hasStorage()) updateLibrary(quiet = true)
	}

	override fun onNewIntent(i: Intent?) {
		super.onNewIntent(i)
		// "Close Margin" in the reader: close the whole app.
		if (i?.getBooleanExtra(EXTRA_EXIT, false) == true) { finishAndRemoveTask(); return }
		if (i?.getBooleanExtra(EXTRA_PICK, false) == true) pickPdf()
	}

	override fun onResume() {
		super.onResume()
		refresh()
	}

	override fun onDestroy() {
		io.shutdownNow()
		prepIo.shutdownNow()
		super.onDestroy()
	}

	override fun onBackPressed() {
		when {
			group != null -> { group = null; showBody() }
			folder != null -> folderUp()
			else -> super.onBackPressed()
		}
	}

	/* ---------- screen ---------- */

	private fun buildUi() {
		val c = this
		val root = FrameLayout(c).apply { fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 18f), Ui.dp(c, 20f), 0) }

		val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		head.addView(Ui.text(c, "Library", 32f, Ui.INK, Ui.SERIF), Ui.lp(0, Ui.WRAP, 1f))
		head.addView(Ui.icon(c, R.drawable.ic_refresh) { updateLibrary(false) }.apply { contentDescription = "Update library" })
		head.addView(Ui.icon(c, R.drawable.ic_settings) { startActivity(Intent(c, SettingsActivity::class.java)) })
		col.addView(head)
		search = EditText(c).apply {
			hint = "Search your PDFs"
			setSingleLine()
			textSize = 15f
			setTextColor(Ui.INK)
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
			compoundDrawablePadding = Ui.dp(c, 10f)
			addTextChangedListener(object : TextWatcher {
				override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun afterTextChanged(s: Editable?) { filter = s?.toString()?.trim() ?: ""; showBody() }
			})
		}
		col.addView(search, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(c, 14f) })

		cont = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		col.addView(cont, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = Ui.dp(c, 16f) })

		val tabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val names = mapOf(T_RECENT to "Recent", T_ALL to "All", T_FAV to "Favourites", T_FOLDERS to "Folders", T_SUBJECTS to "Subjects")
		tabViews = TAB_ORDER.map { i ->
			Ui.text(c, names[i] ?: "", 15f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
				setPadding(0, Ui.dp(c, 14f), Ui.dp(c, 22f), Ui.dp(c, 10f))
				isClickable = true
				setOnClickListener { setTab(i) }
			}
		}
		for (t in tabViews) tabs.addView(t)
		col.addView(android.widget.HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(tabs) })
		col.addView(Ui.line(c))

		body = FrameLayout(c)
		col.addView(body, Ui.lp(Ui.MATCH, 0, 1f))
		root.addView(col, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))

		val open = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.ACCENT, Ui.dpf(c, 26f)), Ui.dpf(c, 26f))
			setPadding(Ui.dp(c, 18f), 0, Ui.dp(c, 22f), 0)
			elevation = Ui.dpf(c, 3f)
			addView(ImageView(c).apply { setImageResource(R.drawable.ic_open) }, LinearLayout.LayoutParams(Ui.dp(c, 24f), Ui.dp(c, 24f)).apply { rightMargin = Ui.dp(c, 8f) })
			addView(Ui.text(c, "Open PDF", 15f, Color.WHITE, Ui.SANS_MEDIUM))
			isClickable = true
			setOnClickListener { pickPdf() }
		}
		root.addView(open, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 52f), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, Ui.dp(c, 20f), Ui.dp(c, 20f)) })

		setContentView(root)
		window.statusBarColor = Ui.GROUND
	}

	private fun setTab(i: Int) {
		tab = i
		Store.setLibraryTab(this, i)
		group = null
		if (i != T_FOLDERS) { folder = null; folderPath.clear() }
		showBody()
	}

	private fun refresh() {
		showContinue()
		showBody()
	}

	/* ---------- Continue reading ---------- */

	private fun showContinue() {
		cont.removeAllViews()
		val b = Store.recent(this).firstOrNull { it.opened > 0 && !it.isMissing } ?: return
		val c = this
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 16f), Ui.dp(c, 12f))
			isClickable = true
			setOnClickListener { openBook(b) }
		}
		val img = ImageView(c).apply {
			scaleType = ImageView.ScaleType.CENTER_CROP
			background = Ui.round(Color.WHITE, Ui.dpf(c, 4f), 1, Ui.LINE)
		}
		card.addView(img, LinearLayout.LayoutParams(Ui.dp(c, 58f), Ui.dp(c, 78f)).apply { rightMargin = Ui.dp(c, 14f) })
		loadThumb(b.key, img)
		val txt = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		txt.addView(Ui.text(c, "Continue reading", 12f, Ui.ACCENT, Ui.SANS_MEDIUM))
		txt.addView(Ui.text(c, Files.prettyName(b.name), 16.5f, Ui.INK, Ui.SERIF).apply { maxLines = 2; setPadding(0, Ui.dp(c, 5f), 0, Ui.dp(c, 5f)) })
		var meta = if (b.pages > 0) "Page " + (b.page + 1) + " of " + b.pages + " · " + Math.round(b.progress * 100) + "%" else "Not opened yet"
		if (b.notes > 0) meta += " · " + b.notes + (if (b.notes == 1) " note" else " notes")
		txt.addView(Ui.text(c, meta, 12.5f, Ui.MUTED))
		txt.addView(ProgressLine(c, b.progress), LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 3f)).apply { topMargin = Ui.dp(c, 9f) })
		card.addView(txt, Ui.lp(0, Ui.WRAP, 1f))
		cont.addView(card)
	}

	/* ---------- tabs ---------- */

	private fun showBody() {
		for ((i, t) in tabViews.withIndex()) {
			val on = TAB_ORDER[i] == tab
			t.setTextColor(if (on) Ui.ACCENT else Ui.MUTED)
			t.paintFlags = if (on) t.paintFlags or Paint.UNDERLINE_TEXT_FLAG else t.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
		}
		body.removeAllViews()
		val all = Store.books(this).toList()
		val g = group
		when {
			tab == T_RECENT -> showGrid(Store.recent(this).filter { it.opened > 0 }, "Your PDFs will show here. Tap Open PDF to start, or ↻ to find the PDFs on this tablet.")
			tab == T_FAV -> showGrid(Store.recent(this).filter { it.fav }, "No favourites yet. Long-press a PDF and choose Add to Favourites.")
			tab == T_ALL -> showGrid(all.sortedBy { Files.prettyName(it.name).lowercase() }, "No PDFs yet. Tap ↻ to find the PDFs on this tablet.")
			tab == T_FOLDERS && folder != null -> showFolders()
			filter.isNotEmpty() && (tab == T_FOLDERS || tab == T_SUBJECTS) && g == null -> showGrid(all.sortedBy { it.name.lowercase() }, "")
			tab == T_FOLDERS && g != null -> showGrid(all.filter { (Shelf.folderOf(it).ifEmpty { OTHER_PLACES }) == g }.sortedBy { it.name.lowercase() }, "This folder is empty now.", g)
			tab == T_FOLDERS -> showFolders()
			g != null -> { val cs = Store.subjects(this); showGrid(all.filter { Shelf.subjectOf(it, cs) == g }.sortedBy { it.name.lowercase() }, "No PDFs in $g now.", g) }
			else -> showSubjects()
		}
	}

	private val OTHER_PLACES = "Other places"

	private fun showGrid(all: List<Book>, emptyText: String, title: String? = null) {
		val list = if (filter.isNotEmpty()) all.filter { it.name.contains(filter, true) } else all
		val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
		body.addView(box)
		if (title != null) box.addView(Sheets.row(this, R.drawable.ic_up, title + "  ·  " + list.size) { group = null; showBody() })
		if (list.isEmpty()) {
			box.addView(empty(if (filter.isNotEmpty()) "Nothing matches “$filter”." else emptyText))
			return
		}
		val c = this
		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 140f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 14f)
			verticalSpacing = Ui.dp(c, 18f)
			setPadding(0, Ui.dp(c, 16f), 0, Ui.dp(c, 90f))
			clipToPadding = false
			selector = Ui.ripple(null)
			isVerticalScrollBarEnabled = false
		}
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = list.size
			override fun getItem(p: Int) = list[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View = bookCard(list[p], cv, parent)
		}
		grid.setOnItemClickListener { _, _, p, _ -> openBook(list[p]) }
		grid.setOnItemLongClickListener { _, v, p, _ -> bookMenu(v, list[p]); true }
		box.addView(grid, Ui.lp(Ui.MATCH, 0, 1f))
	}

	private fun bookCard(b: Book, cv: View?, parent: ViewGroup?): View {
		val c = this
		val card = (cv as? LinearLayout) ?: LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			val w = ((parent?.width ?: 0) / maxOf(1, (parent as? GridView)?.numColumns ?: 3))
			val frame = FrameLayout(c).apply { background = Ui.round(Color.WHITE, Ui.dpf(c, 6f), 1, Ui.LINE) }
			frame.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setPadding(1, 1, 1, 1) }, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			frame.addView(ImageView(c).apply { setImageResource(R.drawable.ic_star_on); visibility = View.GONE },
				FrameLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 6f), Ui.dp(c, 6f), 0) })
			frame.addView(ProgressLine(c, 0f), FrameLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 3f), Gravity.BOTTOM))
			frame.addView(Ui.text(c, "", 11f, Color.WHITE, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 7f), Ui.dp(c, 2f), Ui.dp(c, 7f), Ui.dp(c, 3f)); visibility = View.GONE },
				FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(c, 6f), Ui.dp(c, 6f), 0, 0) })
			addView(frame, LinearLayout.LayoutParams(Ui.MATCH, if (w > 0) (w * 1.32f).toInt() else Ui.dp(c, 185f)))
			addView(Ui.text(c, "", 13.5f, Ui.INK, Ui.SANS_MEDIUM).apply { maxLines = 2; setPadding(0, Ui.dp(c, 8f), 0, 0) })
			addView(Ui.text(c, "", 11.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
			layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
		}
		val frame = card.getChildAt(0) as FrameLayout
		val img = frame.getChildAt(0) as ImageView
		frame.getChildAt(1).visibility = if (b.fav) View.VISIBLE else View.GONE
		(frame.getChildAt(2) as ProgressLine).set(b.progress)
		val badge = frame.getChildAt(3) as TextView
		when {
			b.isMissing -> { badge.text = "File missing"; badge.background = Ui.round(0xFFB3261E.toInt(), Ui.dpf(c, 9f)); badge.visibility = View.VISIBLE }
			b.isFinished -> { badge.text = "Finished"; badge.background = Ui.round(0xFF2E9E5B.toInt(), Ui.dpf(c, 9f)); badge.visibility = View.VISIBLE }
			b.isNew -> { badge.text = "New"; badge.background = Ui.round(Ui.ACCENT, Ui.dpf(c, 9f)); badge.visibility = View.VISIBLE }
			else -> badge.visibility = View.GONE
		}
		(card.getChildAt(1) as TextView).text = Files.prettyName(b.name)
		var meta = if (b.pages > 0) Math.round(b.progress * 100).toString() + "%" else ""
		if (b.notes > 0) meta += (if (meta.isEmpty()) "" else " · ") + b.notes + (if (b.notes == 1) " note" else " notes")
		(card.getChildAt(2) as TextView).text = meta
		loadThumb(b.key, img)
		prepare(b)
		return card
	}

	private fun bookMenu(anchor: View, b: Book) {
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, if (b.fav) "Remove from Favourites" else "Add to Favourites")
		m.menu.add(0, 3, 1, if (b.isFinished) "Mark as not finished" else "Mark as finished")
		m.menu.add(0, 4, 2, "Subject: " + Shelf.subjectOf(b, Store.subjects(this)) + " — move to…")
		m.menu.add(0, 2, 3, "Remove from Library")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> { b.fav = !b.fav; Store.put(this, b) }
				4 -> { moveTo(b); return@setOnMenuItemClickListener true }
				3 -> {
					if (b.isFinished) { b.finished = false; if (b.pages > 1 && b.page >= b.pages - 1) b.page = 0 } else b.finished = true
					Store.put(this, b)
				}
				2 -> {
					Store.remove(this, b.key)
					try { contentResolver.releasePersistableUriPermission(Uri.parse(b.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) { }
				}
			}
			refresh()
			true
		}
		m.show()
	}

	private fun empty(s: String): View = Ui.text(this, s, 14.5f, Ui.MUTED).apply {
		gravity = Gravity.CENTER
		setPadding(Ui.dp(context, 30f), Ui.dp(context, 60f), Ui.dp(context, 30f), 0)
	}

	/* ---------- Folders ---------- */

	private fun showFolders() {
		val c = this
		val f = folder
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 90f)); clipToPadding = false }
		if (f == null) {
			val folders = Store.folders(c)
			val rows = ArrayList<View>()
			// The PDFs Margin knows, grouped by the folder they are in.
			val groups = Store.books(c).groupBy { Shelf.folderOf(it).ifEmpty { OTHER_PLACES } }
			if (groups.isNotEmpty()) {
				rows.add(section("On this tablet"))
				for ((name, l) in groups.toList().sortedWith(compareBy({ it.first == OTHER_PLACES }, { it.first.lowercase() })))
					rows.add(Sheets.row(c, R.drawable.ic_folder, name + groupInfo(l)) { group = name; showBody() })
			}
			rows.add(Sheets.row(c, R.drawable.ic_refresh, if (scanning) "Looking for PDFs…" else "Find the PDFs on this tablet") { updateLibrary(false) })
			rows.add(section("Browse a folder"))
			for (x in folders) rows.add(Sheets.row(c, R.drawable.ic_folder, x.name) { enterFolder(x) }.apply {
				setOnLongClickListener {
					val m = PopupMenu(c, this)
					m.menu.add("Remove this folder")
					m.setOnMenuItemClickListener {
						Store.removeFolder(c, x.uri)
						try { contentResolver.releasePersistableUriPermission(Uri.parse(x.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) { }
						showBody(); true
					}
					m.show(); true
				}
			})
			rows.add(Sheets.row(c, R.drawable.ic_plus, "Add a folder…") { pickFolder() })
			lv.adapter = viewsAdapter(rows)
			body.addView(lv)
			return
		}
		// Inside a folder: a back row, subfolders, then PDFs.
		val entries = folderEntries.filter { filter.isEmpty() || it.name.contains(filter, true) }
		val rows = ArrayList<View>()
		val here = folderPath.lastOrNull()?.second ?: f.name
		rows.add(Sheets.row(c, R.drawable.ic_up, here) { folderUp() })
		for (e in entries) {
			if (e.dir) rows.add(Sheets.row(c, R.drawable.ic_folder, e.name) { folderPath.add(Pair(e.docId, e.name)); loadFolder() })
			else {
				val sizeMb = if (e.size > 0) String.format(" · %.1f MB", e.size / 1048576.0) else ""
				val known = Store.find(c, e.name + "|" + e.size)
				val tag = when { known == null || known.isNew -> " · New"; known.isFinished -> " · Finished"; known.pages > 0 -> " · " + Math.round(known.progress * 100) + "%"; else -> "" }
				rows.add(Sheets.row(c, R.drawable.ic_doc, Files.prettyName(e.name) + sizeMb + tag) {
					val u = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(f.uri), e.docId)
					openUri(u)
				})
			}
		}
		if (entries.isEmpty()) rows.add(empty(if (filter.isEmpty()) "No PDFs or folders here." else "Nothing matches “$filter” in this folder."))
		lv.adapter = viewsAdapter(rows)
		body.addView(lv)
	}

	private fun section(s: String): View = Ui.text(this, s, 12.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
		setPadding(Ui.dp(context, 4f), Ui.dp(context, 18f), 0, Ui.dp(context, 6f))
	}

	/** " · 12 · 3 new · 40%" for a group of books. */
	private fun groupInfo(l: List<Book>): String {
		var s = "  ·  " + l.size
		val n = l.count { it.isNew }
		if (n > 0) s += " · $n new"
		val read = l.filter { it.pages > 0 }
		if (read.isNotEmpty()) s += " · " + Math.round(read.map { it.progress }.average() * 100) + "% read"
		return s
	}

	/* ---------- Subjects ---------- */

	private fun showSubjects() {
		val c = this
		val cs = Store.subjects(c)
		val books = Store.books(c).toList()
		// Read the words inside PDFs not looked at yet, so they can be sorted better.
		for (b in books) prepare(b)
		val by = books.groupBy { Shelf.subjectOf(it, cs) }
		val rows = ArrayList<View>()
		if (books.isEmpty()) rows.add(empty("No PDFs yet. Tap ↻ to find the PDFs on this tablet; Margin sorts them by subject."))
		val names = Shelf.allSubjects(cs).filter { by.containsKey(it) } + by.keys.filter { it !in Shelf.allSubjects(cs) }
		for (name in names.sortedWith(compareBy({ it == Shelf.OTHER }, { -(by[it]?.size ?: 0) }))) {
			val l = by[name] ?: continue
			val mine = cs.any { it.name == name }
			rows.add(Sheets.row(c, R.drawable.ic_folder, name + groupInfo(l)) { group = name; showBody() }.apply {
				if (mine) setOnLongClickListener { subjectMenu(this, name); true }
			})
		}
		val sug = Shelf.suggestions(by[Shelf.OTHER] ?: emptyList())
		if (sug.isNotEmpty()) {
			rows.add(section("Ideas from the PDFs in Other — tap to make a subject"))
			for ((w, n) in sug) rows.add(Sheets.row(c, R.drawable.ic_plus, w.replaceFirstChar { it.uppercase() } + "  ·  $n PDFs") {
				newSubject(w.replaceFirstChar { it.uppercase() }, w)
			})
		}
		rows.add(section("Your subjects"))
		rows.add(Sheets.row(c, R.drawable.ic_plus, "New subject…") { newSubject("", "") })
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 90f)); clipToPadding = false }
		lv.adapter = viewsAdapter(rows)
		body.addView(lv)
	}

	private fun subjectMenu(anchor: View, name: String) {
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Change its words…")
		m.menu.add(0, 2, 1, "Delete this subject")
		m.setOnMenuItemClickListener { item ->
			val l = Store.subjects(this)
			val s = l.firstOrNull { it.name == name } ?: return@setOnMenuItemClickListener true
			if (item.itemId == 1) newSubject(s.name, s.words.joinToString(", "), s)
			else {
				l.remove(s); Store.setSubjects(this, l)
				for (b in Store.books(this)) if (b.subjectManual && b.subject == name) { b.subjectManual = false; b.subject = "" }
				Store.putAll(this, emptyList())
				showBody()
			}
			true
		}
		m.show()
	}

	/** Makes (or changes) a subject: its name and the words in PDF names that belong to it. */
	private fun newSubject(name: String, words: String, old: Store.Subject? = null) {
		val c = this
		val n = EditText(c).apply { hint = "Name, e.g. Cardiology"; setText(name); setSingleLine() }
		val w = EditText(c).apply { hint = "Words in the PDF names, e.g. cardio, heart, ecg"; setText(words) }
		val col = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0)
			addView(n); addView(w)
			addView(Ui.text(c, "PDFs whose name or title has one of these words go here. Your subjects come before Margin's own.", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 8f), 0, 0) })
		}
		android.app.AlertDialog.Builder(c, R.style.MarginDialog)
			.setTitle(if (old == null) "New subject" else "Change subject")
			.setView(col)
			.setPositiveButton("Save") { _, _ ->
				val nm = n.text.toString().trim()
				if (nm.isEmpty()) return@setPositiveButton
				val ws = w.text.toString().split(',', ';', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
				val l = Store.subjects(c)
				val i = if (old != null) l.indexOfFirst { it.name == old.name } else l.indexOfFirst { it.name.equals(nm, true) }
				if (i >= 0) l[i] = Store.Subject(nm, ws) else l.add(Store.Subject(nm, ws))
				Store.setSubjects(c, l)
				if (old != null && old.name != nm) {
					for (b in Store.books(c)) if (b.subjectManual && b.subject == old.name) b.subject = nm
					Store.putAll(c, emptyList())
				}
				showBody()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	/** "Move to…": puts a PDF in a subject by hand (Margin never changes it after that). */
	private fun moveTo(b: Book) {
		val cs = Store.subjects(this)
		val names = Shelf.allSubjects(cs)
		val items = (listOf("Let Margin decide") + names + listOf("New subject…")).toTypedArray()
		android.app.AlertDialog.Builder(this, R.style.MarginDialog)
			.setTitle(Files.prettyName(b.name))
			.setItems(items) { _, i ->
				when {
					i == 0 -> { b.subjectManual = false; b.subject = "" }
					i == items.size - 1 -> { newSubject("", ""); return@setItems }
					else -> { b.subjectManual = true; b.subject = names[i - 1] }
				}
				Store.put(this, b)
				showBody()
			}
			.show()
	}

	/* ---------- covers and the words inside PDFs ---------- */

	/** Draws the cover and reads the title/subject inside the PDF, once, in the background. */
	private fun prepare(b: Book) {
		val cover = Store.thumb(this, b.key)
		if ((cover.exists() && b.meta.isNotEmpty()) || b.isMissing || !prepTried.add(b.key)) return
		val app = applicationContext
		val key = b.key
		try {
			prepIo.execute {
				val words = Shelf.prepare(app, b, cover)
				main.post {
					if (isFinishing) return@post
					val x = Store.find(this, key) ?: return@post
					val before = Shelf.subjectOf(x, Store.subjects(this))
					if (words != null && x.meta.isEmpty()) { x.meta = words.ifEmpty { " " }; Store.put(this, x) }
					thumbCache.remove(key)
					if (cover.exists()) for (v in findImages(body)) if (v.tag == key) loadThumb(key, v)
					if (tab == T_SUBJECTS && group == null && Shelf.subjectOf(x, Store.subjects(this)) != before) scheduleRedraw()
				}
			}
		} catch (_: Throwable) { }
	}

	private val redraw = Runnable { if (!isFinishing && tab == T_SUBJECTS && group == null) showBody() }
	private fun scheduleRedraw() { main.removeCallbacks(redraw); main.postDelayed(redraw, 1500) }

	private fun findImages(v: View): List<ImageView> {
		if (v is ImageView) return listOf(v)
		if (v !is ViewGroup) return emptyList()
		val out = ArrayList<ImageView>()
		for (i in 0 until v.childCount) out.addAll(findImages(v.getChildAt(i)))
		return out
	}

	/* ---------- Update library ---------- */

	private fun hasStorage() = checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED

	/** Looks for every PDF on the tablet and adds the new ones to the Library. */
	private fun updateLibrary(quiet: Boolean) {
		if (scanning) return
		if (!hasStorage()) {
			if (quiet) return
			scanAfterPerm = true
			requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_PERM)
			return
		}
		scanning = true
		if (!quiet) Toast.makeText(this, "Looking for PDFs on this tablet…", Toast.LENGTH_SHORT).show()
		if (tab == T_FOLDERS && group == null && folder == null) showBody()
		val app = applicationContext
		Thread {
			val found = try { Shelf.scan(app) } catch (_: Throwable) { emptyList() }
			main.post {
				scanning = false
				if (isFinishing) return@post
				val add = ArrayList<Book>()
				val known = Store.books(this).associateBy { it.key }
				for (f in found) {
					val key = f.file.name + "|" + f.file.length()
					val b = known[key]
					if (b == null) add.add(Book(key, Uri.fromFile(f.file).toString(), f.file.name, f.file.length(), folder = f.folder))
					else if (b.folder.isEmpty() || b.isMissing) {
						b.folder = f.folder
						if (b.isMissing) b.uri = Uri.fromFile(f.file).toString() // found again in a new place
						add.add(b)
					}
				}
				// PDFs found before, never opened, and now gone: drop them quietly.
				var gone = 0
				for (b in Store.books(this).toList()) if (b.isMissing && b.pages == 0 && b.notes == 0 && add.none { it.key == b.key }) { Store.remove(this, b.key); gone++ }
				Store.putAll(this, add)
				val nNew = add.count { known[it.key] == null }
				if (!quiet || nNew > 0) Toast.makeText(this,
					if (found.isEmpty()) "No PDFs found. Margin may not be allowed to see the tablet's files."
					else (if (nNew == 0) "No new PDFs" else "$nNew new PDF" + (if (nNew == 1) "" else "s") + " added") + " · " + found.size + " on this tablet",
					Toast.LENGTH_LONG).show()
				if (nNew > 0 && tab == T_RECENT) { tab = T_ALL; Store.setLibraryTab(this, tab) }
				refresh()
			}
		}.start()
	}

	override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode != REQ_PERM || !scanAfterPerm) return
		scanAfterPerm = false
		if (hasStorage()) updateLibrary(false)
		else Toast.makeText(this, "Margin needs to see the tablet's files to find PDFs. You can still use Open PDF.", Toast.LENGTH_LONG).show()
	}

	private fun viewsAdapter(rows: List<View>) = object : BaseAdapter() {
		override fun getCount() = rows.size
		override fun getItem(p: Int) = rows[p]
		override fun getItemId(p: Int) = p.toLong()
		override fun getViewTypeCount() = maxOf(1, rows.size)
		override fun getItemViewType(p: Int) = p
		override fun getView(p: Int, cv: View?, parent: ViewGroup?): View = rows[p]
	}

	private fun enterFolder(f: FolderRef) {
		folder = f
		folderPath.clear()
		loadFolder()
	}

	private fun folderUp() {
		if (folderPath.isNotEmpty()) { folderPath.removeAt(folderPath.size - 1); loadFolder() }
		else { folder = null; showBody() }
	}

	private fun loadFolder() {
		val f = folder ?: return
		folderEntries = emptyList()
		showBody()
		val tree = Uri.parse(f.uri)
		val wanted = folderPath.lastOrNull()?.first
		io.execute {
			val out = ArrayList<Entry>()
			var err: String? = null
			try {
				val id = wanted ?: DocumentsContract.getTreeDocumentId(tree)
				val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
				contentResolver.query(kids, arrayOf(
					DocumentsContract.Document.COLUMN_DOCUMENT_ID,
					DocumentsContract.Document.COLUMN_DISPLAY_NAME,
					DocumentsContract.Document.COLUMN_MIME_TYPE,
					DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { cur ->
					while (cur.moveToNext()) {
						val docId = cur.getString(0) ?: continue
						val name = cur.getString(1) ?: continue
						val mime = cur.getString(2) ?: ""
						val size = if (cur.isNull(3)) -1L else cur.getLong(3)
						val dir = mime == DocumentsContract.Document.MIME_TYPE_DIR
						if (dir && name.startsWith(".")) continue
						if (dir || mime == "application/pdf" || name.endsWith(".pdf", true)) out.add(Entry(name, docId, dir, size))
					}
				}
			} catch (t: Throwable) { err = t.message ?: t.toString() }
			out.sortWith(compareBy<Entry>({ !it.dir }, { it.name.lowercase() }))
			main.post {
				if (isFinishing || folder !== f) return@post
				folderEntries = out
				if (err != null) Toast.makeText(this, "Can't read this folder: $err", Toast.LENGTH_LONG).show()
				showBody()
			}
		}
	}

	/* ---------- opening ---------- */

	private fun pickPdf() {
		// No type filter: some pickers (e.g. on Fire OS) showed nothing with one.
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		try { startActivityForResult(i, REQ_OPEN) }
		catch (t: Throwable) {
			try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_OPEN) }
			catch (t2: Throwable) { Toast.makeText(this, "No file picker on this device", Toast.LENGTH_LONG).show() }
		}
	}

	private fun pickFolder() {
		try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), REQ_FOLDER) }
		catch (t: Throwable) { Toast.makeText(this, "This device can't pick folders", Toast.LENGTH_LONG).show() }
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		super.onActivityResult(requestCode, resultCode, data)
		// Also arrives here after Android closed Margin while the picker was open ("Don't keep activities").
		if (resultCode != RESULT_OK) return
		val u = data?.data ?: return
		when (requestCode) {
			REQ_OPEN -> {
				Files.keepAccess(this, u)
				openUri(u)
			}
			REQ_FOLDER -> {
				Files.keepAccess(this, u)
				val name = try {
					val id = DocumentsContract.getTreeDocumentId(u)
					id.substringAfterLast(':').substringAfterLast('/').ifEmpty { id }
				} catch (_: Throwable) { "Folder" }
				val f = FolderRef(u.toString(), name.ifEmpty { "Storage" })
				Store.addFolder(this, f)
				tab = 2
				Store.setLibraryTab(this, 2)
				enterFolder(f)
			}
		}
	}

	private fun openBook(b: Book) {
		if (b.isMissing) { Toast.makeText(this, "This PDF is no longer at its place on the tablet. Long-press it to remove it.", Toast.LENGTH_LONG).show(); return }
		openUri(Uri.parse(b.uri))
	}

	private fun openUri(u: Uri) {
		startActivity(Intent(this, ReaderActivity::class.java).setData(u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
	}

	/* ---------- thumbnails ---------- */

	private fun loadThumb(key: String, img: ImageView) {
		img.tag = key
		val hit = thumbCache.get(key)
		if (hit != null) { img.setImageBitmap(hit); return }
		img.setImageDrawable(null)
		val f: File = Store.thumb(this, key)
		if (!f.exists()) { img.setImageResource(R.drawable.ic_doc); img.scaleType = ImageView.ScaleType.CENTER; return } // prepare() draws it
		img.scaleType = ImageView.ScaleType.CENTER_CROP
		io.execute {
			val bm = try { BitmapFactory.decodeFile(f.absolutePath) } catch (_: Throwable) { null }
			if (bm != null) main.post {
				thumbCache.put(key, bm)
				if (img.tag == key) { img.scaleType = ImageView.ScaleType.CENTER_CROP; img.setImageBitmap(bm) }
			}
		}
	}

	/** Thin reading-progress bar. */
	private class ProgressLine(c: Context, private var v: Float) : View(c) {
		private val bg = Paint().apply { color = Ui.LINE }
		private val fg = Paint().apply { color = Ui.ACCENT }
		fun set(x: Float) { v = x; invalidate() }
		override fun onDraw(cv: Canvas) {
			cv.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
			cv.drawRect(0f, 0f, width * v.coerceIn(0f, 1f), height.toFloat(), fg)
		}
	}
}
