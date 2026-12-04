package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.RectI
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.io.FileOutputStream

/** The Library's helpers: covers, finding PDFs on the tablet, folders and subjects. */
object Shelf {

	/* ---------- covers and the words inside a PDF ---------- */

	/**
	 * Opens the PDF once (in the background) to draw its first page as the cover, if there is
	 * none yet, and to read the title, subject and keywords written inside it.
	 * Returns those words ("" when there are none), or null when the PDF could not be opened.
	 */
	fun prepare(ctx: Context, b: Book, cover: File, width: Int = 300): String? {
		val u = Uri.parse(b.uri)
		var pfd: ParcelFileDescriptor? = null
		var doc: Document? = null
		try {
			doc = if (u.scheme == "content") {
				pfd = ctx.contentResolver.openFileDescriptor(u, "r") ?: return null
				Document.openDocument("/proc/self/fd/" + pfd.fd)
			} else Document.openDocument(u.path ?: return null)
			val d = doc ?: return null
			if (d.needsPassword()) return ""
			val words = listOf(Document.META_INFO_TITLE, "info:Subject", "info:Keywords")
				.mapNotNull { k -> try { d.getMetaData(k) } catch (_: Throwable) { null } }
				.filter { it.isNotBlank() }.joinToString(" ").take(400)
			if (!cover.exists()) {
				val page = d.loadPage(0)
				try {
					val r = page.bounds
					val pw = r.x1 - r.x0
					val ph = r.y1 - r.y0
					if (pw > 0f && ph > 0f) {
						val scale = width / pw
						val h = Math.min(Math.round(ph * scale), width * 2)
						val bm = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
						bm.eraseColor(Color.WHITE)
						val ctm = Matrix(scale, scale)
						val ib = RectI(Rect(r).transform(ctm))
						val dev = AndroidDrawDevice(bm, ib.x0, ib.y0, false)
						try { page.run(dev, ctm, null); dev.close() } finally { dev.destroy() }
						cover.parentFile?.mkdirs()
						FileOutputStream(cover).use { bm.compress(Bitmap.CompressFormat.JPEG, 82, it) }
						bm.recycle()
					}
				} finally { try { page.destroy() } catch (_: Throwable) { } }
			}
			return words
		} catch (_: Throwable) {
			return null
		} catch (_: OutOfMemoryError) {
			return null
		} finally {
			try { doc?.destroy() } catch (_: Throwable) { }
			try { pfd?.close() } catch (_: Throwable) { }
		}
	}

	/* ---------- finding PDFs on the tablet ---------- */

	class Found(val file: File, val folder: String)

	/** Every PDF on the tablet's storage and SD card (walks the folders, then asks Android's media list). */
	fun scan(ctx: Context): List<Found> {
		val roots = LinkedHashMap<String, String>() // path → label
		try { roots[Environment.getExternalStorageDirectory().absolutePath] = "" } catch (_: Throwable) { }
		try {
			for (d in ctx.getExternalFilesDirs(null)) {
				val p = d?.absolutePath ?: continue
				val root = p.substringBefore("/Android/")
				if (root.isNotEmpty() && root !in roots) roots[root] = "SD card"
			}
		} catch (_: Throwable) { }
		val out = LinkedHashMap<String, Found>()
		for ((root, label) in roots) walk(File(root), File(root), label, 0, out)
		// Android's media list finds files in places the walk skipped.
		try {
			val cols = arrayOf(MediaStore.Files.FileColumns.DATA)
			val sel = MediaStore.Files.FileColumns.MIME_TYPE + "=? OR " + MediaStore.Files.FileColumns.DATA + " LIKE ?"
			ctx.contentResolver.query(MediaStore.Files.getContentUri("external"), cols, sel, arrayOf("application/pdf", "%.pdf"), null)?.use { c ->
				while (c.moveToNext() && out.size < 5000) {
					val p = c.getString(0) ?: continue
					if (p in out) continue
					val f = File(p)
					if (!f.isFile || f.length() <= 0) continue
					val root = roots.keys.firstOrNull { p.startsWith("$it/") }
					out[p] = Found(f, if (root != null) label(File(root), f.parentFile, roots[root] ?: "") else (f.parentFile?.name ?: ""))
				}
			}
		} catch (_: Throwable) { }
		return out.values.toList()
	}

	private fun walk(root: File, dir: File, label: String, depth: Int, out: MutableMap<String, Found>) {
		if (depth > 8 || out.size >= 5000) return
		val kids = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
		for (f in kids) {
			val n = f.name
			if (n.startsWith(".")) continue
			if (f.isDirectory) {
				if (depth == 0 && n == "Android") continue // app data and caches
				walk(root, f, label, depth + 1, out)
			} else if (n.endsWith(".pdf", true) && f.length() > 0) {
				out[f.absolutePath] = Found(f, label(root, dir, label))
			}
		}
	}

	private fun label(root: File, dir: File?, prefix: String): String {
		val rel = dir?.absolutePath?.removePrefix(root.absolutePath)?.trim('/') ?: ""
		return when {
			prefix.isEmpty() -> rel.ifEmpty { "Main storage" }
			rel.isEmpty() -> prefix
			else -> "$prefix/$rel"
		}
	}

	/** The folder a book is in, also for PDFs opened with Open PDF when Android tells it. */
	fun folderOf(b: Book): String {
		if (b.folder.isNotEmpty()) return b.folder
		val u = Uri.parse(b.uri)
		if (u.scheme == "file") return File(u.path ?: "").parentFile?.name ?: ""
		val id = try { DocumentsContract.getDocumentId(u) } catch (_: Throwable) { return "" }
		if (id.startsWith("raw:")) {
			val p = File(id.removePrefix("raw:")).parent ?: return ""
			val root = try { Environment.getExternalStorageDirectory().absolutePath } catch (_: Throwable) { "" }
			return p.removePrefix(root).trim('/').ifEmpty { "Main storage" }
		}
		val i = id.indexOf(':')
		if (i < 0) return if (u.authority?.contains("downloads") == true) "Download" else ""
		val rel = id.substring(i + 1)
		val dir = rel.substringBeforeLast('/', "")
		return when {
			dir.isNotEmpty() -> dir
			id.startsWith("primary:") -> "Main storage"
			else -> ""
		}
	}

	/* ---------- subjects ---------- */

	const val OTHER = "Other"
	const val EXAM = "Exam prep"

	/** Margin's own subjects and the words that find them (a word matches the start of a word in the name). */
	val BUILTIN: List<Pair<String, List<String>>> = listOf(
		"Surgery" to listOf("surg", "operative", "bailey", "sabiston", "schwartz", "laparosc", "hernia", "colon", "rectum", "anus", "colorectal", "breast", "thyroid", "trauma", "wound", "appendic", "vascular", "urolog", "neurosurg", "plastic", "burn", "hepatobiliary", "pancrea", "oesophag", "esophag", "anaesth", "anesth", "das"),
		"Orthopedics" to listOf("ortho", "fracture", "spine", "joint", "bone", "maheshwari", "apley", "campbell", "rockwood", "arthro"),
		"Medicine" to listOf("medicine", "harrison", "davidson", "kumar", "clinical", "cardio", "nephro", "gastro", "pulmon", "respirat", "endocrin", "diabet", "neurolog", "rheumat", "haemat", "hemat", "infectious", "internal", "hutchison", "macleod", "oxford handbook"),
		"Pathology" to listOf("patho", "robbins", "histopath", "cytolog", "haematolog", "hematolog"),
		"Anatomy" to listOf("anatomy", "anatomical", "gray", "snell", "netter", "chaurasia", "embryo", "histolog", "neuroanat", "dissect"),
		"Physiology" to listOf("physiol", "guyton", "ganong", "sembulingam"),
		"Biochemistry" to listOf("biochem", "lippincott", "harper", "satyanarayana", "molecular", "genetic"),
		"Pharmacology" to listOf("pharma", "drug", "katzung", "tripathi", "goodman", "rang", "therapeut"),
		"Microbiology" to listOf("micro", "bacter", "virolog", "parasit", "mycolog", "immunol", "ananthanarayan", "jawetz"),
		"Pediatrics" to listOf("pediat", "paediat", "nelson", "ghai", "neonat", "child"),
		"Obstetrics & Gynecology" to listOf("obstet", "gyn", "gynae", "gynec", "dutta", "williams", "pregnan", "obs", "midwif"),
		"Radiology" to listOf("radiol", "imaging", "xray", "x-ray", "ultrasound", "ct", "mri", "sonograph"),
		"Ophthalmology" to listOf("ophthal", "eye", "khurana", "kanski", "parsons", "retina"),
		"ENT" to listOf("ent", "otolaryng", "dhingra", "ear", "nose", "throat", "rhinolog"),
		"Psychiatry" to listOf("psychiat", "psycholog", "mental", "kaplan"),
		"Dermatology" to listOf("dermat", "skin", "venereo", "leprosy"),
		"Forensic & Community" to listOf("forensic", "toxicolog", "community", "preventive", "public health", "park", "epidemiol", "biostat"),
	)

	private val EXAM_WORDS = listOf("mcq", "mcqs", "question", "questions", "recall", "review", "fcps", "mrcs", "mrcp", "usmle", "plab", "neet", "residency", "pretest", "high yield", "high-yield", "board", "exam", "viva", "osce", "notes", "mbbs", "prof", "bcs")

	private fun words(s: String): List<String> = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

	private fun hits(ws: List<String>, joined: String, keys: List<String>): Int {
		var n = 0
		for (k0 in keys) {
			val k = k0.lowercase().trim()
			if (k.isEmpty()) continue
			val hit = when {
				k.contains(' ') || k.contains('-') -> joined.contains(words(k).joinToString(" "))
				k.length <= 3 -> ws.any { it == k }
				else -> ws.any { it.startsWith(k) }
			}
			if (hit) n++
		}
		return n
	}

	/** The subject Margin finds for this name and these words, among the user's subjects and its own. */
	fun classify(text: String, custom: List<Store.Subject>): String {
		val ws = words(text)
		val joined = ws.joinToString(" ")
		var best = OTHER
		var score = 0
		for (s in custom) { val h = hits(ws, joined, s.words); if (h > score) { score = h; best = s.name } }
		if (score > 0) return best // the user's own subjects come first
		for ((name, keys) in BUILTIN) { val h = hits(ws, joined, keys); if (h > score) { score = h; best = name } }
		if (score > 0) return best
		return if (hits(ws, joined, EXAM_WORDS) > 0) EXAM else OTHER
	}

	fun subjectOf(b: Book, custom: List<Store.Subject>): String =
		if (b.subjectManual && b.subject.isNotEmpty()) b.subject else classify(Files.prettyName(b.name) + " " + b.meta, custom)

	/** All subject names in the order the Subjects tab offers them in "Move to…". */
	fun allSubjects(custom: List<Store.Subject>): List<String> =
		(custom.map { it.name } + BUILTIN.map { it.first } + listOf(EXAM, OTHER)).distinct()

	private val STOP = setOf("the", "and", "for", "with", "from", "edition", "edn", "vol", "volume", "part", "book", "pdf", "new", "complete", "guide", "text", "textbook", "manual", "handbook", "short", "essential", "essentials", "principles", "practice", "chapter", "copy", "final", "updated", "version", "full", "free", "download", "telegram")

	/** Words that come up in several "Other" PDFs: ideas for new subjects. */
	fun suggestions(others: List<Book>): List<Pair<String, Int>> {
		val count = HashMap<String, Int>()
		for (b in others) for (w in words(Files.prettyName(b.name) + " " + b.meta).toSet()) {
			if (w.length < 4 || w in STOP || w.all { it.isDigit() }) continue
			count[w] = (count[w] ?: 0) + 1
		}
		return count.filter { it.value >= 2 }.toList().sortedByDescending { it.second }.take(8)
	}
}
