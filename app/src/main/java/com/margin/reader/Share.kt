package com.margin.reader

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream

/** Hands files from Margin's cache (screenshots, exports) to other apps. */
class ShareProvider : ContentProvider() {
	companion object {
		fun dir(ctx: Context) = File(ctx.cacheDir, "share").apply { mkdirs() }
		fun uriFor(ctx: Context, f: File): Uri = Uri.parse("content://" + ctx.packageName + ".share/" + Uri.encode(f.name))
	}

	private fun fileOf(uri: Uri): File {
		val name = uri.lastPathSegment ?: throw IllegalArgumentException("no file")
		val f = File(dir(context!!), name)
		if (f.parentFile != dir(context!!)) throw SecurityException("bad path")
		return f
	}

	override fun onCreate() = true

	override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
		val f = fileOf(uri)
		val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
		c.addRow(arrayOf<Any>(f.name, f.length()))
		return c
	}

	override fun getType(uri: Uri): String = when (uri.lastPathSegment?.substringAfterLast('.')?.lowercase()) {
		"png" -> "image/png"
		"jpg", "jpeg" -> "image/jpeg"
		"pdf" -> "application/pdf"
		"md", "txt" -> "text/plain"
		else -> "application/octet-stream"
	}

	override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
		val f = fileOf(uri)
		// The camera app writes its photo into a "camera-…" file; everything else is read-only.
		if (mode.contains('w') && f.name.startsWith("camera-"))
			return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
		return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
	}

	override fun insert(uri: Uri, values: ContentValues?): Uri? = null
	override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
	override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** Saving, sharing and copying pictures (Screenshot and Capture). */
object Images {
	const val REQ_STORAGE = 31

	private fun stamp() = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())

	fun toCache(ctx: Context, bm: Bitmap): File {
		val dir = ShareProvider.dir(ctx)
		dir.listFiles()?.filter { it.name.startsWith("margin-") && it.name.endsWith(".png") }?.sortedBy { it.lastModified() }?.dropLast(4)?.forEach { it.delete() }
		val f = File(dir, "margin-" + stamp() + ".png")
		FileOutputStream(f).use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
		return f
	}

	fun share(a: Activity, bm: Bitmap) {
		val u = ShareProvider.uriFor(a, toCache(a, bm))
		val i = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, u)
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		i.clipData = ClipData.newRawUri("", u)
		try { a.startActivity(Intent.createChooser(i, "Share picture")) } catch (_: Throwable) { Toast.makeText(a, "No app to share with", Toast.LENGTH_SHORT).show() }
	}

	fun copy(a: Activity, bm: Bitmap) {
		val u = ShareProvider.uriFor(a, toCache(a, bm))
		val cm = a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
		cm.setPrimaryClip(ClipData.newUri(a.contentResolver, "Margin picture", u))
		Toast.makeText(a, "Picture copied", Toast.LENGTH_SHORT).show()
	}

	/** Saves to Pictures/Margin. Returns false if Android first needs storage permission (older Android). */
	fun saveToGallery(a: Activity, bm: Bitmap): Boolean {
		val name = "Margin " + stamp() + ".png"
		try {
			if (Build.VERSION.SDK_INT >= 29) {
				val v = ContentValues().apply {
					put(MediaStore.Images.Media.DISPLAY_NAME, name)
					put(MediaStore.Images.Media.MIME_TYPE, "image/png")
					put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Margin")
				}
				val u = a.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("no gallery")
				a.contentResolver.openOutputStream(u).use { os -> bm.compress(Bitmap.CompressFormat.PNG, 100, os!!) }
			} else {
				if (a.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
					a.requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
					return false
				}
				@Suppress("DEPRECATION")
				val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Margin").apply { mkdirs() }
				val f = File(dir, name)
				FileOutputStream(f).use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
				MediaScannerConnection.scanFile(a, arrayOf(f.absolutePath), arrayOf("image/png"), null)
			}
			Toast.makeText(a, "Saved to Pictures/Margin", Toast.LENGTH_SHORT).show()
		} catch (t: Throwable) {
			Toast.makeText(a, "Could not save: " + (t.message ?: t.toString()), Toast.LENGTH_LONG).show()
		}
		return true
	}

	fun shareText(a: Activity, text: String, title: String) {
		val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, title)
		try { a.startActivity(Intent.createChooser(i, "Share notes")) } catch (_: Throwable) { }
	}
}

/**
 * Capture: the screen picture with a frame to choose a part of it. Drag a corner or edge
 * handle to resize, drag inside to move.
 */
class CaptureView(ctx: Context, private val bm: Bitmap) : View(ctx) {
	private val frame = RectF()
	private val dim = Paint().apply { color = 0x99000000.toInt() }
	private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; style = Paint.Style.STROKE; strokeWidth = Ui.dpf(ctx, 2f) }
	private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
	private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
	private var grab = -1 // 0..7 handles, 8 move
	private var lx = 0f
	private var ly = 0f
	private val minSize = Ui.dpf(ctx, 40f)

	override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
		if (frame.isEmpty) frame.set(w * 0.15f, h * 0.25f, w * 0.85f, h * 0.6f)
	}

	private fun handles(): List<Pair<Float, Float>> = listOf(
		Pair(frame.left, frame.top), Pair(frame.centerX(), frame.top), Pair(frame.right, frame.top), Pair(frame.right, frame.centerY()),
		Pair(frame.right, frame.bottom), Pair(frame.centerX(), frame.bottom), Pair(frame.left, frame.bottom), Pair(frame.left, frame.centerY())
	)

	override fun onDraw(c: Canvas) {
		c.drawBitmap(bm, 0f, 0f, null)
		c.drawRect(0f, 0f, width.toFloat(), frame.top, dim)
		c.drawRect(0f, frame.bottom, width.toFloat(), height.toFloat(), dim)
		c.drawRect(0f, frame.top, frame.left, frame.bottom, dim)
		c.drawRect(frame.right, frame.top, width.toFloat(), frame.bottom, dim)
		c.drawRect(frame, line)
		val r = Ui.dpf(context, 7f)
		for ((x, y) in handles()) { c.drawCircle(x, y, r + Ui.dpf(context, 2f), ring); c.drawCircle(x, y, r, knob) }
	}

	override fun onTouchEvent(e: MotionEvent): Boolean {
		when (e.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				grab = -1
				val t = Ui.dpf(context, 30f)
				for ((k, h) in handles().withIndex()) if (Math.hypot((e.x - h.first).toDouble(), (e.y - h.second).toDouble()) < t) { grab = k; break }
				if (grab < 0 && frame.contains(e.x, e.y)) grab = 8
				lx = e.x; ly = e.y
			}
			MotionEvent.ACTION_MOVE -> {
				val dx = e.x - lx; val dy = e.y - ly
				lx = e.x; ly = e.y
				when (grab) {
					8 -> {
						frame.offset(dx, dy)
						if (frame.left < 0) frame.offset(-frame.left, 0f)
						if (frame.top < 0) frame.offset(0f, -frame.top)
						if (frame.right > width) frame.offset(width - frame.right, 0f)
						if (frame.bottom > height) frame.offset(0f, height - frame.bottom)
					}
					0, 6, 7 -> frame.left = (frame.left + dx).coerceIn(0f, frame.right - minSize)
					2, 3, 4 -> frame.right = (frame.right + dx).coerceIn(frame.left + minSize, width.toFloat())
				}
				when (grab) {
					0, 1, 2 -> frame.top = (frame.top + dy).coerceIn(0f, frame.bottom - minSize)
					4, 5, 6 -> frame.bottom = (frame.bottom + dy).coerceIn(frame.top + minSize, height.toFloat())
				}
				invalidate()
			}
		}
		return true
	}

	fun cropped(): Bitmap {
		val l = frame.left.toInt().coerceIn(0, bm.width - 1)
		val t = frame.top.toInt().coerceIn(0, bm.height - 1)
		val w = frame.width().toInt().coerceIn(1, bm.width - l)
		val h = frame.height().toInt().coerceIn(1, bm.height - t)
		return Bitmap.createBitmap(bm, l, t, w, h)
	}
}
