package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.artifex.mupdf.fitz.Cookie
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Link
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Outline
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.SeekableInputOutputStream
import com.artifex.mupdf.fitz.Page
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.RectI
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import android.system.Os
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.FileOutputStream
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * One open document. MuPDF documents are not thread-safe, so every MuPDF call runs on one
 * worker thread, taken from a priority queue: drawing the visible page always goes before
 * background work (page sizes, note scan, search), which is split into small chunks.
 *
 * Page drawing follows Artifex's mupdf-android-viewer (MuPDFCore/PageView): the page is turned
 * into a display list once and drawn from it, at any scale, into the whole page or only the
 * visible part of it, with a Cookie so a draw that is no longer needed can be stopped.
 */
class PdfEngine(private val ctx: Context) {

	companion object {
		const val P_VISIBLE = 0
		const val P_VISIBLE_SHARP = 1
		const val P_SEARCH = 2
		const val P_PREFETCH = 3
		const val P_PREFETCH_SHARP = 4
		const val P_BACKGROUND = 6
		private const val KEEP_PAGES = 4
		private val SEQ = AtomicLong()
	}

	abstract class Job(val prio: Int) : Comparable<Job> {
		val seq = SEQ.incrementAndGet()
		@Volatile var cancelled = false
		abstract fun run()
		open fun cancel() { cancelled = true }
		open fun dispose() {}
		override fun compareTo(other: Job): Int =
			if (prio != other.prio) prio.compareTo(other.prio) else seq.compareTo(other.seq)
	}

	private class Loaded(val page: Page) {
		var list: DisplayList? = null
		var links: List<PLink>? = null
	}

	class PLink(val bounds: RectF, val uri: String?, val page: Int)
	class OItem(val title: String, val page: Int, val depth: Int)
	class Hit(val page: Int, val quads: List<FloatArray>, val snippet: String)

	class OpenResult(
		val ok: Boolean, val error: String?, val needsPassword: Boolean,
		val repaired: Boolean, val title: String?, val pages: Int, val isPdf: Boolean
	)

	private val main = Handler(Looper.getMainLooper())
	private val queue = PriorityBlockingQueue<Job>()
	@Volatile var closed = false
		private set

	/* ---------- worker-thread state ---------- */
	private var doc: Document? = null
	private var pdf: PDFDocument? = null
	private var pfd: ParcelFileDescriptor? = null
	private val loaded = LinkedHashMap<Int, Loaded>(8, 0.75f, true)

	/* ---------- UI-thread state: page sizes in points (the first page's size until each one is known) ---------- */
	var pageCount = 0
		private set
	var widths = FloatArray(0)
		private set
	var heights = FloatArray(0)
		private set
	var originX = FloatArray(0)
		private set
	var originY = FloatArray(0)
		private set
	var known = BooleanArray(0)
		private set
	var repaired = false
		private set
	var isPdf = false
		private set

	/** Crop-margin boxes found so far, per page, as fractions of the page (UI thread). */
	val crops = HashMap<Int, RectF>()

	/** Changes not written to the file yet (UI thread). */
	var dirty = false
		private set
	@Volatile private var uri: Uri? = null
	@Volatile private var openedInPlace = false

	private val logLines = ArrayList<String>()
	private val t0 = SystemClock.elapsedRealtime()

	fun log(s: String) {
		synchronized(logLines) {
			logLines.add(String.format("%6.2fs  %s", (SystemClock.elapsedRealtime() - t0) / 1000.0, s))
			if (logLines.size > 400) logLines.removeAt(0)
		}
	}

	fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

	private val thread = Thread({ loop() }, "mupdf")

	init {
		thread.priority = Thread.NORM_PRIORITY + 1
		thread.start()
	}

	private fun loop() {
		while (true) {
			val j = try { queue.take() } catch (e: InterruptedException) { break }
			if (j is QuitJob) { j.run(); j.dispose(); break }
			if (!j.cancelled) {
				try { j.run() } catch (t: Throwable) { log("job failed: $t") }
			}
			j.dispose()
		}
		// Anything still queued: free its cookie.
		while (true) { val j = queue.poll() ?: break; j.dispose() }
	}

	fun post(j: Job): Job { if (!closed) queue.add(j); return j }

	fun bg(prio: Int, body: () -> Unit): Job = post(object : Job(prio) { override fun run() = body() })

	private fun ui(body: () -> Unit) { main.post { if (!closed) body() } }

	/* ---------- open ---------- */

	fun open(uri: Uri, onDone: (OpenResult) -> Unit) {
		this.uri = uri
		bg(P_VISIBLE) {
			val start = SystemClock.elapsedRealtime()
			var d: Document? = null
			var mode = ""
			var err: String? = null
			try {
				if (uri.scheme == "content") {
					// Read the file in place through its descriptor, without copying it.
					try {
						val fd = ctx.contentResolver.openFileDescriptor(uri, "r")
						if (fd != null) {
							pfd = fd
							d = Document.openDocument("/proc/self/fd/" + fd.fd)
							openedInPlace = true
							mode = "read in place (" + (fd.statSize / 1024 / 1024) + " MB)"
						}
					} catch (t: Throwable) {
						log("in place failed: $t")
						try { pfd?.close() } catch (_: Throwable) { }
						pfd = null
						d = null
					}
					if (d == null) {
						val f = copyOnce(uri)
						d = Document.openDocument(f.absolutePath)
						mode = "copied to the cache once (" + (f.length() / 1024 / 1024) + " MB)"
					}
				} else {
					val path = if (uri.scheme == "file") uri.path ?: "" else uri.toString()
					d = Document.openDocument(path)
					mode = "from a file path"
				}
			} catch (t: Throwable) {
				err = t.message ?: t.toString()
			}
			log("open: " + (if (d != null) mode else "failed: $err") + ", " + (SystemClock.elapsedRealtime() - start) + " ms")
			if (d == null) {
				ui { onDone(OpenResult(false, err, false, false, null, 0, false)) }
				return@bg
			}
			doc = d
			pdf = (d as? PDFDocument) ?: (Reflect.callOrNull(d, "asPDF") as? PDFDocument)
			if (d.needsPassword()) {
				ui { onDone(OpenResult(false, null, true, false, null, 0, pdf != null)) }
				return@bg
			}
			finishOpen(onDone)
		}
	}

	fun authenticate(password: String, onDone: (OpenResult) -> Unit) {
		bg(P_VISIBLE) {
			val d = doc ?: return@bg
			if (!d.authenticatePassword(password)) {
				ui { onDone(OpenResult(false, null, true, false, null, 0, pdf != null)) }
				return@bg
			}
			finishOpen(onDone)
		}
	}

	private fun finishOpen(onDone: (OpenResult) -> Unit) {
		val d = doc ?: return
		val c0 = SystemClock.elapsedRealtime()
		val n = d.countPages()
		val c1 = SystemClock.elapsedRealtime()
		val rep = Reflect.callOrNull(d, "wasRepaired") == true
		var title: String? = null
		try { title = d.getMetaData(Document.META_INFO_TITLE) } catch (_: Throwable) { }
		// Only the first page is measured now; the others are assumed to be the same size until measured.
		var w = 612f
		var h = 792f
		var ox = 0f
		var oy = 0f
		if (n > 0) try {
			val b = load(0).page.bounds
			w = b.x1 - b.x0; h = b.y1 - b.y0; ox = b.x0; oy = b.y0
		} catch (t: Throwable) { log("page 1 size failed: $t") }
		log("pages: $n (counted in " + (c1 - c0) + " ms)" + (if (rep) ", the file was damaged and MuPDF repaired it" else ""))
		val isP = pdf != null
		if (isP) try { pdf?.enableJournal() } catch (t: Throwable) { log("undo not available: $t") }
		ui {
			pageCount = n
			widths = FloatArray(n) { w }
			heights = FloatArray(n) { h }
			originX = FloatArray(n) { ox }
			originY = FloatArray(n) { oy }
			known = BooleanArray(n)
			if (n > 0) known[0] = true
			repaired = rep
			isPdf = isP
			onDone(OpenResult(true, null, false, rep, title, n, isP))
		}
	}

	private fun copyOnce(uri: Uri): File {
		val dir = File(ctx.cacheDir, "open").apply { mkdirs() }
		val meta = Files.meta(ctx, uri)
		val ext = meta.name.substringAfterLast('.', "pdf").lowercase().take(5)
		val out = File(dir, "doc-" + Integer.toHexString(uri.toString().hashCode()) + "." + ext)
		if (meta.size > 0 && out.exists() && out.length() == meta.size) return out
		// Keep at most two copies.
		dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(1)?.forEach { if (it != out) it.delete() }
		ctx.contentResolver.openInputStream(uri).use { inp ->
			if (inp == null) throw IllegalStateException("Android could not open the file")
			FileOutputStream(out).use { os -> inp.copyTo(os, 256 * 1024) }
		}
		return out
	}

	/* ---------- pages (worker only) ---------- */

	private fun load(i: Int): Loaded {
		loaded[i]?.let { return it }
		val p = doc!!.loadPage(i)
		val l = Loaded(p)
		loaded[i] = l
		while (loaded.size > KEEP_PAGES) {
			val it = loaded.entries.iterator()
			val old = it.next()
			it.remove()
			free(old.value)
		}
		return l
	}

	private fun free(l: Loaded) {
		try { l.list?.destroy() } catch (_: Throwable) { }
		try { l.page.destroy() } catch (_: Throwable) { }
	}

	/** Measures the pages after the first one, a few at a time, so drawing never waits long. */
	fun measurePages(onChunk: () -> Unit) {
		measureFrom(1, onChunk)
	}

	private fun measureFrom(from: Int, onChunk: () -> Unit) {
		bg(P_BACKGROUND) {
			val d = doc ?: return@bg
			val n = d.countPages()
			val to = minOf(n, from + 8)
			val res = ArrayList<FloatArray>()
			for (i in from until to) {
				try {
					val cached = loaded[i]
					val p = cached?.page ?: d.loadPage(i)
					val b = p.bounds
					res.add(floatArrayOf(i.toFloat(), b.x1 - b.x0, b.y1 - b.y0, b.x0, b.y0))
					if (cached == null) p.destroy()
				} catch (t: Throwable) { }
			}
			ui {
				var changed = false
				for (r in res) {
					val i = r[0].toInt()
					if (i >= pageCount) continue
					if (widths[i] != r[1] || heights[i] != r[2]) changed = true
					widths[i] = r[1]; heights[i] = r[2]; originX[i] = r[3]; originY[i] = r[4]
					known[i] = true
				}
				if (changed) onChunk()
			}
			if (to < n && !closed) measureFrom(to, onChunk)
			else log("all page sizes measured")
		}
	}

	/* ---------- drawing ---------- */

	/**
	 * Draws page [page] as if it were [fullWidth] pixels wide. With [region] (pixels in that
	 * full-size picture) only that part is drawn, for sharp zoomed views.
	 */
	inner class RenderJob(
		val page: Int, val fullWidth: Int, val region: android.graphics.Rect?, prio: Int,
		val done: (RenderJob, Bitmap?) -> Unit
	) : Job(prio) {
		private val lock = Any()
		private var cookie: Cookie? = Cookie()
		/** The page's real size in points, filled in while drawing. */
		@Volatile var pw = 0f
		@Volatile var ph = 0f
		@Volatile var ox = 0f
		@Volatile var oy = 0f

		override fun cancel() {
			super.cancel()
			synchronized(lock) { try { cookie?.abort() } catch (_: Throwable) { } }
		}

		override fun dispose() {
			synchronized(lock) { try { cookie?.destroy() } catch (_: Throwable) { }; cookie = null }
		}

		override fun run() {
			val bm = draw(this, cookie)
			if (bm == null) { ui { done(this, null) }; return }
			main.post {
				if (closed || cancelled) bm.recycle() else done(this, bm)
			}
		}
	}

	private fun draw(job: RenderJob, cookie: Cookie?): Bitmap? {
		doc ?: return null
		val l = load(job.page)
		val b = l.page.bounds
		val pw = b.x1 - b.x0
		val ph = b.y1 - b.y0
		if (pw <= 0f || ph <= 0f) return null
		job.pw = pw; job.ph = ph; job.ox = b.x0; job.oy = b.y0
		val scale = job.fullWidth / pw
		val fullH = Math.round(ph * scale)
		val r = job.region ?: android.graphics.Rect(0, 0, job.fullWidth, fullH)
		if (r.width() <= 0 || r.height() <= 0) return null
		if (l.list == null) {
			try { l.list = filtered(l.page) ?: l.page.toDisplayList() } catch (t: Throwable) { log("display list failed on page " + (job.page + 1) + ": $t") }
		}
		val bm = try {
			Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888)
		} catch (e: OutOfMemoryError) {
			log("out of memory for a " + r.width() + "x" + r.height() + " picture")
			return null
		}
		bm.eraseColor(Color.WHITE)
		val ctm = Matrix(scale, scale)
		val ib = RectI(Rect(b).transform(ctm))
		val dev = AndroidDrawDevice(bm, ib.x0 + r.left, ib.y0 + r.top, false) // already white (eraseColor), as in the old plugin
		try {
			val list = l.list
			if (list != null) list.run(dev, ctm, cookie) else l.page.run(dev, ctm, cookie)
			dev.close()
		} catch (t: Throwable) {
			if (!job.cancelled) log("draw failed on page " + (job.page + 1) + ": $t")
		} finally {
			dev.destroy()
		}
		if (job.cancelled) { bm.recycle(); return null }
		return bm
	}

	/**
	 * A drawn page tells us its real size. Returns true when it differs from what the layout
	 * assumed (pages not measured yet are assumed to be the size of page 1).
	 */
	fun noteSize(j: RenderJob): Boolean {
		val i = j.page
		if (i !in 0 until pageCount || j.pw <= 0f) return false
		val changed = Math.abs(widths[i] - j.pw) > 0.5f || Math.abs(heights[i] - j.ph) > 0.5f
		widths[i] = j.pw; heights[i] = j.ph; originX[i] = j.ox; originY[i] = j.oy
		known[i] = true
		return changed
	}

	/** First page as a small JPEG for the Library. */
	fun saveThumb(file: File, width: Int) {
		post(RenderJob(0, width, null, P_BACKGROUND) { _, bm ->
			if (bm != null) Thread {
				try {
					file.parentFile?.mkdirs()
					FileOutputStream(file).use { bm.compress(Bitmap.CompressFormat.JPEG, 82, it) }
				} catch (_: Throwable) { }
				bm.recycle()
			}.start()
		})
	}

	/* ---------- links ---------- */

	fun links(page: Int, onDone: (List<PLink>) -> Unit) {
		bg(P_PREFETCH) {
			val d = doc ?: return@bg
			val l = try { load(page) } catch (t: Throwable) { return@bg }
			val res = l.links ?: run {
				val out = ArrayList<PLink>()
				try {
					val ls: Array<Link>? = l.page.links
					if (ls != null) for (k in ls) {
						val r = k.getBounds()
						val rf = RectF(r.x0, r.y0, r.x1, r.y1)
						if (k.isExternal()) out.add(PLink(rf, k.getURI(), -1))
						else {
							val target = try { d.pageNumberFromLocation(d.resolveLink(k)) } catch (_: Throwable) { -1 }
							out.add(PLink(rf, null, target))
						}
					}
				} catch (t: Throwable) { log("links failed on page " + (page + 1) + ": $t") }
				l.links = out
				out
			}
			ui { onDone(res) }
		}
	}

	/* ---------- outline ---------- */

	fun outline(onDone: (List<OItem>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val d = doc ?: return@bg
			val out = ArrayList<OItem>()
			try {
				val ol: Array<Outline>? = d.loadOutline()
				if (ol != null) flatten(d, ol, 0, out)
			} catch (t: Throwable) { log("outline failed: $t") }
			ui { onDone(out) }
		}
	}

	private fun flatten(d: Document, list: Array<Outline>, depth: Int, out: ArrayList<OItem>) {
		for (node in list) {
			if (out.size >= 3000) return
			val title = node.title
			if (title != null) {
				val p = try { d.pageNumberFromLocation(d.resolveLink(node)) } catch (_: Throwable) { -1 }
				out.add(OItem(title, p, depth))
			}
			val down = node.down
			if (down != null && depth < 8) flatten(d, down, depth + 1, out)
		}
	}

	/* ---------- search ---------- */

	class SearchToken { @Volatile var stopped = false }

	/** Searches page by page from [from], wrapping round, and reports each page with hits. */
	fun search(q: String, from: Int, onHits: (Hit) -> Unit, onProgress: (Int, Int) -> Unit, onDone: (Int) -> Unit): SearchToken {
		val tok = SearchToken()
		searchStep(q, from, 0, 0, tok, onHits, onProgress, onDone)
		return tok
	}

	private fun searchStep(
		q: String, from: Int, done: Int, found: Int, tok: SearchToken,
		onHits: (Hit) -> Unit, onProgress: (Int, Int) -> Unit, onDone: (Int) -> Unit
	) {
		bg(P_SEARCH) {
			val d = doc ?: return@bg
			if (tok.stopped) return@bg
			val n = d.countPages()
			var k = done
			var f = found
			val end = minOf(n, done + 4)
			while (k < end) {
				val i = (from + k) % n
				try {
					val p = load(i).page
					val hits: Array<Array<Quad>>? = p.search(q)
					if (hits != null && hits.isNotEmpty()) {
						val lines = lineTexts(p)
						for (h in hits) {
							val quads = h.map { floatArrayOf(it.ul_x, it.ul_y, it.ur_x, it.ur_y, it.ll_x, it.ll_y, it.lr_x, it.lr_y) }
							val qd = quads.firstOrNull()
							var snip = ""
							if (qd != null) {
								val cx = (qd[0] + qd[6]) / 2
								val cy = (qd[1] + qd[7]) / 2
								snip = lines.firstOrNull { it.first.contains(cx, cy) }?.second
									?: lines.minByOrNull { Math.abs(it.first.centerY() - cy) }?.second ?: ""
							}
							val hit = Hit(i, quads, snip.trim())
							f++
							ui { if (!tok.stopped) onHits(hit) }
						}
					}
				} catch (t: Throwable) { log("search failed on page " + (i + 1) + ": $t") }
				k++
			}
			val kk = k
			val ff = f
			ui { if (!tok.stopped) onProgress(kk, n) }
			if (kk < n && !tok.stopped) searchStep(q, from, kk, ff, tok, onHits, onProgress, onDone)
			else ui { if (!tok.stopped) onDone(ff) }
		}
	}

	/** Each text line of a page with its box, through MuPDF's structured text. */
	private fun lineTexts(p: Page): List<Pair<RectF, String>> {
		val out = ArrayList<Pair<RectF, String>>()
		var st: Any? = null
		try {
			st = Reflect.call(p, "toStructuredText", "preserve-whitespace")
			val blocks = Reflect.call(st!!, "getBlocks") as? Array<*> ?: return out
			for (b in blocks) {
				val ls = Reflect.field(b, "lines") as? Array<*> ?: continue
				for (l in ls) {
					val cs = Reflect.field(l, "chars") as? Array<*> ?: continue
					if (cs.isEmpty()) continue
					val sb = StringBuilder()
					val box = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
					for (c in cs) {
						sb.appendCodePoint(Reflect.num(Reflect.field(c, "c")).toInt())
						val qd = Reflect.field(c, "quad") ?: continue
						val xs = floatArrayOf(Reflect.num(Reflect.field(qd, "ul_x")), Reflect.num(Reflect.field(qd, "lr_x")))
						val ys = floatArrayOf(Reflect.num(Reflect.field(qd, "ul_y")), Reflect.num(Reflect.field(qd, "lr_y")))
						box.union(xs.min(), ys.min(), xs.max(), ys.max())
					}
					out.add(Pair(box, sb.toString()))
				}
			}
		} catch (t: Throwable) {
		} finally {
			if (st != null) Reflect.callOrNull(st, "destroy")
		}
		return out
	}

	/* ---------- notes already in the PDF ---------- */

	/**
	 * Counts the notes on each page by reading the page's /Annots entry, without loading the page.
	 * Hidden annotations (pictures and links that belong to a note), popups, links and the
	 * pointers of callouts are not counted.
	 */
	fun scanNotes(onChunk: (Int, IntArray, IntArray) -> Unit) {
		scanFrom(0, onChunk)
	}

	private fun scanFrom(from: Int, onChunk: (Int, IntArray, IntArray) -> Unit) {
		bg(P_BACKGROUND) {
			val d = doc ?: return@bg
			val p = pdf ?: return@bg
			val n = d.countPages()
			val to = minOf(n, from + 40)
			val counts = IntArray(to - from)
			val cols = IntArray(to - from)
			for (i in from until to) {
				try { counts[i - from] = notesOn(p, i); if (counts[i - from] > 0) cols[i - from] = firstColour(p, i) } catch (_: Throwable) { }
			}
			ui { onChunk(from, counts, cols) }
			if (to < n && !closed) scanFrom(to, onChunk)
		}
	}

	/** The colour of the first note on a page (for the slider's marks); orange when it has none. */
	private fun firstColour(p: PDFDocument, i: Int): Int {
		val po = Reflect.call(p, "findPage", i) ?: return Ui.MARK
		val an = Reflect.callOrNull(po, "get", "Annots") ?: return Ui.MARK
		val size = Reflect.num(Reflect.callOrNull(an, "size")).toInt()
		for (k in 0 until size) {
			val a = Reflect.callOrNull(an, "get", k) ?: continue
			val sub = Reflect.callOrNull(Reflect.callOrNull(a, "get", "Subtype"), "asName")?.toString() ?: ""
			if (sub == "Link" || sub == "Popup" || sub == "Widget" || sub == "") continue
			val c = Reflect.callOrNull(a, "get", "C") ?: continue
			if (Reflect.isNull(c) || Reflect.num(Reflect.callOrNull(c, "size")).toInt() < 3) continue
			fun ch(j: Int) = (Reflect.num(Reflect.callOrNull(Reflect.callOrNull(c, "get", j), "asFloat")).toFloat() * 255f).toInt().coerceIn(0, 255)
			return Color.rgb(ch(0), ch(1), ch(2))
		}
		return Ui.MARK
	}

	private fun notesOn(p: PDFDocument, i: Int): Int {
		val po = Reflect.call(p, "findPage", i)
		if (Reflect.isNull(po)) return 0
		val an = Reflect.call(po!!, "get", "Annots")
		if (Reflect.isNull(an)) return 0
		val size = Reflect.num(Reflect.call(an!!, "size")).toInt()
		var c = 0
		for (k in 0 until size) {
			val a = Reflect.callOrNull(an, "get", k) ?: continue
			val sub = Reflect.callOrNull(Reflect.callOrNull(a, "get", "Subtype"), "asName")?.toString() ?: ""
			if (sub == "Link" || sub == "Popup" || sub == "Widget" || sub == "") continue
			val flags = Reflect.num(Reflect.callOrNull(Reflect.callOrNull(a, "get", "F"), "asInteger")).toInt()
			if (flags and 2 != 0) continue
			c++
		}
		return c
	}

	/* ---------- saving a repaired copy ---------- */

	fun saveCopy(out: Uri, onDone: (String?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val p = pdf
			if (p == null) { ui { onDone("Only PDF files can be saved") }; return@bg }
			try {
				val tmp = File(ctx.cacheDir, "save-" + System.currentTimeMillis() + ".pdf")
				Reflect.call(p, "save", tmp.absolutePath, "garbage=1,compress=yes")
				ctx.contentResolver.openOutputStream(out).use { os ->
					if (os == null) throw IllegalStateException("Android could not write there")
					tmp.inputStream().use { it.copyTo(os, 256 * 1024) }
				}
				tmp.delete()
				ui { onDone(null) }
			} catch (t: Throwable) {
				ui { onDone(t.message ?: t.toString()) }
			}
		}
	}

	/* ---------- text on a page (for selecting) ---------- */

	/** Every character on a page with its box (8 numbers per character, in page points). */
	class TextPage(val page: Int, val cps: IntArray, val quads: FloatArray, val line: IntArray, val block: IntArray) {
		val size: Int get() = cps.size

		fun cx(i: Int) = (quads[i * 8] + quads[i * 8 + 2] + quads[i * 8 + 4] + quads[i * 8 + 6]) / 4f
		fun cy(i: Int) = (quads[i * 8 + 1] + quads[i * 8 + 3] + quads[i * 8 + 5] + quads[i * 8 + 7]) / 4f

		/** Text from character a to b (inclusive). Lines of one paragraph are joined with a space. */
		fun text(a: Int, b: Int): String {
			val sb = StringBuilder()
			for (i in maxOf(0, a)..minOf(size - 1, b)) {
				if (i > a && line[i] != line[i - 1]) {
					val last = if (sb.isEmpty()) ' ' else sb[sb.length - 1]
					if (block[i] != block[i - 1]) sb.append('\n')
					else if (last == '-' ) sb.setLength(sb.length - 1)
					else if (last != ' ') sb.append(' ')
				}
				sb.appendCodePoint(cps[i])
			}
			return sb.toString()
		}

		/** One quad per line piece for characters a..b, for a highlight. */
		fun lineQuads(a: Int, b: Int): List<FloatArray> {
			val out = ArrayList<FloatArray>()
			var i = maxOf(0, a)
			val end = minOf(size - 1, b)
			while (i <= end) {
				var j = i
				while (j + 1 <= end && line[j + 1] == line[i]) j++
				// Leave out spaces at the ends of the piece.
				var s = i
				var e = j
				while (s < e && Character.isWhitespace(cps[s])) s++
				while (e > s && Character.isWhitespace(cps[e])) e--
				val q = FloatArray(8)
				q[0] = quads[s * 8]; q[1] = quads[s * 8 + 1]
				q[2] = quads[e * 8 + 2]; q[3] = quads[e * 8 + 3]
				q[4] = quads[s * 8 + 4]; q[5] = quads[s * 8 + 5]
				q[6] = quads[e * 8 + 6]; q[7] = quads[e * 8 + 7]
				if (!(s == e && Character.isWhitespace(cps[s]))) out.add(q)
				i = j + 1
			}
			return out
		}
	}

	fun textPage(page: Int, onDone: (TextPage?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			doc ?: return@bg
			val tp = try { readText(page) } catch (t: Throwable) { log("text failed on page " + (page + 1) + ": $t"); null }
			ui { onDone(tp) }
		}
	}

	private fun readText(page: Int): TextPage {
		val p = load(page).page
		val st = p.toStructuredText("preserve-whitespace,preserve-ligatures")
		val cps = ArrayList<Int>()
		val qs = ArrayList<Float>()
		val ln = ArrayList<Int>()
		val bk = ArrayList<Int>()
		try {
			var lineNo = 0
			var blockNo = 0
			val blocks = st.blocks
			if (blocks != null) for (b in blocks) {
				val lines = b?.lines ?: continue
				for (l in lines) {
					val chars = l?.chars ?: continue
					for (c in chars) {
						val q = c?.quad ?: continue
						cps.add(c.c)
						qs.add(q.ul_x); qs.add(q.ul_y); qs.add(q.ur_x); qs.add(q.ur_y)
						qs.add(q.ll_x); qs.add(q.ll_y); qs.add(q.lr_x); qs.add(q.lr_y)
						ln.add(lineNo); bk.add(blockNo)
					}
					lineNo++
				}
				blockNo++
			}
		} finally {
			st.destroy()
		}
		return TextPage(page, cps.toIntArray(), qs.toFloatArray(), ln.toIntArray(), bk.toIntArray())
	}

	/* ---------- annotations (notes) on a page ---------- */

	/** An annotation, known by its PDF object number so it can be found again after other edits. */
	class Annot(
		val id: Int, val type: Int, val rect: RectF, val quads: List<FloatArray>,
		val color: Int, val hidden: Boolean, val contents: String,
		/** Pen strokes: x,y,x,y… in page points. */
		val ink: List<FloatArray>,
		/** Margin's callout / text box / typewriter / picture / stamp details. */
		val obj: Obj?,
		/** Style of a note's text. */
		val style: TextStyle?,
		/** Number of pictures kept in this note. */
		val pics: Int,
		/** For a reply: the id of the note it answers. */
		val replyTo: Int,
		val icon: String,
		val fileName: String,
		/** For lines and arrows: x0, y0, x1, y1. */
		val line: FloatArray?,
		/** Names of files kept inside this note. */
		val files: List<String> = emptyList(),
		/** Where this note points (a website or a place in a PDF). */
		val link: NoteLink? = null,
		/** The user's own note kind (sticky notes). */
		val cat: String = "",
	) {
		val isMarkup: Boolean get() = type == PDFAnnotation.TYPE_HIGHLIGHT || type == PDFAnnotation.TYPE_UNDERLINE ||
			type == PDFAnnotation.TYPE_SQUIGGLY || type == PDFAnnotation.TYPE_STRIKE_OUT
		val isNote: Boolean get() = type == PDFAnnotation.TYPE_TEXT && replyTo == 0
		val isReply: Boolean get() = replyTo != 0
		val isInk: Boolean get() = type == PDFAnnotation.TYPE_INK
		val isObj: Boolean get() = obj != null
		val isCallout: Boolean get() = obj?.kind == Obj.CALLOUT
		val isPicture: Boolean get() = obj?.kind == Obj.PICTURE
		val isAttachment: Boolean get() = type == PDFAnnotation.TYPE_FILE_ATTACHMENT
		val isShape: Boolean get() = type == PDFAnnotation.TYPE_SQUARE || type == PDFAnnotation.TYPE_CIRCLE || type == PDFAnnotation.TYPE_LINE
		/** Things that can be dragged to another place. */
		val movable: Boolean get() = isNote || isObj || isAttachment || isShape || isInk
		/** Pen strokes and shapes can be made larger or smaller with a corner handle. */
		val resizable: Boolean get() = isInk || isNote || type == PDFAnnotation.TYPE_SQUARE || type == PDFAnnotation.TYPE_CIRCLE || type == PDFAnnotation.TYPE_LINE
		/** Where the text of a note lives (sticky note, highlight, callout…). */
		val text: String get() = obj?.text ?: contents
	}

	/** A form field. */
	class Widget(
		val id: Int, val type: Int, val rect: RectF, val value: String, val options: Array<String>,
		val readOnly: Boolean, val multiline: Boolean, val name: String
	)

	fun annots(page: Int, onDone: (List<Annot>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			doc ?: return@bg
			val out = try { readAnnots(page) } catch (t: Throwable) { log("notes failed on page " + (page + 1) + ": $t"); emptyList() }
			ui { onDone(out) }
		}
	}

	private fun readAnnots(page: Int): List<Annot> {
		val pg = load(page).page as? PDFPage ?: return emptyList()
		val out = ArrayList<Annot>()
		val list: Array<PDFAnnotation>? = pg.annotations
		if (list != null) for (a in list) {
			try { readOne(a)?.let { out.add(it) } } catch (_: Throwable) { }
		}
		return out
	}

	private fun str(o: com.artifex.mupdf.fitz.PDFObject?, key: String): String? = try {
		val v = o?.get(key)
		if (v == null || v.isNull) null else v.asString()
	} catch (_: Throwable) { null }

	private fun readOne(a: PDFAnnotation): Annot? {
		val t = a.type
		if (t == PDFAnnotation.TYPE_LINK || t == PDFAnnotation.TYPE_POPUP || t == PDFAnnotation.TYPE_WIDGET) return null
		val o = a.getObject()
		val b = a.bounds
		val qs = ArrayList<FloatArray>()
		if (t == PDFAnnotation.TYPE_HIGHLIGHT || t == PDFAnnotation.TYPE_UNDERLINE || t == PDFAnnotation.TYPE_SQUIGGLY || t == PDFAnnotation.TYPE_STRIKE_OUT) {
			val q: Array<Quad>? = try { a.quadPoints } catch (_: Throwable) { null }
			if (q != null) for (x in q) qs.add(floatArrayOf(x.ul_x, x.ul_y, x.ur_x, x.ur_y, x.ll_x, x.ll_y, x.lr_x, x.lr_y))
		}
		val ink = ArrayList<FloatArray>()
		if (t == PDFAnnotation.TYPE_INK) try {
			val il = a.inkList
			if (il != null) for (stroke in il) {
				if (stroke == null) continue
				val f = FloatArray(stroke.size * 2)
				for ((k, pt) in stroke.withIndex()) { f[k * 2] = pt.x; f[k * 2 + 1] = pt.y }
				ink.add(f)
			}
		} catch (_: Throwable) { }
		val c = try { a.color } catch (_: Throwable) { null }
		val rgb = if (c != null && c.size >= 3) Color.rgb((c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt())
			else if (c != null && c.size == 1) Color.rgb((c[0] * 255).toInt(), (c[0] * 255).toInt(), (c[0] * 255).toInt())
			else Color.YELLOW
		val contents = try { a.contents ?: "" } catch (_: Throwable) { "" }
		val obj = Obj.parse(str(o, Obj.KEY), contents) ?: Obj.parseOld(str(o, "MgnCallout"), contents)
		val pics = try { val p = o.get(PICS); if (p == null || p.isNull) 0 else p.size() } catch (_: Throwable) { 0 }
		if (obj != null) obj.pics = pics
		val replyTo = try { val irt = o.get("IRT"); if (irt == null || irt.isNull) 0 else irt.asIndirect() } catch (_: Throwable) { 0 }
		val icon = if (t == PDFAnnotation.TYPE_TEXT || t == PDFAnnotation.TYPE_FILE_ATTACHMENT) try { a.icon ?: "" } catch (_: Throwable) { "" } else ""
		var fileName = ""
		if (t == PDFAnnotation.TYPE_FILE_ATTACHMENT) try {
			val fs = a.filespec
			if (fs != null && !fs.isNull) fileName = pdf?.getFilespecParams(fs)?.filename ?: ""
		} catch (_: Throwable) { }
		var line: FloatArray? = null
		if (t == PDFAnnotation.TYPE_LINE) try { val l = a.line; if (l != null && l.size == 2) line = floatArrayOf(l[0].x, l[0].y, l[1].x, l[1].y) } catch (_: Throwable) { }
		val id = try { o.asIndirect() } catch (_: Throwable) { 0 }
		val files = ArrayList<String>()
		try {
			val arr = o.get(FILES)
			if (arr != null && !arr.isNull) for (k in 0 until arr.size()) files.add(pdf?.getFilespecParams(arr.get(k))?.filename ?: "file")
		} catch (_: Throwable) { }
		return Annot(id, t, RectF(b.x0, b.y0, b.x1, b.y1), qs, rgb, a.flags and 2 != 0, contents, ink, obj,
			TextStyle.parse(str(o, TextStyle.KEY)), pics, replyTo, icon, fileName, line, files,
			NoteLink.parse(str(o, NoteLink.KEY)), str(o, CAT) ?: "")
	}

	private fun findAnnot(pg: PDFPage, id: Int): PDFAnnotation? {
		val list: Array<PDFAnnotation> = pg.annotations ?: return null
		return list.firstOrNull { try { it.getObject().asIndirect() == id } catch (_: Throwable) { false } }
	}

	/** After an edit: rebuild the page's picture data and mark the file as changed. */
	private fun edited(page: Int, pg: PDFPage) {
		try { pg.update() } catch (_: Throwable) { }
		loaded[page]?.let { l -> try { l.list?.destroy() } catch (_: Throwable) { }; l.list = null }
		ui { dirty = true }
	}

	/** Read the editable Margin text model stored on a notebook PDF page (not an annotation). */
	fun notebookText(page: Int, onDone: (String?) -> Unit) {
		bg(P_VISIBLE) {
			try {
				val pg = load(page).page as? PDFPage ?: throw IllegalStateException("not a PDF page")
				val value = try { pg.getObject().get("MgnTextModel").asString() } catch (_: Throwable) { null }
				ui { onDone(value) }
			} catch (t: Throwable) { log("notebook text read failed: $t"); ui { onDone(null) } }
		}
	}

	/**
	 * Replace the notebook's native page-content text layer. Text is drawn as a transparent image
	 * XObject in the page Contents stream (never as a FreeText/text-box annotation); the editable
	 * rich-text model is stored beside it in the PDF page dictionary.
	 */
	fun setNotebookTextPage(page: Int, model: String, png: ByteArray, onDone: (Boolean) -> Unit) {
		edit(page, "Notebook text", { list, _ -> onDone(list != null) }) { pg ->
			val p = pdf ?: throw IllegalStateException("not a PDF")
			val pageObject = pg.getObject()
			var resources = pageObject.get("Resources")
			if (resources == null || resources.isNull) {
				resources = p.newDictionary()
				pageObject.put("Resources", resources)
			}
			var xobjects = resources.get("XObject")
			if (xobjects == null || xobjects.isNull) {
				xobjects = p.newDictionary()
				resources.put("XObject", xobjects)
			}
			val image = com.artifex.mupdf.fitz.Image(png)
			try { xobjects.put("MgnText", p.addImage(image)) } finally { image.destroy() }
			val contents = "q\n" + fmt(Notebooks.W) + " 0 0 " + fmt(Notebooks.H) + " 0 0 cm /MgnText Do\nQ\n"
			var layer = pageObject.get("MgnTextStream")
			if (layer != null && !layer.isNull && layer.isStream()) {
				layer.writeStream(contents)
			} else {
				layer = p.addStream(contents, null)
				pageObject.put("MgnTextStream", layer)
				val old = pageObject.get("Contents")
				if (old == null || old.isNull) pageObject.put("Contents", layer)
				else if (old.isArray()) old.push(layer)
				else {
					val all = p.newArray()
					all.push(old); all.push(layer)
					pageObject.put("Contents", all)
				}
			}
			pageObject.put("MgnTextModel", model)
			0
		}
	}

	private fun rgbFloats(rgb: Int) = floatArrayOf(Color.red(rgb) / 255f, Color.green(rgb) / 255f, Color.blue(rgb) / 255f)

	/** One undoable step (MuPDF's journal). */
	private fun <T> op(name: String, body: () -> T): T {
		val p = pdf
		var began = false
		try { if (p != null) { p.beginOperation(name); began = true } } catch (_: Throwable) { }
		try {
			val r = body()
			if (began) try { p!!.endOperation() } catch (_: Throwable) { }
			return r
		} catch (t: Throwable) {
			if (began) try { p!!.abandonOperation() } catch (_: Throwable) { }
			throw t
		}
	}

	/** Runs an edit on [page] on the worker; calls back with the page's annotations (null if it failed) and a new annotation's id. */
	private fun edit(page: Int, name: String, onDone: (List<Annot>?, Int) -> Unit, body: (PDFPage) -> Int) {
		bg(P_VISIBLE) {
			doc ?: return@bg
			try {
				val pg = load(page).page as? PDFPage ?: throw IllegalStateException("Only PDF files can have notes")
				val newId = op(name) {
					val id = body(pg)
					edited(page, pg)
					id
				}
				val list = readAnnots(page)
				ui { onDone(list, newId) }
			} catch (t: Throwable) {
				log("$name failed on page " + (page + 1) + ": $t")
				ui { onDone(null, 0) }
			}
		}
	}

	private fun idOf(a: PDFAnnotation) = try { a.getObject().asIndirect() } catch (_: Throwable) { 0 }

	private fun stamp(a: PDFAnnotation) {
		try { a.setModificationDate(java.util.Date()) } catch (_: Throwable) { }
	}

	/** Note text with its style: plain text for every app, rich text for Adobe & co, and Margin's own copy of the style. */
	private fun writeText(a: PDFAnnotation, text: String, st: TextStyle?) {
		a.setContents(text)
		if (st != null) {
			try { a.setRichContents(text, st.rich(text)) } catch (_: Throwable) { }
			a.getObject().put(TextStyle.KEY, st.json())
		}
	}

	/* ----- highlights, underlines, strike-outs, squiggles ----- */

	fun addMarkup(page: Int, type: Int, quads: List<FloatArray>, rgb: Int, note: String?, st: TextStyle?, pics: List<ByteArray>,
		ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Mark text", onDone) { pg ->
		val a = pg.createAnnotation(type)
		a.setQuadPoints(quads.map { Quad(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7]) }.toTypedArray())
		a.setColor(rgbFloats(rgb))
		if (!note.isNullOrEmpty()) writeText(a, note, st)
		addPics(a, pics)
		applyExtras(a, ex)
		stamp(a)
		upd(a)
		idOf(a)
	}

	fun recolor(page: Int, id: Int, rgb: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Colour", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = readOne(a)?.obj
		if (o != null) { o.color = rgb; writeObj(pg, a, o) } else { a.setColor(rgbFloats(rgb)); upd(a); id }
	}

	/** Turns a highlight into an underline or back (a new annotation with the same quads, colour and note). */
	fun switchType(page: Int, id: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Change type", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val nt = if (a.type == PDFAnnotation.TYPE_HIGHLIGHT) PDFAnnotation.TYPE_UNDERLINE else PDFAnnotation.TYPE_HIGHLIGHT
		val n = pg.createAnnotation(nt)
		n.setQuadPoints(a.quadPoints)
		n.setColor(a.color)
		val ct = a.contents
		if (!ct.isNullOrEmpty()) writeText(n, ct, TextStyle.parse(str(a.getObject(), TextStyle.KEY)))
		copyPics(a, n)
		copyKeys(a, n)
		upd(n)
		pg.deleteAnnotation(a)
		idOf(n)
	}

	/** Deletes notes, with their replies and the text boxes that belong to a picture. */
	fun deleteAnnots(page: Int, ids: List<Int>, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Delete", onDone) { pg ->
		val all = pg.annotations ?: emptyArray()
		val gone = HashSet(ids)
		for (a in all) {
			val r = try { readOne(a) } catch (_: Throwable) { null } ?: continue
			if (r.replyTo in ids || (r.obj?.group ?: 0) in ids) gone.add(r.id)
		}
		for (a in all) if (idOf(a) in gone) pg.deleteAnnotation(a)
		0
	}

	/** Sets the text (and style) of a note, highlight note, callout, text box or typewriter text. */
	fun setText(page: Int, id: Int, text: String, st: TextStyle, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Edit text", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = readOne(a)?.obj
		if (o != null) { o.text = text; o.style = st; writeObj(pg, a, o) }
		else { writeText(a, text, st); stamp(a); upd(a); id }
	}

	/* ----- sticky notes and replies ----- */

	fun addNote(page: Int, x: Float, y: Float, rgb: Int, text: String, st: TextStyle, icon: String, pics: List<ByteArray>,
		ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Note", onDone) { pg ->
		val a = pg.createAnnotation(PDFAnnotation.TYPE_TEXT)
		a.setRect(Rect(x, y, x + 20f, y + 20f))
		try { a.setIcon(icon) } catch (_: Throwable) { }
		a.setColor(rgbFloats(rgb))
		writeText(a, text, st)
		addPics(a, pics)
		applyExtras(a, ex)
		stamp(a)
		upd(a)
		idOf(a)
	}

	fun setIcon(page: Int, id: Int, icon: String, rgb: Int?, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Icon", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		a.setIcon(icon); if (rgb != null) a.setColor(rgbFloats(rgb)); upd(a); id
	}

	/** A reply to a note: a hidden note that points at it (the PDF "in reply to" link, as Adobe does). */
	fun addReply(page: Int, parentId: Int, text: String, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Reply", onDone) { pg ->
		val parent = findAnnot(pg, parentId) ?: throw IllegalStateException("note not found")
		val r = parent.rect
		val a = pg.createAnnotation(PDFAnnotation.TYPE_TEXT)
		a.setRect(Rect(r.x0, r.y0, r.x0 + 20f, r.y0 + 20f))
		try { a.setIcon("Comment") } catch (_: Throwable) { }
		a.setContents(text)
		a.setFlags(2)
		a.getObject().put("IRT", parent.getObject())
		a.getObject().put("RT", pdf!!.newName("R"))
		stamp(a)
		upd(a)
		idOf(a)
	}

	/* ----- pictures kept inside notes ----- */

	private val PICS = "MgnPics"

	private fun addPics(a: PDFAnnotation, pics: List<ByteArray>) {
		if (pics.isEmpty()) return
		val p = pdf ?: return
		val o = a.getObject()
		val old = o.get(PICS)
		val arr = p.newArray()
		if (old != null && !old.isNull) for (k in 0 until old.size()) arr.push(old.get(k))
		for (bytes in pics) {
			val buf = com.artifex.mupdf.fitz.Buffer()
			buf.writeBytes(bytes)
			val now = System.currentTimeMillis()
			val fs = p.addEmbeddedFile("picture-" + now + "-" + arr.size() + ".jpg", "image/jpeg", buf, now, now, false)
			arr.push(fs)
		}
		o.put(PICS, arr)
	}

	private fun copyPics(from: PDFAnnotation, to: PDFAnnotation) {
		val old = from.getObject().get(PICS)
		if (old != null && !old.isNull) to.getObject().put(PICS, old)
	}

	fun addPictures(page: Int, id: Int, pics: List<ByteArray>, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Add picture", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		addPics(a, pics)
		val o = readOne(a)?.obj
		if (o != null && o.isText) writeObj(pg, a, o) else { upd(a); id }
	}

	fun removePicture(page: Int, id: Int, index: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Remove picture", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val o = a.getObject()
		val old = o.get(PICS)
		if (old != null && !old.isNull) {
			val arr = pdf!!.newArray()
			for (k in 0 until old.size()) if (k != index) arr.push(old.get(k))
			if (arr.size() == 0) o.delete(PICS) else o.put(PICS, arr)
		}
		val ob = readOne(a)?.obj
		if (ob != null && ob.isText) writeObj(pg, a, ob) else { upd(a); id }
	}

	/** The pictures of a note (JPEG bytes), for showing them. */
	fun loadPictures(page: Int, id: Int, onDone: (List<ByteArray>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val out = ArrayList<ByteArray>()
			try {
				val pg = load(page).page as? PDFPage
				val a = pg?.let { findAnnot(it, id) }
				val arr = a?.getObject()?.get(PICS)
				if (arr != null && !arr.isNull) for (k in 0 until arr.size()) {
					try { pdf!!.loadEmbeddedFileContents(arr.get(k))?.asByteArray()?.let { out.add(it) } } catch (_: Throwable) { }
				}
			} catch (t: Throwable) { log("pictures failed: $t") }
			ui { onDone(out) }
		}
	}

	/* ----- callouts, text boxes, typewriter text, pictures, stamps ----- */

	private fun wantType(o: Obj) = if (o.isText) PDFAnnotation.TYPE_FREE_TEXT else PDFAnnotation.TYPE_STAMP

	fun addObj(page: Int, o: Obj, pics: List<ByteArray>, ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Add", onDone) { pg ->
		val a = pg.createAnnotation(wantType(o))
		addPics(a, pics)
		applyExtras(a, ex)
		writeObj(pg, a, o)
	}

	fun updateObj(page: Int, id: Int, o: Obj, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Change", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
		writeObj(pg, a, o)
	}

	private fun fmt(f: Float) = String.format(java.util.Locale.US, "%.3f", f)

	/**
	 * Saves an object. Text objects become standard FreeText annotations (callout / text box /
	 * typewriter, editable in Adobe) whose look is Margin's own drawing; pictures and stamps become
	 * Stamp annotations. Returns the annotation's id (a new one if its type had to change).
	 */
	private fun writeObj(pg: PDFPage, a0: PDFAnnotation, o: Obj): Int {
		val p = pdf ?: throw IllegalStateException("not a PDF")
		var a = a0
		if (a.type != wantType(o)) {
			// e.g. a callout saved by an older version as a stamp: replace it.
			val n = pg.createAnnotation(wantType(o))
			copyPics(a, n)
			copyKeys(a, n)
			pg.deleteAnnotation(a)
			a = n
		}
		val po = a.getObject()
		o.pics = try { val x = po.get(PICS); if (x == null || x.isNull) 0 else x.size() } catch (_: Throwable) { 0 }
		if (o.isText || o.kind == Obj.STAMP) Art.fit(o)
		var picture: Bitmap? = null
		if (o.kind == Obj.PICTURE) {
			val arr = po.get(PICS)
			if (arr != null && !arr.isNull && arr.size() > 0) {
				val bytes = p.loadEmbeddedFileContents(arr.get(0))?.asByteArray()
				if (bytes != null) picture = Art.decode(bytes, 900)
			}
		}
		val (bm, r) = Art.render(o, picture, if (o.kind == Obj.PICTURE) 900f else 1600f)
		picture?.recycle()
		val png = Art.png(bm)
		bm.recycle()
		val img = com.artifex.mupdf.fitz.Image(png)
		try {
			if (o.isText) {
				a.setIntent(when (o.kind) { Obj.CALLOUT -> PDFAnnotation.IT_FREETEXT_CALLOUT; Obj.TYPEWRITER -> PDFAnnotation.IT_FREETEXT_TYPEWRITER; else -> PDFAnnotation.IT_DEFAULT })
				a.setRect(Rect(r.left, r.top, r.right, r.bottom))
				if (o.kind == Obj.CALLOUT && o.hasTip) try {
					val ex = o.tipX.coerceIn(o.box.left, o.box.right)
					val ey = o.tipY.coerceIn(o.box.top, o.box.bottom)
					a.setCalloutLine(arrayOf(com.artifex.mupdf.fitz.Point(o.tipX, o.tipY), com.artifex.mupdf.fitz.Point(ex, ey)))
					a.setLineEndingStyles(PDFAnnotation.LINE_ENDING_CLOSED_ARROW, PDFAnnotation.LINE_ENDING_NONE)
				} catch (_: Throwable) { }
				else try { a.setCalloutLine() } catch (_: Throwable) { }
				try { a.setDefaultAppearance("Helv", o.style.pt.toFloat(), rgbFloats(o.style.color)) } catch (_: Throwable) { }
				writeText(a, o.text, o.style)
				a.setColor(rgbFloats(o.color))
				try { a.setBorderWidth(if (o.kind == Obj.TYPEWRITER) 0f else 0.9f) } catch (_: Throwable) { }
				// Where the text box sits inside the annotation (for apps that redraw it).
				val rd = p.newArray()
				rd.push(o.box.left - r.left); rd.push(o.box.top - r.top); rd.push(r.right - o.box.right); rd.push(r.bottom - o.box.bottom)
				po.put("RD", rd)
				po.put(Obj.KEY, o.json())
				stamp(a)
				upd(a)
				// Margin's drawing as the annotation's look (set last, so MuPDF keeps it).
				val ref = p.addImage(img)
				val xo = p.newDictionary()
				xo.put("I", ref)
				val res = p.newDictionary()
				res.put("XObject", xo)
				val w = r.width(); val h = r.height()
				val buf = com.artifex.mupdf.fitz.Buffer()
				buf.writeLine("q " + fmt(w) + " 0 0 " + fmt(h) + " 0 0 cm /I Do Q")
				// MuPDF's update() works out a FreeText's place from its box and pointer tip only, so a
				// curve bending outside them was squeezed into that smaller place: put back the real one
				// before the look (which is set last, so MuPDF keeps both).
				a.setRect(Rect(r.left, r.top, r.right, r.bottom))
				a.setAppearance(Rect(0f, 0f, w, h), res, buf)
			} else {
				a.setRect(Rect(r.left, r.top, r.right, r.bottom))
				a.setContents(if (o.kind == Obj.STAMP) o.label else o.text)
				a.setColor(rgbFloats(o.color))
				po.put(Obj.KEY, o.json())
				a.setStampImage(img)
				stamp(a)
				upd(a)
			}
		} finally {
			img.destroy()
		}
		return idOf(a)
	}

	/** A picture placed on the page: the full picture is kept inside, the page shows a small version. */
	fun addPicture(page: Int, x: Float, y: Float, jpeg: ByteArray, w: Int, h: Int, long: Float = 110f, label: String = "", ex: Extras? = null, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Picture", onDone) { pg ->
		val s = long / maxOf(w, h)
		val o = Obj(Obj.PICTURE, RectF(x, y, x + w * s, y + h * s), color = if (label.isEmpty()) Color.BLACK else 0xFF2F6F6A.toInt(), label = label)
		val a = pg.createAnnotation(PDFAnnotation.TYPE_STAMP)
		addPics(a, listOf(jpeg))
		applyExtras(a, ex)
		writeObj(pg, a, o)
	}

	/** Moves a note, object, attachment or shape by (dx, dy) page points. A callout's pointer tip stays where it points; a picture's text boxes move with it. */
	fun moveAnnot(page: Int, id: Int, dx: Float, dy: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Move", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val r0 = readOne(a)
		val o = r0?.obj
		var nid = id
		if (o != null) {
			o.box.offset(dx, dy)
			// A curved line keeps its shape: its bend moves half as far as the box (the tip stays).
			if (!o.cx.isNaN()) { o.cx += dx / 2f; o.cy += dy / 2f }
			nid = writeObj(pg, a, o)
			if (o.kind == Obj.PICTURE) for (x in pg.annotations ?: emptyArray()) {
				val xo = try { readOne(x)?.obj } catch (_: Throwable) { null } ?: continue
				if (xo.group == id) { xo.box.offset(dx, dy); if (xo.hasTip) { xo.tipX += dx; xo.tipY += dy }; xo.group = nid; writeObj(pg, x, xo) }
			}
		} else if (a.type == PDFAnnotation.TYPE_INK) {
			val il = a.inkList
			if (il != null) a.setInkList(il.filterNotNull().map { st -> st.map { com.artifex.mupdf.fitz.Point(it.x + dx, it.y + dy) }.toTypedArray() }.toTypedArray())
			upd(a)
		} else if (a.type == PDFAnnotation.TYPE_LINE) {
			val l = a.line
			a.setLine(com.artifex.mupdf.fitz.Point(l[0].x + dx, l[0].y + dy), com.artifex.mupdf.fitz.Point(l[1].x + dx, l[1].y + dy))
			upd(a)
		} else {
			val r = a.rect
			a.setRect(Rect(r.x0 + dx, r.y0 + dy, r.x1 + dx, r.y1 + dy))
			upd(a)
		}
		nid
	}

	/** Makes a pen stroke or shape fill [to] instead of [from] (page points). */
	fun resizeAnnot(page: Int, id: Int, from: RectF, to: RectF, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Resize", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
		val sx = if (from.width() > 0.1f) to.width() / from.width() else 1f
		val sy = if (from.height() > 0.1f) to.height() / from.height() else 1f
		fun pt(x: Float, y: Float) = com.artifex.mupdf.fitz.Point(to.left + (x - from.left) * sx, to.top + (y - from.top) * sy)
		when (a.type) {
			PDFAnnotation.TYPE_INK -> {
				val il = a.inkList
				if (il != null) a.setInkList(il.filterNotNull().map { st -> st.map { pt(it.x, it.y) }.toTypedArray() }.toTypedArray())
			}
			PDFAnnotation.TYPE_LINE -> { val l = a.line; a.setLine(pt(l[0].x, l[0].y), pt(l[1].x, l[1].y)) }
			PDFAnnotation.TYPE_TEXT -> {
				val s = Math.round(maxOf(to.width(), to.height())).coerceIn(10, 72)
				if (s <= 20) a.getObject().delete(SIZE) else a.getObject().put(SIZE, s)
				a.setRect(Rect(to.left, to.top, to.left + s, to.top + s))
			}
			else -> { val r = a.rect; val p0 = pt(r.x0, r.y0); val p1 = pt(r.x1, r.y1); a.setRect(Rect(minOf(p0.x, p1.x), minOf(p0.y, p1.y), maxOf(p0.x, p1.x), maxOf(p0.y, p1.y))) }
		}
		upd(a)
		id
	}

	/* ----- what a note holds besides its text: files, a link, a note kind ----- */

	private val FILES = "MgnFiles"
	private val SIZE = "MgnSize"

	private fun noteSize(a: PDFAnnotation): Int = try { val v = a.getObject().get(SIZE); if (v == null || v.isNull) 0 else v.asInteger() } catch (_: Throwable) { 0 }

	/** Updates an annotation's look. A sticky note larger than the standard 20 pt gets Margin's own drawing (MuPDF keeps icons at 20 pt). */
	private fun upd(a: PDFAnnotation) {
		val big = a.type == PDFAnnotation.TYPE_TEXT && noteSize(a) > 20
		val r0 = if (big) a.rect else null
		a.update()
		if (big && r0 != null) try { noteLook(a, r0) } catch (t: Throwable) { log("note icon failed: $t") }
	}

	private fun noteLook(a: PDFAnnotation, r0: Rect) {
		val p = pdf ?: return
		val s = noteSize(a).toFloat()
		val c = try { a.color } catch (_: Throwable) { null }
		val rgb = if (c != null && c.size >= 3) Color.rgb((c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt()) else Color.YELLOW
		val icon = try { a.icon ?: "Note" } catch (_: Throwable) { "Note" }
		val px = minOf(192, (s * 4).toInt())
		val bm = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
		val cv = android.graphics.Canvas(bm)
		val k = px / s
		val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = rgb }
		val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = 0.8f * k; color = 0x66000000 }
		val box = RectF(0.5f * k, 0.5f * k, px - 0.5f * k, px - 0.5f * k)
		cv.drawRoundRect(box, s * 0.15f * k, s * 0.15f * k, fill)
		cv.drawRoundRect(box, s * 0.15f * k, s * 0.15f * k, line)
		val res = when (icon) { "Comment" -> R.drawable.ic_n_comment; "Key" -> R.drawable.ic_n_key; "Help" -> R.drawable.ic_n_help; "Paragraph", "NewParagraph" -> R.drawable.ic_n_para; "Insert" -> R.drawable.ic_n_insert; else -> R.drawable.ic_note }
		val dark = (Color.red(rgb) * 299 + Color.green(rgb) * 587 + Color.blue(rgb) * 114) / 1000 < 140
		val dr = ctx.getDrawable(res)
		if (dr != null) {
			dr.setTint(if (dark) Color.WHITE else 0xFF1C1B19.toInt())
			val m = (px * 0.14f).toInt()
			dr.setBounds(m, m, px - m, px - m)
			dr.draw(cv)
		}
		val png = Art.png(bm)
		bm.recycle()
		val img = com.artifex.mupdf.fitz.Image(png)
		try {
			a.setRect(Rect(r0.x0, r0.y0, r0.x0 + s, r0.y0 + s))
			val ref = p.addImage(img)
			val xo = p.newDictionary(); xo.put("I", ref)
			val rd = p.newDictionary(); rd.put("XObject", xo)
			val buf = com.artifex.mupdf.fitz.Buffer()
			buf.writeLine("q " + fmt(s) + " 0 0 " + fmt(s) + " 0 0 cm /I Do Q")
			a.setAppearance(Rect(0f, 0f, s, s), rd, buf)
		} finally { img.destroy() }
	}
	private val CAT = "MgnCat"

	/** Changes to a note's files, link and kind, done together with the edit that adds or changes it. */
	class Extras(
		val link: NoteLink? = null, val setLink: Boolean = false,
		val cat: String? = null,
		val files: List<Uri> = emptyList(), val removeFiles: List<Int> = emptyList(),
		/** Sticky-note icon size in points (20 is the standard size). */
		val size: Int? = null,
	) {
		val empty: Boolean get() = !setLink && cat == null && files.isEmpty() && removeFiles.isEmpty() && size == null
	}

	private fun applyExtras(a: PDFAnnotation, ex: Extras?) {
		if (ex == null || ex.empty) return
		val p = pdf ?: return
		val o = a.getObject()
		if (ex.setLink) { if (ex.link == null) o.delete(NoteLink.KEY) else o.put(NoteLink.KEY, ex.link.json()) }
		if (ex.cat != null) { if (ex.cat.isEmpty()) o.delete(CAT) else o.put(CAT, Art.ascii(ex.cat)) }
		if (ex.size != null && a.type == PDFAnnotation.TYPE_TEXT) {
			val r = a.rect
			val s = ex.size.coerceIn(10, 72)
			if (s <= 20) o.delete(SIZE) else o.put(SIZE, s)
			a.setRect(Rect(r.x0, r.y0, r.x0 + s, r.y0 + s))
		}
		if (ex.removeFiles.isNotEmpty() || ex.files.isNotEmpty()) {
			val old = o.get(FILES)
			val arr = p.newArray()
			if (old != null && !old.isNull) for (k in 0 until old.size()) if (k !in ex.removeFiles) arr.push(old.get(k))
			for (u in ex.files) {
				val meta = Files.meta(ctx, u)
				if (meta.size > 40L * 1024 * 1024) throw IOException(meta.name + " is larger than 40 MB")
				val bytes = ctx.contentResolver.openInputStream(u)?.use { it.readBytes() } ?: throw IOException("Android could not open " + meta.name)
				val buf = com.artifex.mupdf.fitz.Buffer()
				buf.writeBytes(bytes)
				val now = System.currentTimeMillis()
				arr.push(p.addEmbeddedFile(meta.name, ctx.contentResolver.getType(u) ?: "application/octet-stream", buf, now, now, true))
			}
			if (arr.size() == 0) o.delete(FILES) else o.put(FILES, arr)
		}
	}

	/** Changes only the files, link or kind of a note. */
	fun setExtras(page: Int, id: Int, ex: Extras, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Change note", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		applyExtras(a, ex)
		val o = readOne(a)?.obj
		if (o != null && o.isText) writeObj(pg, a, o) else { upd(a); id }
	}

	private fun copyKeys(from: PDFAnnotation, to: PDFAnnotation) {
		val f = from.getObject(); val t = to.getObject()
		for (k in arrayOf(FILES, NoteLink.KEY, CAT)) { val v = f.get(k); if (v != null && !v.isNull) t.put(k, v) }
	}

	/** Writes a file kept inside a note out (to open or share it). */
	fun openNoteFile(page: Int, id: Int, index: Int, onDone: (File?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			var out: File? = null
			try {
				val pg = load(page).page as PDFPage
				val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
				val fs = a.getObject().get(FILES).get(index)
				val name = (pdf!!.getFilespecParams(fs)?.filename ?: "file").replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "file" }
				val bytes = pdf!!.loadEmbeddedFileContents(fs)?.asByteArray() ?: throw IOException("the file is empty")
				val f = File(ShareProvider.dir(ctx), name)
				FileOutputStream(f).use { it.write(bytes) }
				out = f
			} catch (t: Throwable) { log("note file failed: $t") }
			val f = out
			ui { onDone(f) }
		}
	}

	/* ----- a note shown on the page as a callout, and back ----- */

	/** Turns a sticky note or a highlight's note into a callout (the highlight stays, without its note). */
	fun noteToCallout(page: Int, id: Int, o: Obj, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Show on page", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("note not found")
		val ao = a.getObject()
		o.text = a.contents ?: ""
		o.style = TextStyle.parse(str(ao, TextStyle.KEY)) ?: o.style
		val n = pg.createAnnotation(PDFAnnotation.TYPE_FREE_TEXT)
		copyPics(a, n)
		copyKeys(a, n)
		if (a.type == PDFAnnotation.TYPE_TEXT) {
			// Replies follow the callout.
			for (x in pg.annotations ?: emptyArray()) {
				val irt = try { x.getObject().get("IRT") } catch (_: Throwable) { null }
				if (irt != null && !irt.isNull && irt.asIndirect() == id) x.getObject().put("IRT", n.getObject())
			}
			o.src = 0
			pg.deleteAnnotation(a)
		} else {
			o.src = id
			a.setContents("")
			for (k in arrayOf(PICS, FILES, NoteLink.KEY, TextStyle.KEY, "RC")) ao.delete(k)
			upd(a)
		}
		writeObj(pg, n, o)
	}

	/** Turns a callout back into a note: into its highlight if it came from one, else a sticky note at its point. */
	fun calloutToNote(page: Int, id: Int, icon: String, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Back to note", onDone) { pg ->
		val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
		val o = readOne(a)?.obj ?: throw IllegalStateException("not a callout")
		val src = if (o.src != 0) findAnnot(pg, o.src) else null
		val target: PDFAnnotation
		if (src != null) target = src
		else {
			target = pg.createAnnotation(PDFAnnotation.TYPE_TEXT)
			val x = if (o.hasTip) o.tipX else o.box.left
			val y = if (o.hasTip) o.tipY else o.box.top
			target.setRect(Rect(x - 10f, y - 10f, x + 10f, y + 10f))
			try { target.setIcon(icon) } catch (_: Throwable) { }
			target.setColor(rgbFloats(o.color))
			for (x2 in pg.annotations ?: emptyArray()) {
				val irt = try { x2.getObject().get("IRT") } catch (_: Throwable) { null }
				if (irt != null && !irt.isNull && irt.asIndirect() == id) x2.getObject().put("IRT", target.getObject())
			}
		}
		if (o.text.isNotEmpty()) writeText(target, o.text, o.style)
		copyPics(a, target)
		copyKeys(a, target)
		stamp(target)
		upd(target)
		pg.deleteAnnotation(a)
		idOf(target)
	}

	/* ----- what Margin leaves out when drawing (compact callouts, the object being edited) ----- */

	/** 0 draw callouts, 1 or 2 leave them out (compact or hidden in Margin; the PDF keeps them). */
	@Volatile private var calloutMode = 0
	@Volatile private var skipIds: Set<Int> = emptySet()

	fun setDrawFilter(mode: Int, skip: Set<Int>, onDone: (Boolean) -> Unit) {
		bg(P_VISIBLE - 1) {
			val changed = calloutMode != mode || skipIds != skip
			if (changed) {
				calloutMode = mode
				skipIds = skip
				for (l in loaded.values) { try { l.list?.destroy() } catch (_: Throwable) { }; l.list = null }
			}
			ui { onDone(changed) }
		}
	}

	private fun filtered(p: Page): DisplayList? {
		val pg = p as? PDFPage ?: return null
		if (calloutMode == 0 && skipIds.isEmpty()) return null
		val dl = DisplayList(pg.bounds)
		val dev = com.artifex.mupdf.fitz.DisplayListDevice(dl)
		val id = Matrix.Identity()
		try {
			pg.runPageContents(dev, id, null)
			for (a in pg.annotations ?: emptyArray()) {
				try {
					if (a.type == PDFAnnotation.TYPE_POPUP || (a.flags and (PDFAnnotation.IS_HIDDEN or PDFAnnotation.IS_NO_VIEW)) != 0) continue
					if (idOf(a) in skipIds) continue
					if (calloutMode != 0 && a.type == PDFAnnotation.TYPE_FREE_TEXT) {
						val js = str(a.getObject(), Obj.KEY)
						if (js != null && Obj.parse(js, "")?.kind == Obj.CALLOUT) continue
					}
					a.run(dev, id, null)
				} catch (_: Throwable) { }
			}
			pg.runPageWidgets(dev, id, null)
			dev.close()
		} finally { dev.destroy() }
		return dl
	}

	/* ----- pen, shapes, eraser ----- */

	fun addInk(page: Int, stroke: FloatArray, rgb: Int, width: Float, opacity: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Pen", onDone) { pg ->
		val a = pg.createAnnotation(PDFAnnotation.TYPE_INK)
		val pts = Array(stroke.size / 2) { com.artifex.mupdf.fitz.Point(stroke[it * 2], stroke[it * 2 + 1]) }
		a.addInkList(pts)
		a.setColor(rgbFloats(rgb))
		a.setBorderWidth(width)
		if (opacity < 1f) a.setOpacity(opacity)
		stamp(a)
		upd(a)
		idOf(a)
	}

	/** Shapes: 0 rectangle, 1 oval, 2 line, 3 arrow; from (x0, y0) to (x1, y1). */
	fun addShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, rgb: Int, width: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Shape", onDone) { pg ->
		val a: PDFAnnotation
		if (kind <= 1) {
			a = pg.createAnnotation(if (kind == 0) PDFAnnotation.TYPE_SQUARE else PDFAnnotation.TYPE_CIRCLE)
			a.setRect(Rect(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)))
		} else {
			a = pg.createAnnotation(PDFAnnotation.TYPE_LINE)
			a.setLine(com.artifex.mupdf.fitz.Point(x0, y0), com.artifex.mupdf.fitz.Point(x1, y1))
			if (kind == 3) a.setLineEndingStyles(PDFAnnotation.LINE_ENDING_NONE, PDFAnnotation.LINE_ENDING_CLOSED_ARROW)
		}
		a.setColor(rgbFloats(rgb))
		a.setBorderWidth(width)
		stamp(a)
		upd(a)
		idOf(a)
	}

	/** Partial eraser: removes the parts of pen strokes within [radius] of the eraser's path; strokes split where cut. */
	fun eraseInk(page: Int, path: FloatArray, radius: Float, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Erase", onDone) { pg ->
		val r2 = radius * radius
		fun near(x: Float, y: Float): Boolean {
			var k = 0
			while (k + 1 < path.size) { val dx = x - path[k]; val dy = y - path[k + 1]; if (dx * dx + dy * dy <= r2) return true; k += 2 }
			return false
		}
		for (a in pg.annotations ?: emptyArray()) {
			if (a.type != PDFAnnotation.TYPE_INK) continue
			val strokes = a.inkList ?: continue
			var changed = false
			val keep = ArrayList<Array<com.artifex.mupdf.fitz.Point>>()
			for (s in strokes) {
				if (s == null) continue
				var run = ArrayList<com.artifex.mupdf.fitz.Point>()
				for (pt in s) {
					if (near(pt.x, pt.y)) { changed = true; if (run.size >= 2) keep.add(run.toTypedArray()); run = ArrayList() }
					else run.add(pt)
				}
				if (run.size >= 2) keep.add(run.toTypedArray())
			}
			if (!changed) continue
			if (keep.isEmpty()) pg.deleteAnnotation(a)
			else { a.setInkList(keep.toTypedArray()); upd(a) }
		}
		0
	}

	/* ----- attachments (paperclip) ----- */

	fun addAttachment(page: Int, x: Float, y: Float, uri: Uri, rgb: Int, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Attach file", onDone) { pg ->
		val p = pdf ?: throw IllegalStateException("not a PDF")
		val meta = Files.meta(ctx, uri)
		if (meta.size > 80L * 1024 * 1024) throw IOException("the file is larger than 80 MB")
		val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("Android could not open the file")
		val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
		val buf = com.artifex.mupdf.fitz.Buffer()
		buf.writeBytes(bytes)
		val now = System.currentTimeMillis()
		val fs = p.addEmbeddedFile(meta.name, mime, buf, now, now, true)
		val a = pg.createAnnotation(PDFAnnotation.TYPE_FILE_ATTACHMENT)
		a.setRect(Rect(x, y, x + 14f, y + 20f))
		try { a.setIcon("Paperclip") } catch (_: Throwable) { }
		a.setFilespec(fs)
		a.setContents(meta.name)
		a.setColor(rgbFloats(rgb))
		stamp(a)
		upd(a)
		idOf(a)
	}

	/** Writes an attached file out (to open or share it). */
	fun openAttachment(page: Int, id: Int, onDone: (File?) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			var out: File? = null
			try {
				val pg = load(page).page as PDFPage
				val a = findAnnot(pg, id) ?: throw IllegalStateException("not found")
				val fs = a.filespec
				val name = (pdf!!.getFilespecParams(fs)?.filename ?: "attachment").replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "attachment" }
				val bytes = pdf!!.loadEmbeddedFileContents(fs)?.asByteArray() ?: throw IOException("the file is empty")
				val f = File(ShareProvider.dir(ctx), name)
				FileOutputStream(f).use { it.write(bytes) }
				out = f
			} catch (t: Throwable) { log("attachment failed: $t") }
			val f = out
			ui { onDone(f) }
		}
	}

	/* ----- forms ----- */

	fun widgets(page: Int, onDone: (List<Widget>) -> Unit) {
		bg(P_VISIBLE_SHARP) {
			val out = ArrayList<Widget>()
			try {
				val pg = load(page).page as? PDFPage
				val ws = pg?.widgets
				if (ws != null) for (w in ws) try {
					val b = w.bounds
					val opts = if (w.isChoice) (w.options ?: emptyArray()) else emptyArray()
					out.add(Widget(idOf(w), w.fieldType, RectF(b.x0, b.y0, b.x1, b.y1), w.value ?: "", opts, w.isReadOnly, w.isText && w.isMultiline, w.name ?: ""))
				} catch (_: Throwable) { }
			} catch (t: Throwable) { log("form fields failed on page " + (page + 1) + ": $t") }
			ui { onDone(out) }
		}
	}

	/** Fills a form field: a text or choice value, or toggles a check box / radio button. */
	fun setWidget(page: Int, id: Int, value: String?, onDone: (List<Annot>?, Int) -> Unit) = edit(page, "Fill in", onDone) { pg ->
		val w = pg.widgets?.firstOrNull { idOf(it) == id } ?: throw IllegalStateException("field not found")
		when {
			w.isCheckbox || w.isRadioButton -> w.toggle()
			w.isChoice -> w.setChoiceValue(value ?: "")
			else -> w.setTextValue(value ?: "")
		}
		w.update()
		0
	}

	/* ---------- undo / redo ---------- */

	fun undo(redo: Boolean, onDone: (Boolean) -> Unit) {
		bg(P_VISIBLE) {
			val p = pdf ?: return@bg
			var ok = false
			try {
				if (if (redo) p.canRedo() else p.canUndo()) {
					if (redo) p.redo() else p.undo()
					ok = true
					// Pages may have changed anywhere: load them again.
					for (l in loaded.values) free(l)
					loaded.clear()
				}
			} catch (t: Throwable) { log("undo failed: $t") }
			val d = try { p.hasUnsavedChanges() } catch (_: Throwable) { true }
			ui { if (ok) dirty = d; onDone(ok) }
		}
	}

	fun notesOnPage(page: Int, onDone: (Int) -> Unit) {
		bg(P_BACKGROUND) {
			val p = pdf ?: return@bg
			val c = try { notesOn(p, page) } catch (_: Throwable) { 0 }
			ui { onDone(c) }
		}
	}

	/* ---------- all notes, for the Notes panel ---------- */

	class NoteItem(val page: Int, val annot: Annot, val quote: String)

	/** Every note in the PDF, page by page ([onPage] for each page with notes, then [onDone]). */
	fun allNotes(onPage: (Int, List<NoteItem>) -> Unit, onDone: () -> Unit): SearchToken {
		val tok = SearchToken()
		bg(P_SEARCH) {
			val d = doc ?: return@bg
			val p = pdf
			if (p == null) { ui { onDone() }; return@bg }
			val n = d.countPages()
			val withNotes = ArrayList<Int>()
			for (i in 0 until n) { if (tok.stopped) return@bg; try { if (notesOn(p, i) > 0) withNotes.add(i) } catch (_: Throwable) { } }
			if (withNotes.isEmpty()) { ui { onDone() }; return@bg }
			for ((k, i) in withNotes.withIndex()) {
				val last = k == withNotes.size - 1
				bg(P_SEARCH) {
					if (tok.stopped) return@bg
					val items = ArrayList<NoteItem>()
					try {
						val list = readAnnots(i).filter { !it.hidden }
						val tp = if (list.any { it.isMarkup }) try { readText(i) } catch (_: Throwable) { null } else null
						for (an in list) {
							val quote = if (an.isMarkup && tp != null) textUnder(tp, an.quads) else ""
							items.add(NoteItem(i, an, quote))
						}
					} catch (t: Throwable) { log("notes list failed on page " + (i + 1) + ": $t") }
					ui { if (!tok.stopped) { if (items.isNotEmpty()) onPage(i, items); if (last) onDone() } }
				}
			}
		}
		return tok
	}

	private fun textUnder(tp: TextPage, quads: List<FloatArray>): String {
		var a = -1
		var b = -1
		for (i in 0 until tp.size) {
			val x = tp.cx(i); val y = tp.cy(i)
			if (quads.any { q -> x >= minOf(q[0], q[4]) && x <= maxOf(q[2], q[6]) && y >= minOf(q[1], q[3]) && y <= maxOf(q[5], q[7]) }) {
				if (a < 0) a = i
				b = i
			}
		}
		return if (a >= 0) tp.text(a, b).trim() else ""
	}

	/* ---------- a PDF of only the pages with notes ---------- */

	fun exportPages(pages: List<Int>, out: Uri, onDone: (String?) -> Unit) {
		bg(P_PREFETCH) {
			val p = pdf
			if (p == null) { ui { onDone("Only PDF files can be exported") }; return@bg }
			var nd: PDFDocument? = null
			try {
				nd = PDFDocument()
				for (i in pages) nd.graftPage(nd.countPages(), p, i)
				val tmp = File(ctx.cacheDir, "export-" + System.currentTimeMillis() + ".pdf")
				nd.save(tmp.absolutePath, "garbage=1,compress=yes")
				ctx.contentResolver.openOutputStream(out, "wt").use { os ->
					if (os == null) throw IOException("Android could not write there")
					tmp.inputStream().use { it.copyTo(os, 256 * 1024) }
				}
				tmp.delete()
				ui { onDone(null) }
			} catch (t: Throwable) {
				ui { onDone(t.message ?: t.toString()) }
			} finally {
				try { nd?.destroy() } catch (_: Throwable) { }
			}
		}
	}

	/* ---------- saving into the original file ---------- */

	/**
	 * Writes the changes into the PDF itself. Normally MuPDF appends only the changes to the end of
	 * the file (an incremental save), so even a 500 MB PDF saves quickly and nothing is copied. If the
	 * file can't be written that way, the whole PDF is saved to a temporary file, copied over the
	 * original, and reopened. [first] runs it before everything else waiting (used when closing).
	 */
	fun save(first: Boolean = false, onDone: (String?) -> Unit) {
		val u = uri
		post(object : Job(if (first) -200 else P_PREFETCH) {
			override fun run() {
				val p = pdf
				if (p == null || u == null) { ui { onDone("Only PDF files can be saved") }; return }
				if (!p.hasUnsavedChanges()) { ui { dirty = false; onDone(null) }; return }
				val t0 = SystemClock.elapsedRealtime()
				var err: String? = null
				var how = ""
				var ok = false
				if (p.canBeSavedIncrementally()) {
					try {
						openRw(u).use { fd ->
							p.save(FdStream(fd.fileDescriptor), "incremental")
							try { fd.fileDescriptor.sync() } catch (_: Throwable) { }
						}
						ok = true
						how = "added the changes to the end of the file"
					} catch (t: Throwable) {
						err = t.message ?: t.toString()
						log("quick save failed: $err")
					}
				}
				if (!ok) {
					try {
						fullSave(p, u)
						ok = true
						how = "wrote the whole file again"
					} catch (t: Throwable) {
						err = t.message ?: t.toString()
						log("save failed: $err")
					}
				}
				if (ok) log("saved: " + how + ", " + (SystemClock.elapsedRealtime() - t0) + " ms")
				val e = if (ok) null else err
				ui { if (ok) dirty = false; onDone(e) }
			}
		})
	}

	private fun openRw(u: Uri): ParcelFileDescriptor =
		if (u.scheme == "file") ParcelFileDescriptor.open(File(u.path ?: ""), ParcelFileDescriptor.MODE_READ_WRITE)
		else ctx.contentResolver.openFileDescriptor(u, "rw") ?: throw IOException("Android gave no file to write")

	/** A damaged (repaired) PDF: writes the repaired file back once, so it opens quickly and saves quickly from then on. */
	fun repairSave(onDone: (String?) -> Unit) {
		val u = uri
		post(object : Job(P_PREFETCH_SHARP) {
			override fun run() {
				val p = pdf
				if (p == null || u == null) { ui { onDone("not a PDF") }; return }
				val t0 = SystemClock.elapsedRealtime()
				try {
					fullSave(p, u)
					log("damaged file written again, " + (SystemClock.elapsedRealtime() - t0) + " ms")
					ui { dirty = false; onDone(null) }
				} catch (t: Throwable) {
					log("could not write the repaired file: $t")
					ui { onDone(t.message ?: t.toString()) }
				}
			}
		})
	}

	private fun fullSave(p: PDFDocument, u: Uri) {
		val tmp = File(ctx.cacheDir, "save-" + System.currentTimeMillis() + ".pdf")
		try {
			p.save(tmp.absolutePath, "compress=yes")
			val len = tmp.length()
			var written = false
			if (u.scheme == "content") {
				// Write over the file and cut it to the new length ourselves: some storage apps ignore "truncate",
				// which leaves old bytes at the end and makes the PDF look damaged next time.
				try {
					openRw(u).use { fd ->
						val f = fd.fileDescriptor
						tmp.inputStream().use { inp ->
							val buf = ByteArray(256 * 1024)
							var pos = 0L
							while (true) {
								val n = inp.read(buf)
								if (n <= 0) break
								var off = 0
								while (off < n) { val w = Os.pwrite(f, buf, off, n - off, pos); off += w; pos += w }
							}
						}
						Os.ftruncate(f, len)
						try { f.sync() } catch (_: Throwable) { }
					}
					written = true
				} catch (t: Throwable) { log("direct write failed, trying another way: $t") }
			}
			if (!written) {
				val os = if (u.scheme == "file") FileOutputStream(File(u.path ?: "")) else ctx.contentResolver.openOutputStream(u, "wt")
				(os ?: throw IOException("Android did not allow writing to this file")).use { o ->
					tmp.inputStream().use { it.copyTo(o, 256 * 1024) }
				}
				val now = Files.meta(ctx, u).size
				if (now > len) log("warning: the file is longer than what was written ($now > $len)")
			}
		} finally {
			tmp.delete()
		}
		// The file under the open document was replaced: open it again.
		for (l in loaded.values) free(l)
		loaded.clear()
		try { doc?.destroy() } catch (_: Throwable) { }
		try { pfd?.close() } catch (_: Throwable) { }
		pfd = null
		val d: Document = if (u.scheme == "content") {
			val fd = ctx.contentResolver.openFileDescriptor(u, "r") ?: throw IOException("could not reopen")
			pfd = fd
			Document.openDocument("/proc/self/fd/" + fd.fd)
		} else Document.openDocument(u.path ?: "")
		doc = d
		pdf = (d as? PDFDocument) ?: (Reflect.callOrNull(d, "asPDF") as? PDFDocument)
		try { pdf?.enableJournal() } catch (_: Throwable) { }
		log("reopened after saving")
	}

	/** The open file as a stream MuPDF can read, write, seek and truncate. */
	private class FdStream(private val fd: FileDescriptor) : SeekableInputOutputStream {
		private var pos = 0L

		override fun read(b: ByteArray): Int {
			if (b.isEmpty()) return 0
			val n = Os.pread(fd, b, 0, b.size, pos)
			if (n <= 0) return -1
			pos += n
			return n
		}

		override fun write(b: ByteArray, off: Int, len: Int) {
			var o = off
			var left = len
			while (left > 0) {
				val n = Os.pwrite(fd, b, o, left, pos)
				if (n <= 0) throw IOException("could not write to the file")
				o += n; left -= n; pos += n
			}
		}

		override fun truncate() { Os.ftruncate(fd, pos) }

		override fun seek(offset: Long, whence: Int): Long {
			pos = when (whence) {
				com.artifex.mupdf.fitz.SeekableStream.SEEK_CUR -> pos + offset
				com.artifex.mupdf.fitz.SeekableStream.SEEK_END -> Os.fstat(fd).st_size + offset
				else -> offset
			}
			return pos
		}

		override fun position(): Long = pos
	}

	/* ---------- close ---------- */

	private inner class QuitJob : Job(-100) {
		override fun run() {
			for (l in loaded.values) free(l)
			loaded.clear()
			try { doc?.destroy() } catch (_: Throwable) { }
			doc = null
			pdf = null
			try { pfd?.close() } catch (_: Throwable) { }
			pfd = null
		}
	}

	fun close() {
		if (closed) return
		queue.add(QuitJob())
		closed = true
	}
}
