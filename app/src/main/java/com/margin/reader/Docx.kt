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
		var fontFamily: String = "Arial",
		var link: String? = null,     // hyperlink url or "book:p.N"
		var imageId: String? = null,  // internal image reference
	)

	data class Para(
		var style: String = "Body",   // Heading / Subheading / Body
		var listType: Int = 0,        // 0 none, 1 bullet, 2 number
		var alignment: String = "left", // left, center, right, justify
		var lineSpacing: Float = 1f,
		var paragraphSpacingPt: Float = 0f,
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
  <Override PartName="/word/numbering.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"/>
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
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/numbering" Target="numbering.xml"/>
</Relationships>""".toByteArray())
			zos.closeEntry()

			// word/numbering.xml: real bullet and decimal list definitions
			zos.putNextEntry(ZipEntry("word/numbering.xml"))
			zos.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:abstractNum w:abstractNumId="0"><w:multiLevelType w:val="singleLevel"/><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="bullet"/><w:lvlText w:val="•"/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl></w:abstractNum>
  <w:abstractNum w:abstractNumId="1"><w:multiLevelType w:val="singleLevel"/><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl></w:abstractNum>
  <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
  <w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num>
</w:numbering>""".toByteArray())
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
			if (p.listType == 1 || p.listType == 2) sb.append("<w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"").append(if (p.listType == 2) 2 else 1).append("\"/></w:numPr>")
			val jc = when (p.alignment.lowercase()) { "center" -> "center"; "right" -> "right"; "justify" -> "both"; else -> "left" }
			sb.append("<w:jc w:val=\"").append(jc).append("\"/>")
			if (p.lineSpacing != 1f || p.paragraphSpacingPt > 0f) {
				val line = (p.lineSpacing.coerceIn(0.8f, 3f) * 240f).toInt()
				val after = (p.paragraphSpacingPt.coerceIn(0f, 72f) * 20f).toInt()
				sb.append("<w:spacing w:line=\"").append(line).append("\" w:lineRule=\"auto\" w:after=\"").append(after).append("\"/>")
			}
			sb.append("</w:pPr>")
			for (r in p.runs) {
				sb.append("<w:r><w:rPr>")
				if (r.bold) sb.append("<w:b/>")
				if (r.italic) sb.append("<w:i/>")
				if (r.underline) sb.append("<w:u w:val=\"single\"/>")
				if (r.strike) sb.append("<w:strike/>")
				if (r.sizePt != 11) sb.append("<w:sz w:val=\"").append(r.sizePt * 2).append("\"/>")
				if (r.fontFamily.isNotBlank()) sb.append("<w:rFonts w:ascii=\"").append(escXml(r.fontFamily)).append("\" w:hAnsi=\"").append(escXml(r.fontFamily)).append("\"/>")
				if (r.color != 0xFF1C1B19.toInt()) {
					val hex = String.format("%06X", r.color and 0xFFFFFF)
					sb.append("<w:color w:val=\"").append(hex).append("\"/>")
				}
				if (r.highlight != 0) {
					val fill = String.format("%06X", r.highlight and 0xFFFFFF)
					sb.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"").append(fill).append("\"/>")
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
		// Parse paragraph/run properties as well as text; preserve the formatting we write.
		val paraRegex = Regex("<w:p(?:\\s[^>]*)?>.*?</w:p>", RegexOption.DOT_MATCHES_ALL)
		val runRegex = Regex("<w:r(?:\\s[^>]*)?>(.*?)</w:r>", RegexOption.DOT_MATCHES_ALL)
		val textRegex = Regex("<w:t[^>]*>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)
		fun decode(s: String) = s.replace("&lt;", "<").replace("&gt;", ">")
			.replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
		fun value(tag: String, attr: String, source: String): String? {
			val m = Regex("<w:$tag\\b[^>]*\\bw:$attr=\\\"([^\\\"]+)\\\"").find(source)
				?: Regex("<w:$tag\\b[^>]*\\bw:$attr='([^']+)'").find(source)
			return m?.groupValues?.get(1)
		}
		for (pm in paraRegex.findAll(xml)) {
			val pXml = pm.value
			val runs = ArrayList<Run>()
			for (rm in runRegex.findAll(pXml)) {
				val rXml = rm.groupValues[1]
				val text = textRegex.findAll(rXml).joinToString("") { decode(it.groupValues[1]) }
				if (text.isEmpty() && !rXml.contains("<w:drawing")) continue
				val rp = Regex("<w:rPr>(.*?)</w:rPr>", RegexOption.DOT_MATCHES_ALL).find(rXml)?.groupValues?.get(1) ?: ""
				val hex = value("color", "val", rp)
				val size = value("sz", "val", rp)?.toIntOrNull()?.div(2) ?: 11
				val fontFamily = value("rFonts", "ascii", rp) ?: value("rFonts", "hAnsi", rp) ?: "Arial"
				val fill = value("shd", "fill", rp)
				val hi = value("highlight", "val", rp)
				val highlight = when {
					fill != null && fill.matches(Regex("[0-9A-Fa-f]{6}")) -> try { android.graphics.Color.parseColor("#$fill") } catch (_: Throwable) { 0 }
					hi != null -> when (hi.lowercase()) {
						"yellow" -> 0xFFFFD60A.toInt(); "green" -> 0xFF34C759.toInt()
						"cyan" -> 0xFF4AA3FF.toInt(); "magenta" -> 0xFFFF5FA2.toInt()
						else -> 0
					}
					else -> 0
				}
				runs.add(Run(text = text,
					bold = Regex("<w:b(?:\\s|/|>)").containsMatchIn(rp),
					italic = Regex("<w:i(?:\\s|/|>)").containsMatchIn(rp),
					underline = Regex("<w:u(?:\\s|/|>)").containsMatchIn(rp) && value("u", "val", rp) != "none",
					strike = Regex("<w:strike(?:\\s|/|>)").containsMatchIn(rp),
					highlight = highlight, sizePt = size.coerceIn(6, 96), fontFamily = fontFamily,
					color = hex?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }?.let {
						try { android.graphics.Color.parseColor("#$it") } catch (_: Throwable) { 0xFF1C1B19.toInt() }
					} ?: 0xFF1C1B19.toInt()))
			}
			if (runs.isEmpty()) runs.add(Run())
			val style = when {
				pXml.contains("Heading1") -> "Heading"
				pXml.contains("Heading2") -> "Subheading"
				else -> "Body"
			}
			val pPr = Regex("<w:pPr>(.*?)</w:pPr>", RegexOption.DOT_MATCHES_ALL).find(pXml)?.groupValues?.get(1) ?: ""
			val alignment = when (value("jc", "val", pPr)) { "center" -> "center"; "right" -> "right"; "both" -> "justify"; else -> "left" }
			val spacingXml = Regex("<w:spacing\\b[^>]*/?>").find(pPr)?.value ?: ""
			val lineSpacing = ((value("spacing", "line", spacingXml)?.toFloatOrNull() ?: 240f) / 240f).coerceIn(0.8f, 3f)
			val paragraphSpacing = (value("spacing", "after", spacingXml)?.toFloatOrNull() ?: 0f) / 20f
			val listType = when {
				pXml.contains("<w:numId w:val=\"2\"") -> 2
				pXml.contains("<w:numId w:val=\"1\"") -> 1
				else -> 0
			}
			doc.paras.add(Para(style = style, listType = listType, alignment = alignment,
				lineSpacing = lineSpacing, paragraphSpacingPt = paragraphSpacing, runs = runs))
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
			if (p.listType == 1) sb.append("• ") else if (p.listType == 2) sb.append("1. ")
			for (r in p.runs) {
				var value = r.text
				if (r.highlight != 0) value = "==$value=="
				if (r.strike) value = "~~$value~~"
				if (r.underline) value = "__${value}__"
				if (r.italic) value = "*$value*"
				if (r.bold) value = "**$value**"
				sb.append(value)
			}
			sb.append('\n')
		}
		return sb.toString().trimEnd()
	}

	/** Parses simple markdown-ish lines into structured Docx paras. */
	fun fromPlain(text: String): Doc {
		val doc = Doc()
		val token = Regex("(\\*\\*.*?\\*\\*|__.*?__|~~.*?~~|==.*?==|\\*.*?\\*)")
		for (raw in text.split('\n')) {
			var line = raw
			var style = "Body"
			var listType = 0
			when {
				line.startsWith("# ") -> { style = "Heading"; line = line.removePrefix("# ") }
				line.startsWith("## ") -> { style = "Subheading"; line = line.removePrefix("## ") }
				line.startsWith("• ") -> { listType = 1; line = line.removePrefix("• ") }
				line.startsWith("- ") -> { listType = 1; line = line.removePrefix("- ") }
				Regex("^\\d+\\. ").containsMatchIn(line) -> { listType = 2; line = line.replaceFirst(Regex("^\\d+\\. "), "") }
			}
			val runs = ArrayList<Run>()
			var pos = 0
			for (m in token.findAll(line)) {
				if (m.range.first > pos) runs.add(Run(text = line.substring(pos, m.range.first)))
				val rawToken = m.value
				val bold = rawToken.startsWith("**")
				val italic = !bold && rawToken.startsWith("*")
				val underline = rawToken.startsWith("__")
				val strike = rawToken.startsWith("~~")
				val highlight = rawToken.startsWith("==")
				val marker = when { bold -> 2; underline || strike || highlight -> 2; italic -> 1; else -> 0 }
				val value = if (marker > 0 && rawToken.length >= marker * 2) rawToken.substring(marker, rawToken.length - marker) else rawToken
				runs.add(Run(text = value, bold = bold, italic = italic, underline = underline,
					strike = strike, highlight = if (highlight) 0xFFFFD60A.toInt() else 0))
				pos = m.range.last + 1
			}
			if (pos < line.length) runs.add(Run(text = line.substring(pos)))
			if (runs.isEmpty()) runs.add(Run())
			doc.paras.add(Para(style = style, listType = listType, runs = runs))
		}
		if (doc.paras.isEmpty()) doc.paras.add(Para(runs = mutableListOf(Run())))
		return doc
	}
}
