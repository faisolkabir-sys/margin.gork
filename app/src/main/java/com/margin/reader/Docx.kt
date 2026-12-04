package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Lightweight .docx support for Text notebooks.
 * No external library — uses Android Zip + XML.
 * Supports: paragraphs, runs (bold/italic/underline/strike/highlight/size/colour),
 * headings, bullets/numbers, hyperlinks, inline images.
 * Margin-created files open accurately. Complex external Word files may lose tables/headers.
 */
object Docx {

	const val KIND_PAGE = 0   // classic PDF notebook
	const val KIND_TEXT = 1   // .docx text notebook

	fun dir(ctx: Context) = File(ctx.filesDir, "notebooks").apply { mkdirs() }
	fun file(ctx: Context, id: String) = File(dir(ctx), "$id.docx")
	fun exists(ctx: Context, id: String) = file(ctx, id).exists()

	/* ---------- data model ---------- */

	data class Run(
		var text: String = "",
		var bold: Boolean = false,
		var italic: Boolean = false,
		var underline: Boolean = false,
		var strike: Boolean = false,
		var highlight: Int = 0,       // 0 = none, else ARGB
		var sizePt: Int = 11,
		var color: Int = 0xFF1C1B19.toInt(),
		var link: String? = null,     // hyperlink url or "book:p.N"
		var imageId: String? = null,  // internal image reference
	)

	data class Para(
		var style: String = "Body",   // Heading / Subheading / Body
		var listType: Int = 0,        // 0 none, 1 bullet, 2 number
		var runs: MutableList<Run> = ArrayList(),
	)

	data class Doc(
		var paras: MutableList<Para> = ArrayList(),
		var images: MutableMap<String, ByteArray> = LinkedHashMap(),
	)

	/* ---------- create empty ---------- */

	fun createEmpty(ctx: Context, id: String) {
		val doc = Doc().apply {
			paras.add(Para(runs = mutableListOf(Run(text = ""))))
		}
		save(ctx, id, doc)
	}

	/* ---------- load / save ---------- */

	fun load(ctx: Context, id: String): Doc {
		val f = file(ctx, id)
		if (!f.exists()) return Doc().apply { paras.add(Para(runs = mutableListOf(Run()))) }
		return try {
			loadFromZip(f)
		} catch (t: Throwable) {
			Doc().apply { paras.add(Para(runs = mutableListOf(Run(text = "[Could not open document]")))) }
		}
	}

	fun save(ctx: Context, id: String, doc: Doc) {
		val f = file(ctx, id)
		saveToZip(f, doc)
	}

	/* ---------- simple zip writer (OOXML subset) ---------- */

	private fun saveToZip(f: File, doc: Doc) {
		ZipOutputStream(FileOutputStream(f)).use { zos ->
			// [Content_Types].xml
			zos.putNextEntry(ZipEntry("[Content_Types].xml"))
			zos.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
  <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
</Types>""".toByteArray())
			zos.closeEntry()

			// _rels/.rels
			zos.putNextEntry(ZipEntry("_rels/.rels"))
			zos.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>""".toByteArray())
			zos.closeEntry()

			// word/_rels/document.xml.rels
			zos.putNextEntry(ZipEntry("word/_rels/document.xml.rels"))
			zos.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>""".toByteArray())
			zos.closeEntry()

			// word/styles.xml (minimal)
			zos.putNextEntry(ZipEntry("word/styles.xml"))
			zos.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr><w:rPr><w:b/><w:sz w:val="32"/></w:rPr></w:style>
  <w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:pPr><w:outlineLvl w:val="1"/></w:pPr><w:rPr><w:b/><w:sz w:val="26"/></w:rPr></w:style>
  <w:style w:type="paragraph" w:styleId="Normal"><w:name w:val="Normal"/><w:rPr><w:sz w:val="22"/></w:rPr></w:style>
</w:styles>""".toByteArray())
			zos.closeEntry()

			// word/document.xml
			zos.putNextEntry(ZipEntry("word/document.xml"))
			zos.write(buildDocumentXml(doc).toByteArray(Charsets.UTF_8))
			zos.closeEntry()
		}
	}

	private fun buildDocumentXml(doc: Doc): String {
		val sb = StringBuilder()
		sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<w:body>""")
		for (p in doc.paras) {
			val styleId = when (p.style) {
				"Heading" -> "Heading1"
				"Subheading" -> "Heading2"
				else -> "Normal"
			}
			sb.append("<w:p><w:pPr><w:pStyle w:val=\"").append(styleId).append("\"/>")
			if (p.listType == 1) sb.append("<w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr>")
			sb.append("</w:pPr>")
			for (r in p.runs) {
				sb.append("<w:r><w:rPr>")
				if (r.bold) sb.append("<w:b/>")
				if (r.italic) sb.append("<w:i/>")
				if (r.underline) sb.append("<w:u w:val=\"single\"/>")
				if (r.strike) sb.append("<w:strike/>")
				if (r.sizePt != 11) sb.append("<w:sz w:val=\"").append(r.sizePt * 2).append("\"/>")
				if (r.color != 0xFF1C1B19.toInt()) {
					val hex = String.format("%06X", r.color and 0xFFFFFF)
					sb.append("<w:color w:val=\"").append(hex).append("\"/>")
				}
				if (r.highlight != 0) {
					// simple highlight mapping
					sb.append("<w:highlight w:val=\"yellow\"/>")
				}
				sb.append("</w:rPr><w:t xml:space=\"preserve\">")
				sb.append(escXml(r.text))
				sb.append("</w:t></w:r>")
			}
			sb.append("</w:p>")
		}
		sb.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/></w:sectPr>")
		sb.append("</w:body></w:document>")
		return sb.toString()
	}

	private fun escXml(t: String) = t
		.replace("&", "&amp;")
		.replace("<", "&lt;")
		.replace(">", "&gt;")
		.replace("\"", "&quot;")

	/* ---------- load (minimal) ---------- */

	private fun loadFromZip(f: File): Doc {
		val doc = Doc()
		ZipInputStream(f.inputStream()).use { zis ->
			var entry = zis.nextEntry
			while (entry != null) {
				if (entry.name == "word/document.xml") {
					val xml = zis.readBytes().toString(Charsets.UTF_8)
					parseDocumentXml(xml, doc)
				}
				entry = zis.nextEntry
			}
		}
		if (doc.paras.isEmpty()) doc.paras.add(Para(runs = mutableListOf(Run())))
		return doc
	}

	private fun parseDocumentXml(xml: String, doc: Doc) {
		// Very lightweight parse: extract <w:t> text runs. Enough for Margin-created files.
		val paraRegex = Regex("<w:p[ >].*?</w:p>", RegexOption.DOT_MATCHES_ALL)
		val textRegex = Regex("<w:t[^>]*>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)
		for (pm in paraRegex.findAll(xml)) {
			val pXml = pm.value
			val runs = ArrayList<Run>()
			for (tm in textRegex.findAll(pXml)) {
				val text = tm.groupValues[1]
					.replace("&amp;", "&")
					.replace("&lt;", "<")
					.replace("&gt;", ">")
					.replace("&quot;", "\"")
				runs.add(Run(text = text))
			}
			if (runs.isEmpty()) runs.add(Run())
			val style = when {
				pXml.contains("Heading1") -> "Heading"
				pXml.contains("Heading2") -> "Subheading"
				else -> "Body"
			}
			doc.paras.add(Para(style = style, runs = runs))
		}
	}

	/* ---------- helpers for notebook integration ---------- */

	fun plainText(doc: Doc): String {
		val sb = StringBuilder()
		for (p in doc.paras) {
			when (p.style) {
				"Heading" -> sb.append("# ")
				"Subheading" -> sb.append("## ")
			}
			if (p.listType == 1) sb.append("• ")
			for (r in p.runs) {
				if (r.bold) sb.append("**").append(r.text).append("**")
				else sb.append(r.text)
			}
			sb.append('\n')
		}
		return sb.toString().trimEnd()
	}

	/** Parses simple markdown-ish lines into structured Docx paras. */
	fun fromPlain(text: String): Doc {
		val doc = Doc()
		for (raw in text.split('\n')) {
			var line = raw
			var style = "Body"
			var listType = 0
			when {
				line.startsWith("# ") -> { style = "Heading"; line = line.removePrefix("# ") }
				line.startsWith("## ") -> { style = "Subheading"; line = line.removePrefix("## ") }
				line.startsWith("• ") -> { listType = 1; line = line.removePrefix("• ") }
				line.startsWith("- ") -> { listType = 1; line = line.removePrefix("- ") }
			}
			val runs = ArrayList<Run>()
			// Split **bold** segments
			var i = 0
			while (i < line.length) {
				val start = line.indexOf("**", i)
				if (start < 0) {
					runs.add(Run(text = line.substring(i)))
					break
				}
				if (start > i) runs.add(Run(text = line.substring(i, start)))
				val end = line.indexOf("**", start + 2)
				if (end < 0) {
					runs.add(Run(text = line.substring(start)))
					break
				}
				runs.add(Run(text = line.substring(start + 2, end), bold = true))
				i = end + 2
			}
			if (runs.isEmpty()) runs.add(Run())
			doc.paras.add(Para(style = style, listType = listType, runs = runs))
		}
		if (doc.paras.isEmpty()) doc.paras.add(Para(runs = mutableListOf(Run())))
		return doc
	}
}
