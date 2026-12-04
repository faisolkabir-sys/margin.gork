package com.margin.reader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Files {
	class Meta(val name: String, val size: Long)

	fun meta(ctx: Context, uri: Uri): Meta {
		var name: String? = null
		var size = -1L
		if (uri.scheme == "content") {
			try {
				ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
					if (c.moveToFirst()) {
						val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
						if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
						val si = c.getColumnIndex(OpenableColumns.SIZE)
						if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
					}
				}
			} catch (_: Throwable) { }
			if (size < 0) try {
				ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
			} catch (_: Throwable) { }
		} else if (uri.scheme == "file") {
			val f = File(uri.path ?: "")
			name = f.name
			size = f.length()
		}
		val n = name ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "Document.pdf")
		return Meta(n, size)
	}

	/** Keeps permission to read (and, if Android allows, write) the file after a restart. */
	fun keepAccess(ctx: Context, uri: Uri) {
		if (uri.scheme != "content") return
		val rw = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
		try { ctx.contentResolver.takePersistableUriPermission(uri, rw); return } catch (_: Throwable) { }
		try { ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) { }
	}

	/** A PDF is known by "name|size", the same key the old Margin used for links between PDFs. */
	fun key(m: Meta) = m.name + "|" + m.size

	fun prettyName(name: String) = name.removeSuffix(".pdf").removeSuffix(".PDF")
}

/** One PDF in the Library. */
class Book(
	var key: String,
	var uri: String,
	var name: String,
	var size: Long,
	var page: Int = 0,
	var pages: Int = 0,
	var opened: Long = 0,
	var fav: Boolean = false,
	var notes: Int = 0,
	/** Page colour for this PDF, or -1 for the default. */
	var colour: Int = -1,
	/** Layout (Store.SCROLL / SINGLE / TWO), or -1 for the default. */
	var layout: Int = -1,
	var crop: Boolean = false,
	/** Marked as finished by hand. */
	var finished: Boolean = false,
	/** The folder it is in on the tablet ("Download", "Telegram/Books"…), from Update library. */
	var folder: String = "",
	/** Its subject (Surgery, Medicine…): found by Margin, or chosen by hand ([subjectManual]). */
	var subject: String = "",
	var subjectManual: Boolean = false,
	/** Title, subject and keywords written inside the PDF (read once, for sorting by subject). */
	var meta: String = "",
) {
	/** The file is gone from its place (only known for files found by Update library). */
	val isMissing: Boolean get() = uri.startsWith("file://") && !java.io.File(android.net.Uri.parse(uri).path ?: "").exists()
	/** Read to the end, or marked as finished. */
	val isFinished: Boolean get() = finished || (pages > 1 && page >= pages - 1)
	/** Added but never opened. */
	val isNew: Boolean get() = pages == 0
	val progress: Float get() = if (pages <= 1) 0f else (page + 1f) / pages

	fun toJson(): JSONObject = JSONObject()
		.put("key", key).put("uri", uri).put("name", name).put("size", size)
		.put("page", page).put("pages", pages).put("opened", opened)
		.put("fav", fav).put("notes", notes).put("colour", colour)
		.put("layout", layout).put("crop", crop).put("finished", finished)
			.put("folder", folder).put("subject", subject).put("subjectManual", subjectManual).put("meta", meta)

	companion object {
		fun from(j: JSONObject) = Book(
			j.optString("key"), j.optString("uri"), j.optString("name"), j.optLong("size", -1),
			j.optInt("page"), j.optInt("pages"), j.optLong("opened"), j.optBoolean("fav"),
			j.optInt("notes"), j.optInt("colour", -1), j.optInt("layout", -1), j.optBoolean("crop"), j.optBoolean("finished"),
			j.optString("folder"), j.optString("subject"), j.optBoolean("subjectManual"), j.optString("meta")
		)
	}
}

class FolderRef(val uri: String, val name: String)

object Store {
	const val DAY = 0
	const val SEPIA = 1
	const val NIGHT = 2
	const val BLACK = 3

	private var books: MutableList<Book>? = null

	private fun prefs(ctx: Context) = ctx.getSharedPreferences("margin", Context.MODE_PRIVATE)

	fun books(ctx: Context): MutableList<Book> {
		books?.let { return it }
		val list = ArrayList<Book>()
		try {
			val a = JSONArray(prefs(ctx).getString("books", "[]"))
			for (i in 0 until a.length()) list.add(Book.from(a.getJSONObject(i)))
		} catch (_: Throwable) { }
		books = list
		return list
	}

	private fun saveBooks(ctx: Context) {
		val a = JSONArray()
		for (b in books(ctx)) a.put(b.toJson())
		prefs(ctx).edit().putString("books", a.toString()).apply()
	}

	fun recent(ctx: Context): List<Book> = books(ctx).sortedByDescending { it.opened }

	fun find(ctx: Context, key: String): Book? = books(ctx).firstOrNull { it.key == key }

	fun findByUri(ctx: Context, uri: String): Book? = books(ctx).firstOrNull { it.uri == uri }

	/** Adds or replaces many books at once (Update library). */
	fun putAll(ctx: Context, l: List<Book>) {
		val list = books(ctx)
		for (b in l) { val i = list.indexOfFirst { it.key == b.key }; if (i >= 0) list[i] = b else list.add(b) }
		saveBooks(ctx)
	}

	/** Find new PDFs on the tablet when the Library opens. */
	fun autoScan(ctx: Context) = prefs(ctx).getBoolean("autoScan", false)
	fun setAutoScan(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("autoScan", v).apply()

	/** Subjects made by the user: name and the words that find its books. */
	class Subject(val name: String, val words: List<String>)

	fun subjects(ctx: Context): MutableList<Subject> {
		val out = ArrayList<Subject>()
		try {
			val a = JSONArray(prefs(ctx).getString("subjects", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); val w = o.getJSONArray("w"); out.add(Subject(o.getString("n"), (0 until w.length()).map { w.getString(it) })) }
		} catch (_: Throwable) { }
		return out
	}

	fun setSubjects(ctx: Context, l: List<Subject>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("n", x.name).put("w", JSONArray(x.words)))
		prefs(ctx).edit().putString("subjects", a.toString()).apply()
	}

	fun put(ctx: Context, b: Book) {
		if (b.uri.contains("/notebooks/")) return // a notebook is not a book of the Library
		val list = books(ctx)
		val i = list.indexOfFirst { it.key == b.key }
		if (i >= 0) list[i] = b else list.add(b)
		saveBooks(ctx)
	}

	fun remove(ctx: Context, key: String) {
		books(ctx).removeAll { it.key == key }
		saveBooks(ctx)
		thumb(ctx, key).delete()
	}

	fun thumb(ctx: Context, key: String): File =
		File(File(ctx.filesDir, "thumbs"), Integer.toHexString(key.hashCode()) + ".jpg")

	/* ---------- folders added in the Library ---------- */

	fun folders(ctx: Context): List<FolderRef> {
		val out = ArrayList<FolderRef>()
		try {
			val a = JSONArray(prefs(ctx).getString("folders", "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				out.add(FolderRef(o.getString("uri"), o.getString("name")))
			}
		} catch (_: Throwable) { }
		return out
	}

	fun addFolder(ctx: Context, f: FolderRef) {
		val list = folders(ctx).filter { it.uri != f.uri } + f
		val a = JSONArray()
		for (x in list) a.put(JSONObject().put("uri", x.uri).put("name", x.name))
		prefs(ctx).edit().putString("folders", a.toString()).apply()
	}

	fun removeFolder(ctx: Context, uri: String) {
		val a = JSONArray()
		for (x in folders(ctx)) if (x.uri != uri) a.put(JSONObject().put("uri", x.uri).put("name", x.name))
		prefs(ctx).edit().putString("folders", a.toString()).apply()
	}

	/* ---------- settings ---------- */

	fun defaultColour(ctx: Context) = prefs(ctx).getInt("colour", DAY)
	fun setDefaultColour(ctx: Context, c: Int) = prefs(ctx).edit().putInt("colour", c).apply()

	fun hideBars(ctx: Context) = prefs(ctx).getBoolean("hideBars", true)
	fun setHideBars(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("hideBars", v).apply()

	fun keepScreenOn(ctx: Context) = prefs(ctx).getBoolean("screenOn", true)
	fun setKeepScreenOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("screenOn", v).apply()

	/* ---------- open tabs in the reader ---------- */

	fun tabs(ctx: Context): List<String> {
		val out = ArrayList<String>()
		try {
			val a = JSONArray(prefs(ctx).getString("tabs", "[]"))
			for (i in 0 until a.length()) out.add(a.getString(i))
		} catch (_: Throwable) { }
		return out
	}

	fun activeTab(ctx: Context): String? = prefs(ctx).getString("activeTab", null)

	fun setTabs(ctx: Context, uris: List<String>, active: String?) {
		val a = JSONArray()
		for (u in uris) a.put(u)
		prefs(ctx).edit().putString("tabs", a.toString()).putString("activeTab", active).apply()
	}

	const val SCROLL = 0
	const val SINGLE = 1
	const val TWO = 2

	/* ---------- the four colours (chosen in Settings) ---------- */

	class ColourSet(val name: String, val colours: IntArray)

	val PRESETS = listOf(
		ColourSet("Classic", intArrayOf(0xFFFFD60A.toInt(), 0xFF34C759.toInt(), 0xFF4AA3FF.toInt(), 0xFFFF5FA2.toInt())),
		ColourSet("Soft", intArrayOf(0xFFFFE58A.toInt(), 0xFFA8E6B8.toInt(), 0xFFA9D4F5.toInt(), 0xFFF5B8CF.toInt())),
		ColourSet("Bright", intArrayOf(0xFFFFEB3B.toInt(), 0xFF00E676.toInt(), 0xFF2979FF.toInt(), 0xFFFF4081.toInt())),
		ColourSet("Study", intArrayOf(0xFFFFD60A.toInt(), 0xFFFF6B5E.toInt(), 0xFF34C759.toInt(), 0xFFB07CF0.toInt())),
		ColourSet("Ink", intArrayOf(0xFF1C1B19.toInt(), 0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF0F766E.toInt())),
	)

	fun colours(ctx: Context): IntArray {
		try {
			val a = JSONArray(prefs(ctx).getString("colours", null) ?: return PRESETS[0].colours.copyOf())
			if (a.length() == 4) return IntArray(4) { a.getInt(it) }
		} catch (_: Throwable) { }
		return PRESETS[0].colours.copyOf()
	}

	fun setColours(ctx: Context, c: IntArray) {
		val a = JSONArray(); for (x in c) a.put(x)
		prefs(ctx).edit().putString("colours", a.toString()).apply()
	}

	/** Optional names for the four colours (e.g. "Important"), used by the Notes panel's filter. */
	fun colourNames(ctx: Context): Array<String> {
		try {
			val a = JSONArray(prefs(ctx).getString("colourNames", "[]"))
			return Array(4) { if (it < a.length()) a.getString(it) else "" }
		} catch (_: Throwable) { }
		return Array(4) { "" }
	}

	fun setColourNames(ctx: Context, n: Array<String>) {
		val a = JSONArray(); for (x in n) a.put(x)
		prefs(ctx).edit().putString("colourNames", a.toString()).apply()
	}

	/** Colour sets the user saved as favourites. */
	fun favouriteSets(ctx: Context): MutableList<ColourSet> {
		val out = ArrayList<ColourSet>()
		try {
			val a = JSONArray(prefs(ctx).getString("colourSets", "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				val c = o.getJSONArray("c")
				out.add(ColourSet(o.getString("n"), IntArray(4) { c.getInt(it) }))
			}
		} catch (_: Throwable) { }
		return out
	}

	fun setFavouriteSets(ctx: Context, sets: List<ColourSet>) {
		val a = JSONArray()
		for (s in sets) { val c = JSONArray(); for (x in s.colours) c.put(x); a.put(JSONObject().put("n", s.name).put("c", c)) }
		prefs(ctx).edit().putString("colourSets", a.toString()).apply()
	}

	/** Which of the four colours the highlighter / pen / notes use now (0..3). */
	fun toolColour(ctx: Context, tool: String) = prefs(ctx).getInt("tc_" + tool, 0).coerceIn(0, 3)
	fun setToolColour(ctx: Context, tool: String, i: Int) = prefs(ctx).edit().putInt("tc_" + tool, i).apply()

	/** A saved pen style: kind 0 pen, 1 highlighter pen; one of the four colours; thin or thick. */
	class PenStyle(val kind: Int, val colour: Int, val wide: Boolean)

	fun penStyles(ctx: Context): MutableList<PenStyle> {
		val out = ArrayList<PenStyle>()
		try {
			val a = JSONArray(prefs(ctx).getString("penStyles", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(PenStyle(o.getInt("k"), o.getInt("c"), o.getBoolean("w"))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setPenStyles(ctx: Context, l: List<PenStyle>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("k", x.kind).put("c", x.colour).put("w", x.wide))
		prefs(ctx).edit().putString("penStyles", a.toString()).apply()
	}

	/** Highlighter tool: 0 highlight, 1 underline, 2 strike-out, 3 squiggly. */
	fun markKind(ctx: Context) = prefs(ctx).getInt("markKind", 0)
	fun setMarkKind(ctx: Context, v: Int) = prefs(ctx).edit().putInt("markKind", v).apply()

	/** A stamp made by the user: its text (with an optional symbol), colour and design (0 box, 1 text only, 2 round). */
	class Stamp(val label: String, val colour: Int, val design: Int)

	fun stamps(ctx: Context): MutableList<Stamp> {
		val out = ArrayList<Stamp>()
		try {
			val a = JSONArray(prefs(ctx).getString("stamps", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(Stamp(o.getString("l"), o.getInt("c"), o.optInt("d"))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setStamps(ctx: Context, l: List<Stamp>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("l", x.label).put("c", x.colour).put("d", x.design))
		prefs(ctx).edit().putString("stamps", a.toString()).apply()
	}

	/* ---------- callout labels and styles ---------- */

	/** A label shown on a callout ("Exam", "Tip"…), with its colour. */
	class Tag(val name: String, val colour: Int)

	val TAGS_DEFAULT = listOf(Tag("Definition", 0xFF1E5EFF.toInt()), Tag("Exam", 0xFFD7263D.toInt()), Tag("Tip 💡", 0xFFE08A00.toInt()),
		Tag("Remember", 0xFF2E9E5B.toInt()), Tag("Mnemonic", 0xFF7C3AED.toInt()), Tag("Doubt ?", 0xFF6B6B6B.toInt()))

	fun tags(ctx: Context): MutableList<Tag> {
		val s = prefs(ctx).getString("tags", null) ?: return TAGS_DEFAULT.toMutableList()
		val out = ArrayList<Tag>()
		try { val a = JSONArray(s); for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(Tag(o.getString("n"), o.getInt("c"))) } } catch (_: Throwable) { return TAGS_DEFAULT.toMutableList() }
		return out
	}

	fun setTags(ctx: Context, l: List<Tag>) {
		val a = JSONArray(); for (x in l) a.put(JSONObject().put("n", x.name).put("c", x.colour))
		prefs(ctx).edit().putString("tags", a.toString()).apply()
	}

	/** A callout style: design, colours, font, line and label together, applied in one tap. */
	class Preset(val name: String, val design: Int, val colour: Int, val font: Int, val lineKind: Int, val tipStyle: Int,
		val head: Int, val lineW: Int, val dashed: Boolean, val solid: Boolean, val tag: String, val tagColour: Int) {
		fun json(): JSONObject = JSONObject().put("n", name).put("d", design).put("c", colour).put("f", font).put("lk", lineKind)
			.put("ts", tipStyle).put("hd", head).put("lw", lineW).put("da", dashed).put("so", solid).put("tg", tag).put("tc", tagColour)
		companion object {
			fun parse(o: JSONObject) = Preset(o.getString("n"), o.optInt("d"), o.optInt("c"), o.optInt("f"), o.optInt("lk"), o.optInt("ts"),
				o.optInt("hd", 1), o.optInt("lw", 1), o.optBoolean("da"), o.optBoolean("so"), o.optString("tg"), o.optInt("tc"))
		}
	}

	val PRESETS_BUILTIN = listOf(
		Preset("Clean", 3, 0xFF1E5EFF.toInt(), 0, 0, 0, 1, 1, false, false, "", 0),
		Preset("Comic", 5, 0xFF1C1B19.toInt(), 1, 1, 0, 1, 1, false, true, "", 0),
		Preset("Exam", 7, 0xFFD7263D.toInt(), 0, 1, 0, 2, 2, false, false, "Exam", 0xFFD7263D.toInt()),
		Preset("Tip", 9, 0xFFFFC21A.toInt(), 1, 0, 1, 1, 1, false, true, "Tip 💡", 0xFFE08A00.toInt()),
	)

	fun presets(ctx: Context): MutableList<Preset> {
		val out = ArrayList<Preset>()
		try { val a = JSONArray(prefs(ctx).getString("presets", "[]")); for (i in 0 until a.length()) out.add(Preset.parse(a.getJSONObject(i))) } catch (_: Throwable) { }
		return out
	}

	fun setPresets(ctx: Context, l: List<Preset>) {
		val a = JSONArray(); for (x in l) a.put(x.json())
		prefs(ctx).edit().putString("presets", a.toString()).apply()
	}

	/** The look of the next new callout's line (kind, end, size, thickness, dashed). */
	fun lineLook(ctx: Context): IntArray {
		val p = prefs(ctx)
		return intArrayOf(p.getInt("ll_kind", 0), p.getInt("ll_tip", 0), p.getInt("ll_head", 1), p.getInt("ll_w", 1), p.getInt("ll_dash", 0))
	}

	fun setLineLook(ctx: Context, o: Obj) = prefs(ctx).edit().putInt("ll_kind", o.lineKind).putInt("ll_tip", o.tipStyle).putInt("ll_head", o.head)
		.putInt("ll_w", o.lineW).putInt("ll_dash", if (o.dashed) 1 else 0).apply()

	/** Page slider: false along the bottom, true down the right edge. */
	fun sliderVertical(ctx: Context) = prefs(ctx).getBoolean("sliderVertical", false)
	fun setSliderVertical(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("sliderVertical", v).apply()

	/** The height new stamps get (the last size used), in points. */
	fun stampH(ctx: Context) = prefs(ctx).getFloat("stampH", 24f)
	fun setStampH(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("stampH", v.coerceIn(10f, 160f)).apply()

	/** Sticky-note icon size for new notes, in points (20 standard). */
	fun noteSize(ctx: Context) = prefs(ctx).getInt("noteSize", 20)
	fun setNoteSize(ctx: Context, v: Int) = prefs(ctx).edit().putInt("noteSize", v).apply()

	fun calloutDesign(ctx: Context) = prefs(ctx).getInt("calloutDesign2", 3)
	fun setCalloutDesign(ctx: Context, v: Int) = prefs(ctx).edit().putInt("calloutDesign2", v).apply()

	/* ---------- remembered looks for new text (per kind: "callout", "textbox", "typewriter", "note") ---------- */

	fun lastStyle(ctx: Context, kind: String): TextStyle? = TextStyle.parse(prefs(ctx).getString("st_" + kind, null))
	fun setLastStyle(ctx: Context, kind: String, st: TextStyle) = prefs(ctx).edit().putString("st_" + kind, st.base().json()).apply()
	fun lastSolid(ctx: Context, kind: String) = prefs(ctx).getBoolean("so_" + kind, false)
	fun setLastSolid(ctx: Context, kind: String, v: Boolean) = prefs(ctx).edit().putBoolean("so_" + kind, v).apply()
	fun tipStyle(ctx: Context) = prefs(ctx).getInt("tipStyle", 0)
	fun setTipStyle(ctx: Context, v: Int) = prefs(ctx).edit().putInt("tipStyle", v).apply()

	/** How callouts show in Margin: 0 full (the default), 1 compact (a small mark). */
	fun calloutView(ctx: Context) = prefs(ctx).getInt("calloutView", 0).let { if (it == 1) 1 else 0 }
	fun setCalloutView(ctx: Context, v: Int) = prefs(ctx).edit().putInt("calloutView", v).apply()

	/** Text colours the user added to the palette. */
	fun textColours(ctx: Context): MutableList<Int> = intList(ctx, "textColours")
	fun setTextColours(ctx: Context, l: List<Int>) = setIntList(ctx, "textColours", l)

	private fun intList(ctx: Context, key: String): MutableList<Int> {
		val out = ArrayList<Int>()
		try { val a = JSONArray(prefs(ctx).getString(key, "[]")); for (i in 0 until a.length()) out.add(a.getInt(i)) } catch (_: Throwable) { }
		return out
	}

	private fun setIntList(ctx: Context, key: String, l: List<Int>) {
		val a = JSONArray(); for (x in l) a.put(x)
		prefs(ctx).edit().putString(key, a.toString()).apply()
	}

	/* ---------- sticky-note kinds made by the user ---------- */

	/** A note kind: its name, the standard PDF icon it uses, and its colour. */
	class NoteCat(val name: String, val icon: String, val colour: Int)

	fun noteCats(ctx: Context): MutableList<NoteCat> {
		val out = ArrayList<NoteCat>()
		try {
			val a = JSONArray(prefs(ctx).getString("noteCats", "[]"))
			for (i in 0 until a.length()) { val o = a.getJSONObject(i); out.add(NoteCat(o.getString("n"), o.optString("i", "Note"), o.optInt("c", 0xFFFFD60A.toInt()))) }
		} catch (_: Throwable) { }
		return out
	}

	fun setNoteCats(ctx: Context, l: List<NoteCat>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("n", x.name).put("i", x.icon).put("c", x.colour))
		prefs(ctx).edit().putString("noteCats", a.toString()).apply()
	}

	/* ---------- the bottom bar and the long-press menus, arranged in Settings ---------- */

	/** Everything that can be in the bottom bar (More is always last and is not listed). */
	val BAR_ITEMS = listOf("contents", "highlighter", "pen", "note", "notebook", "callout", "textbox", "typewriter", "picture", "stamp", "file", "capture", "goto", "search", "undo")
	val BAR_DEFAULT = listOf("contents", "highlighter", "pen", "note", "notebook")

	/** Long-press on selected text (the colours always come first). */
	val TEXT_ITEMS = listOf("tonote", "underline", "strike", "squiggly", "note", "callout", "copy", "copylink", "share", "search")
	val TEXT_DEFAULT = listOf("tonote", "underline", "strike", "squiggly", "note", "callout", "copy")

	/** Long-press on an empty place. */
	val EMPTY_ITEMS = listOf("note", "callout", "textbox", "typewriter", "picture", "file", "stamp", "copylink")
	val EMPTY_DEFAULT = listOf("note", "callout", "textbox", "typewriter", "picture", "file", "stamp")

	private fun strList(ctx: Context, key: String, all: List<String>, def: List<String>): List<String> {
		val s = prefs(ctx).getString(key, null) ?: return def
		return try { val a = JSONArray(s); (0 until a.length()).map { a.getString(it) }.filter { it in all } } catch (_: Throwable) { def }
	}

	private fun setStrList(ctx: Context, key: String, l: List<String>) {
		val a = JSONArray(); for (x in l) a.put(x)
		prefs(ctx).edit().putString(key, a.toString()).apply()
	}

	/** Once, for lists saved before 1.0: put the notebook items in. */
	private fun with10(ctx: Context, key: String, l: List<String>, item: String, at: Int): List<String> {
		val p = prefs(ctx)
		if (p.getBoolean("v10:" + key, false)) return l
		p.edit().putBoolean("v10:" + key, true).apply()
		if (p.getString(key, null) == null || item in l) return l
		val out = l.toMutableList(); out.add(minOf(at, out.size), item)
		setStrList(ctx, key, out)
		return out
	}

	fun mainBar(ctx: Context) = with10(ctx, "mainBar", strList(ctx, "mainBar", BAR_ITEMS, BAR_DEFAULT), "notebook", 4)
	fun setMainBar(ctx: Context, l: List<String>) = setStrList(ctx, "mainBar", l)
	fun textMenu(ctx: Context) = with10(ctx, "textMenu", strList(ctx, "textMenu", TEXT_ITEMS, TEXT_DEFAULT), "tonote", 0)
	fun setTextMenu(ctx: Context, l: List<String>) = setStrList(ctx, "textMenu", l)
	fun emptyMenu(ctx: Context) = strList(ctx, "emptyMenu", EMPTY_ITEMS, EMPTY_DEFAULT)
	fun setEmptyMenu(ctx: Context, l: List<String>) = setStrList(ctx, "emptyMenu", l)

	/** What each item is called (bar, menus, Settings). */
	fun itemLabel(id: String): String = when (id) {
		"contents" -> "Contents"; "highlighter" -> "Highlighter"; "pen" -> "Pen"; "note" -> "Note"; "callout" -> "Callout"
		"textbox" -> "Text box"; "typewriter" -> "Typewriter"; "picture" -> "Picture"; "stamp" -> "Stamp"; "file" -> "File"
		"capture" -> "Capture"; "goto" -> "Go to page"; "search" -> "Search"; "undo" -> "Undo"
		"underline" -> "Underline"; "strike" -> "Strike-out"; "squiggly" -> "Squiggly"; "copy" -> "Copy"
		"copylink" -> "Copy link"; "share" -> "Share text"; "notebook" -> "Notebook"; "tonote" -> "To notebook"
		else -> id
	}

	fun itemIcon(id: String): Int = when (id) {
		"contents" -> R.drawable.ic_outline; "highlighter" -> R.drawable.ic_highlighter; "pen" -> R.drawable.ic_pen
		"note" -> R.drawable.ic_note; "callout" -> R.drawable.ic_callout; "textbox" -> R.drawable.ic_textbox
		"typewriter" -> R.drawable.ic_type; "picture" -> R.drawable.ic_image; "stamp" -> R.drawable.ic_stamp
		"file" -> R.drawable.ic_attach; "capture" -> R.drawable.ic_crop; "goto" -> R.drawable.ic_goto
		"search" -> R.drawable.ic_search; "undo" -> R.drawable.ic_undo; "copy" -> R.drawable.ic_copy
		"copylink" -> R.drawable.ic_link; "share" -> R.drawable.ic_share; "notebook" -> R.drawable.ic_notebook; "tonote" -> R.drawable.ic_tonote
		else -> R.drawable.ic_more
	}

	fun eraserPartial(ctx: Context) = prefs(ctx).getBoolean("eraserPartial", false)
	fun setEraserPartial(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("eraserPartial", v).apply()

	fun shapeKind(ctx: Context) = prefs(ctx).getInt("shapeKind", 0)
	fun setShapeKind(ctx: Context, v: Int) = prefs(ctx).edit().putInt("shapeKind", v).apply()

	fun penWide(ctx: Context) = prefs(ctx).getBoolean("penWide", false)
	fun setPenWide(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("penWide", v).apply()

	fun autoSave(ctx: Context) = prefs(ctx).getBoolean("autoSave", true)
	fun setAutoSave(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("autoSave", v).apply()

	fun defaultLayout(ctx: Context) = prefs(ctx).getInt("layout", SCROLL)
	fun setDefaultLayout(ctx: Context, v: Int) = prefs(ctx).edit().putInt("layout", v).apply()

	/* ---------- notebooks ---------- */

	/** A notebook. [kind] 0 = Page (PDF), 1 = Text (.docx). Old notebooks are PDF. */
	class Notebook(val id: String, var name: String, var subject: Boolean, var page: Int = 0, var kind: Int = 0)

	fun notebooks(ctx: Context): MutableList<Notebook> {
		val out = ArrayList<Notebook>()
		try {
			val a = JSONArray(prefs(ctx).getString("notebooks", "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				out.add(Notebook(o.getString("id"), o.getString("n"), o.optBoolean("s"), o.optInt("p"), o.optInt("k", 0)))
			}
		} catch (_: Throwable) { }
		return out
	}

	fun setNotebooks(ctx: Context, l: List<Notebook>) {
		val a = JSONArray()
		for (x in l) a.put(JSONObject().put("id", x.id).put("n", x.name).put("s", x.subject).put("p", x.page).put("k", x.kind))
		prefs(ctx).edit().putString("notebooks", a.toString()).apply()
	}

	fun putNotebook(ctx: Context, nb: Notebook) {
		val l = notebooks(ctx)
		val i = l.indexOfFirst { it.id == nb.id }
		if (i >= 0) l[i] = nb else l.add(nb)
		setNotebooks(ctx, l)
	}

	/** The notebook a book's notes go to (by the book's name, which stays when the PDF is saved). */
	fun notebookFor(ctx: Context, bookName: String): String? = prefs(ctx).getString("nbFor:" + bookName, null)
	fun setNotebookFor(ctx: Context, bookName: String, id: String) = prefs(ctx).edit().putString("nbFor:" + bookName, id).apply()

	/** Notebook paper: 0 plain, 1 lined, 2 dotted, 3 squared. */
	fun paper(ctx: Context) = prefs(ctx).getInt("paper", 1)
	fun setPaper(ctx: Context, v: Int) = prefs(ctx).edit().putInt("paper", v).apply()

	/** New notebooks: false = one for the book, true = one for its subject. */
	fun subjectNotebooks(ctx: Context) = prefs(ctx).getBoolean("nbSubject", false)
	fun setSubjectNotebooks(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("nbSubject", v).apply()

	/** How wide the docked notebook is (part of the screen). */
	fun notebookWidth(ctx: Context) = prefs(ctx).getFloat("nbW", 0.45f)
	fun setNotebookWidth(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("nbW", v).apply()

	/** Highlighter: a line down the margin highlights the lines beside it. */
	fun marginHighlight(ctx: Context) = prefs(ctx).getBoolean("marginHl", true)
	fun setMarginHighlight(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("marginHl", v).apply()

	/** Places in a book that were taken into a notebook (small corner marks on the page). */
	class Mark(val page: Int, val rect: android.graphics.RectF, val nb: String, val nbPage: Int, val nbY: Float)

	fun marks(ctx: Context, bookName: String): MutableList<Mark> {
		val out = ArrayList<Mark>()
		try {
			val a = JSONArray(prefs(ctx).getString("marks:" + bookName, "[]"))
			for (i in 0 until a.length()) {
				val o = a.getJSONObject(i)
				out.add(Mark(o.getInt("p"), android.graphics.RectF(o.getDouble("l").toFloat(), o.getDouble("t").toFloat(), o.getDouble("r").toFloat(), o.getDouble("b").toFloat()),
					o.getString("nb"), o.optInt("np"), o.optDouble("ny", 0.0).toFloat()))
			}
		} catch (_: Throwable) { }
		return out
	}

	fun addMark(ctx: Context, bookName: String, m: Mark) {
		val l = marks(ctx, bookName)
		l.add(m)
		val a = JSONArray()
		for (x in l.takeLast(2000)) a.put(JSONObject().put("p", x.page).put("l", x.rect.left.toDouble()).put("t", x.rect.top.toDouble())
			.put("r", x.rect.right.toDouble()).put("b", x.rect.bottom.toDouble()).put("nb", x.nb).put("np", x.nbPage).put("ny", x.nbY.toDouble()))
		prefs(ctx).edit().putString("marks:" + bookName, a.toString()).apply()
	}

	fun libraryTab(ctx: Context) = prefs(ctx).getInt("tab", 0)
	fun setLibraryTab(ctx: Context, t: Int) = prefs(ctx).edit().putInt("tab", t).apply()
}

	/* ---------- v1.1 phone layout & notebook options ---------- */

	/** Phone layout mode when width < 600dp: 0 = Split (book top + notebook bottom), 1 = Switch (one full screen at a time). */
	fun phoneLayout(ctx: Context) = prefs(ctx).getInt("phoneLayout", 0)
	fun setPhoneLayout(ctx: Context, v: Int) = prefs(ctx).edit().putInt("phoneLayout", v.coerceIn(0, 1)).apply()

	/** In Split mode: collapse the notebook when the user taps the book page. Default on for phone portrait. */
	fun collapseNotebookOnTap(ctx: Context) = prefs(ctx).getBoolean("collapseNb", true)
	fun setCollapseNotebookOnTap(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("collapseNb", v).apply()

	/** Drawing input: 0 = Finger, 1 = Stylus only, 2 = Both. Default Both. */
	fun drawInput(ctx: Context) = prefs(ctx).getInt("drawInput", 2)
	fun setDrawInput(ctx: Context, v: Int) = prefs(ctx).edit().putInt("drawInput", v.coerceIn(0, 2)).apply()

	/** Default kind for a newly created notebook: 0 = Page (PDF), 1 = Text (.docx). Default Text. */
	fun newNotebookKind(ctx: Context) = prefs(ctx).getInt("nbKind", 1)
	fun setNewNotebookKind(ctx: Context, v: Int) = prefs(ctx).edit().putInt("nbKind", v.coerceIn(0, 1)).apply()

	/** Floating notebook size & position remembered across sessions (phone / tablet). */
	fun floatingNbLeft(ctx: Context) = prefs(ctx).getFloat("fnbL", -1f)
	fun floatingNbTop(ctx: Context) = prefs(ctx).getFloat("fnbT", -1f)
	fun floatingNbWidth(ctx: Context) = prefs(ctx).getFloat("fnbW", -1f)
	fun floatingNbHeight(ctx: Context) = prefs(ctx).getFloat("fnbH", -1f)
	fun setFloatingNb(ctx: Context, left: Float, top: Float, width: Float, height: Float) =
		prefs(ctx).edit().putFloat("fnbL", left).putFloat("fnbT", top).putFloat("fnbW", width).putFloat("fnbH", height).apply()
	fun clearFloatingNb(ctx: Context) =
		prefs(ctx).edit().remove("fnbL").remove("fnbT").remove("fnbW").remove("fnbH").apply()
