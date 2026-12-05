package com.margin.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.Layout
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.artifex.mupdf.fitz.PDFAnnotation
import com.margin.reader.PageScrollView.Tool

/**
 * Reading screen. Tabs (one engine per open PDF, at most [MAX_OPEN] kept open); a dock with
 * Contents · Highlighter · Pen · Note · More; a side panel with Contents · Notes · Pages · Search;
 * text selection with a dark action bar; notes, callouts, pen, undo. Changes are written into the PDF.
 */
class ReaderActivity : Activity(), PageScrollView.Listener, PageSlider.Listener {

	companion object {
		private const val REQ_SAVE_COPY = 21
		private const val REQ_OPEN = 22
		private const val REQ_EXPORT = 23
		private const val REQ_GALLERY = 24
		private const val REQ_CAMERA = 25
		private const val REQ_ATTACH = 26
		private const val REQ_NOTE_FILE = 27
		private const val REQ_FIND_LINK = 28
		private const val REQ_NB_PDF = 29
		private const val REQ_NB_PNG = 30
		private const val REQ_NB_TEXT = 32
		private const val MAX_OPEN = 4
		private const val MAX_TABS = 12
		private const val AUTOSAVE_LIMIT = 80L * 1024 * 1024
		private const val P_CONTENTS = 0
		private const val P_NOTES = 1
		private const val P_PAGES = 2
		private const val P_SEARCH = 3
	}

	/** One tab. */
	private inner class Doc(val uri: Uri) {
		var book: Book? = Store.findByUri(this@ReaderActivity, uri.toString())
		var engine: PdfEngine? = null
		var opened = false
		var error: String? = null
		var parked: PageScrollView.Parked? = null
		var noteCounts = IntArray(0)
		/** Colour of the first note on each page (slider marks). */
		var noteColours = IntArray(0)
		var totalNotes = -1
		var backgroundStarted = false
		var outline: List<PdfEngine.OItem>? = null
		val hits = ArrayList<PdfEngine.Hit>()
		var query = ""
		var token: PdfEngine.SearchToken? = null
		var notes: ArrayList<PdfEngine.NoteItem>? = null
		var notesDone = false
		var notesToken: PdfEngine.SearchToken? = null
		/** Outline entries opened in the Contents panel (by index). */
		val open = HashSet<Int>()
		var openSet = false
		val pageThumbs = object : android.util.LruCache<Int, Bitmap>(10 * 1024 * 1024) {
			override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
		}
		var saving = false
		/** A change came while a save was running: save again when it ends. */
		var saveAgain = false
		var savedOnce = false
		var saveProblemShown = false
		var lastUsed = 0L
		val autosave = Runnable { saveDoc(this) }
		val title: String get() = Files.prettyName(book?.name ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "PDF"))
		val unsaved: Boolean get() = engine?.dirty == true || saving
		val layout: Int get() = book?.layout?.takeIf { it >= 0 } ?: Store.defaultLayout(this@ReaderActivity)
	}

	/** What the text designer is writing. */
	private sealed class EditTarget {
		class HighlightNote(val page: Int, val quads: List<FloatArray>, val colour: Int, val type: Int) : EditTarget()
		class Existing(val page: Int, val an: PdfEngine.Annot) : EditTarget()
		class NewNote(val page: Int, val x: Float, val y: Float, val colour: Int) : EditTarget()
		class NewObj(val page: Int, val o: Obj) : EditTarget()
		class Reply(val page: Int, val parentId: Int) : EditTarget()
	}

	private val NOTE_ICONS = arrayOf("Note", "Comment", "Key", "Help", "Paragraph", "Insert")
	private val NOTE_ICON_RES = intArrayOf(R.drawable.ic_note, R.drawable.ic_n_comment, R.drawable.ic_n_key, R.drawable.ic_n_help, R.drawable.ic_n_para, R.drawable.ic_n_insert)
	private fun iconRes(name: String) = NOTE_ICON_RES[maxOf(0, NOTE_ICONS.indexOf(name))]
	/** Text colours always in the palette: black, grey, (the four colours), red, blue, green, purple. */
	private val TEXT_COLOURS = intArrayOf(Art.INK, 0xFF5B5953.toInt(), 0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF2E9E5B.toInt(), 0xFF7C3AED.toInt())
	private val PT_SIZES = intArrayOf(6, 8, 9, 10, 11, 12, 14, 16, 18, 20, 24, 28, 36, 48, 72)
	private val STAMPS = listOf(
		Pair("IMPORTANT", 0xFFD7263D.toInt()), Pair("REVISE", 0xFFE07B39.toInt()), Pair("✓ DONE", 0xFF2E9E5B.toInt()),
		Pair("?", 0xFF1E5EFF.toInt()), Pair("★", 0xFFE0A800.toInt())
	)

	private val docs = ArrayList<Doc>()
	private var cur: Doc? = null
	private val main = Handler(Looper.getMainLooper())
	private var colours = Store.PRESETS[0].colours

	private lateinit var root: FrameLayout
	private lateinit var pages: PageScrollView
	/** The book's pages (pages is this, or the notebook's pages while the notebook is the active side). */
	private lateinit var mainPages: PageScrollView
	private lateinit var topWrap: LinearLayout
	private lateinit var bottomBar: LinearLayout
	private lateinit var titleView: TextView
	private lateinit var subView: TextView
	private lateinit var tabRow: LinearLayout
	private lateinit var tabScroll: HorizontalScrollView
	private lateinit var slider: PageSlider
	private lateinit var toolStrip: LinearLayout
	private lateinit var dock: LinearLayout
	private var dockTiles: List<Pair<String, LinearLayout>> = emptyList()
	private var dockIds: List<String> = emptyList()
	private lateinit var loading: LinearLayout
	private lateinit var loadingText: TextView
	private lateinit var loadingButton: TextView
	private lateinit var panel: LinearLayout
	private lateinit var panelBody: FrameLayout
	private lateinit var panelTabs: List<TextView>
	private lateinit var selBar: LinearLayout
	private lateinit var noteCard: LinearLayout
	private lateinit var editor: LinearLayout
	private lateinit var editorText: RichEdit
	private lateinit var undoBar: LinearLayout
	private lateinit var undoText: TextView
	private lateinit var undoAction: TextView

	private var barsShown = true
	private var panelTab = P_CONTENTS
	private var lastSideTab = P_CONTENTS
	private var searchBox: EditText? = null
	private var searchStatus: TextView? = null
	private var hitsAdapter: BaseAdapter? = null
	private var notesFilter = 0
	private var tagList: List<Store.Tag> = emptyList()
	private var notesAdapter: BaseAdapter? = null
	private var notesStatus: TextView? = null

	private var tool = Tool.NONE
	private var underlineMode = false
	private var editTarget: EditTarget? = null
	private var emptyPress: Triple<Int, Float, Float>? = null
	private var pendingImage: Bitmap? = null
	private var overlay: View? = null
	private val hideUndo = Runnable { undoBar.visibility = View.GONE }

	/* ---------- editor state (the text designer) ---------- */
	private lateinit var editorTitle: TextView
	private lateinit var editorTools: LinearLayout
	private lateinit var editorExtra: LinearLayout
	private lateinit var editorPics: LinearLayout
	private var edStyle = TextStyle()
	private var edIcon = "Note"
	private var edDesign = 0
	private var edSolid = false
	private val edNewPics = ArrayList<Bitmap>()
	private val edOldPics = ArrayList<Bitmap?>()
	private val edRemoved = HashSet<Int>()
	private var lastCapture: Bitmap? = null
	private var pendingPicture: ((Bitmap) -> Unit)? = null
	private var pendingAttach: Triple<Int, Float, Float>? = null
	private var cameraFile: java.io.File? = null
	private var cardKey = ""
	private var edCat = ""
	private var edNoteSize = 20
	private var edNoteColour = 0
	private var edLink: NoteLink? = null
	private var edLinkChanged = false
	private val edNewFiles = ArrayList<Pair<Uri, String>>()
	private val edOldFiles = ArrayList<String>()
	private val edRemovedFiles = HashSet<Int>()
	private var edShowMore = false
	private lateinit var editorLinks: LinearLayout
	private lateinit var editorButtons: LinearLayout
	/* The callout / text box being written on the page itself. */
	private lateinit var inlineText: RichEdit
	private var inline: Pair<Int, Obj>? = null
	private var inlineK = 1f
	private var inlineExisting = 0
	private var inlineMaxW = 200f
	private var keyboard = 0
	private var placeKind = ""
	/** Points → pixels in the note editor and the note card. */
	private val panelK: Float get() = Ui.dpf(this, 1f) * 1.4f

	/* ---------- start ---------- */

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		colours = Store.colours(this)
		buildUi()
		val active = Store.activeTab(this)
		for (u in Store.tabs(this)) docs.add(Doc(Uri.parse(u)))
		val incoming = intent?.data
		when {
			incoming != null -> openTab(incoming)
			docs.isNotEmpty() -> activate(docs.firstOrNull { it.uri.toString() == active } ?: docs[0])
			else -> { finish(); return }
		}
		if (Store.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		// The keyboard makes the screen shorter (panels, search and the editor stay above it), but the pages keep
		// their full height (see the layout listener), so they are not laid out and drawn again while typing.
		window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
	}

	override fun onNewIntent(i: Intent?) {
		super.onNewIntent(i)
		i?.data?.let { openTab(it) }
	}

	override fun onResume() {
		super.onResume()
		// Colours may have been changed in Settings.
		val c = Store.colours(this)
		if (!c.contentEquals(colours)) {
			colours = c
			if (tool != Tool.NONE) setTool(tool, keep = true)
			selBar.tag = null
			updateSelBar()
		}
		// The bottom bar may have been arranged in Settings.
		if (Store.mainBar(this) != dockIds) buildDock()
		if (Store.sliderVertical(this) != slider.vertical) placeSlider()
		val cm = Store.calloutView(this)
		if (cm != pages.calloutMode) applyCalloutMode()
	}

	/* ---------- building the screen ---------- */

	private fun buildUi() {
		val c = this
		root = FrameLayout(c).apply { fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }

		pages = PageScrollView(c)
		mainPages = pages
		pages.listener = Router(pages)
		pages.onTouchStart = { focusPane(false) }
		root.addView(pages, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		pages.onFrame = { if (inline != null && pages === mainPages) layoutInline() }
		buildNotebookPane()

		// Text written straight onto the page (callouts, text boxes, typewriter text).
		inlineText = RichEdit(c).apply {
			background = null
			gravity = Gravity.TOP or Gravity.START
			setLineSpacing(0f, 1.15f)
			includeFontPadding = false
			inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
			visibility = View.GONE
			// Sit above the notebook pane (elevation 2) so typed text is never hidden by it
			elevation = Ui.dpf(c, 8f)
			onSel = { if (editor.visibility == View.VISIBLE) toolsIfChanged() }
			addTextChangedListener(object : android.text.TextWatcher {
				override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun afterTextChanged(s: android.text.Editable?) { inlineChanged() }
			})
		}
		root.addView(inlineText, FrameLayout.LayoutParams(Ui.dp(c, 100f), Ui.dp(c, 30f)))
		root.viewTreeObserver.addOnGlobalLayoutListener {
			val r = android.graphics.Rect()
			root.getWindowVisibleDisplayFrame(r)
			val kb = maxOf(0, root.rootView.height - r.bottom)
			val k = if (kb > root.rootView.height / 6) kb else 0
			val inner = root.height - root.paddingTop - root.paddingBottom
			if (k == 0 && inner > 0) {
				val lp = mainPages.layoutParams
				if (lp.height != inner) { lp.height = inner; mainPages.layoutParams = lp }
			}
			placeNotebookPane()
			if (k != keyboard) { keyboard = k; onKeyboard() }
			if (slider.vertical) sliderMargins()
		}

		// Top: [Library] title + "Page x of n · k notes" (tap: go to page) [Search] [Panel], then tabs.
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			minimumHeight = Ui.dp(c, 54f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { goLibrary() })
		val titles = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f))
			background = Ui.ripple(null, Ui.dpf(c, 8f))
			isClickable = true
			setOnClickListener { goToDialog() }
		}
		titleView = Ui.text(c, "", 16f, Ui.INK, Ui.SANS_MEDIUM).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE }
		subView = Ui.text(c, "", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0); setSingleLine() }
		titles.addView(titleView)
		titles.addView(subView)
		top.addView(titles, Ui.lp(0, Ui.WRAP, 1f))
		top.addView(Ui.icon(c, R.drawable.ic_layout) { layoutSheet() })
		top.addView(Ui.icon(c, R.drawable.ic_search) { togglePanel(P_SEARCH) })
		top.addView(Ui.icon(c, R.drawable.ic_panel) { if (panel.visibility == View.VISIBLE) closePanel() else openPanel(lastSideTab) })

		val tabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.GROUND) }
		tabRow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f), 0) }
		tabScroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(tabRow, ViewGroup.LayoutParams(Ui.WRAP, Ui.MATCH)) }
		tabs.addView(tabScroll, Ui.lp(0, Ui.dp(c, 40f), 1f))
		tabs.addView(Ui.icon(c, R.drawable.ic_plus, Ui.INK, 40f) { v -> plusMenu(v) })

		topWrap = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setBackgroundColor(Ui.PANEL)
			addView(top, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(tabs, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(Ui.line(c))
		}
		root.addView(topWrap, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.TOP))

		// Bottom: slider, the tool strip (when a tool is on), the dock.
		bottomBar = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL) }
		bottomBar.addView(Ui.line(c))
		slider = PageSlider(c)
		slider.listener = this
		bottomBar.addView(slider, Ui.lp(Ui.MATCH, Ui.dp(c, 46f)))
		toolStrip = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE; minimumHeight = Ui.dp(c, 48f) }
		bottomBar.addView(toolStrip, Ui.lp(Ui.MATCH, Ui.WRAP))
		dock = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), Ui.dp(c, 4f)) }
		buildDock()
		bottomBar.addView(dock, Ui.lp(Ui.MATCH, Ui.WRAP))
		root.addView(bottomBar, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM))
		if (Store.sliderVertical(c)) root.post { placeSlider() }

		// Side panel.
		panel = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL); visibility = View.GONE; elevation = Ui.dpf(c, 2f); isClickable = true }
		val ptabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 4f), 0); minimumHeight = Ui.dp(c, 52f) }
		panelTabs = listOf("Contents", "Notes", "Pages", "Search").mapIndexed { i, s -> panelTabView(s) { showPanelTab(i) } }
		for (t in panelTabs) ptabs.addView(t)
		ptabs.addView(View(c), Ui.lp(0, 1, 1f))
		ptabs.addView(Ui.icon(c, R.drawable.ic_close) { closePanel() })
		panel.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(ptabs) }, Ui.lp(Ui.MATCH, Ui.WRAP))
		panel.addView(Ui.line(c))
		panelBody = FrameLayout(c)
		panel.addView(panelBody, Ui.lp(Ui.MATCH, 0, 1f))
		root.addView(panel, Ui.flp(panelWidth(), Ui.MATCH, Gravity.END))

		loadingText = Ui.text(c, "Opening…", 14f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(Ui.dp(c, 24f), Ui.dp(c, 14f), Ui.dp(c, 24f), 0) }
		loadingButton = Ui.button(c, "Close this tab", true) { cur?.let { closeTab(it) } }.apply { visibility = View.GONE }
		loading = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			addView(ProgressBar(c).apply { isIndeterminate = true })
			addView(loadingText)
			addView(loadingButton, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { topMargin = Ui.dp(c, 20f) })
		}
		root.addView(loading, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.CENTER))

		// Dark bar over a selection, and the note card under it.
		selBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 22f))
			setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 6f), 0)
			elevation = Ui.dpf(c, 4f)
			visibility = View.GONE
			isClickable = true
		}
		root.addView(selBar, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 46f)))
		noteCard = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.ripple(Ui.round(Color.WHITE, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 12f))
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			elevation = Ui.dpf(c, 3f)
			visibility = View.GONE
			isClickable = true
			setOnClickListener { val an = pages.selectedAnnot?.second; if (an != null && !an.isAttachment) editSelected() }
		}
		root.addView(noteCard, FrameLayout.LayoutParams(minOf(Ui.dp(c, 340f), (resources.displayMetrics.widthPixels * 0.9f).toInt()), Ui.WRAP))

		// The text designer sits above the keyboard.
		editorText = RichEdit(c).apply {
			onSel = { if (editor.visibility == View.VISIBLE && inline == null) toolsIfChanged() }
			minLines = 2
			maxLines = 7
			gravity = Gravity.TOP
			textSize = 16f
			background = Ui.round(Color.WHITE, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
		}
		editorTitle = Ui.text(c, "Note", 13f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, 0, Ui.dp(c, 6f)) }
		editorTools = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		editorExtra = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		editorPics = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		editorLinks = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		editor = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			elevation = Ui.dpf(c, 6f)
			visibility = View.GONE
			isClickable = true
			addView(editorTitle)
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorTools) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(editorExtra, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(editorText, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorPics); setPadding(0, Ui.dp(c, 8f), 0, 0) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorLinks); setPadding(0, Ui.dp(c, 6f), 0, 0) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			editorButtons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, Ui.dp(c, 10f), 0, 0) }
			editorButtons.addView(Ui.button(c, "Cancel", false) { closeEditor(false) })
			editorButtons.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
			editorButtons.addView(Ui.button(c, "Done", true) { closeEditor(true) })
			addView(editorButtons)
		}
		root.addView(editor, FrameLayout.LayoutParams(minOf(Ui.dp(c, 600f), resources.displayMetrics.widthPixels - Ui.dp(c, 16f)), Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 8f) })

		// "Highlighted · Undo".
		undoText = Ui.text(c, "", 14f, Color.WHITE)
		undoAction = Ui.text(c, "Undo", 14f, 0xFF7FD8CF.toInt(), Ui.SANS_MEDIUM).apply {
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f))
			isClickable = true
		}
		undoBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 22f))
			setPadding(Ui.dp(c, 18f), 0, Ui.dp(c, 8f), 0)
			elevation = Ui.dpf(c, 4f)
			visibility = View.GONE
			addView(undoText)
			addView(undoAction)
		}
		root.addView(undoBar, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 44f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

		setContentView(root)
		window.statusBarColor = Ui.PANEL
	}

	private fun panelTabView(label: String, click: () -> Unit): TextView =
		Ui.text(this, label, 14.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(context, 9f), Ui.dp(context, 14f), Ui.dp(context, 9f), Ui.dp(context, 12f))
			background = Ui.ripple(null, Ui.dpf(context, 8f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun panelWidth() = minOf(Ui.dp(this, 380f), (resources.displayMetrics.widthPixels * 0.92f).toInt())

	/* ---------- tabs ---------- */

	private fun openTab(u: Uri) {
		val existing = docs.firstOrNull { it.uri == u }
		if (existing != null) { activate(existing); return }
		val meta = Files.meta(this, u)
		val key = Files.key(meta)
		val same = docs.firstOrNull { it.book?.key == key }
		if (same != null) { activate(same); return }
		if (docs.size >= MAX_TABS) {
			val old = docs.filter { it !== cur }.minByOrNull { it.lastUsed }
			if (old != null) closeTab(old, switch = false)
		}
		val d = Doc(u)
		val i = cur?.let { docs.indexOf(it) } ?: -1
		if (i >= 0) docs.add(i + 1, d) else docs.add(d)
		activate(d)
	}

	private fun activate(d: Doc) {
		if (d === noteDoc) return
		focusPane(false)
		if (cur === d && d.engine != null) return
		hideSelBar()
		closeEditor(false)
		val old = cur
		if (old != null && old !== d) {
			old.parked?.let { recycle(it) }
			old.parked = pages.park()
			old.token?.stopped = true
			old.notesToken?.stopped = true
			if (old.engine?.dirty == true) saveDoc(old)
		}
		cur = d
		d.lastUsed = System.currentTimeMillis()
		closeExtraEngines()
		val e = d.engine
		if (e == null) startOpen(d)
		else if (d.opened) showDoc(d)
		else showLoading(d)
		renderTabs()
		saveTabs()
		if (panel.visibility == View.VISIBLE) showPanelTab(panelTab)
	}

	private fun closeExtraEngines() {
		val open = docs.filter { it.engine != null && it !== cur }.sortedByDescending { it.lastUsed }
		for (d in open.drop(MAX_OPEN - 1)) shutDoc(d)
	}

	/** Saves (if needed) and closes a tab's engine; the tab itself stays. */
	private fun shutDoc(d: Doc) {
		val e = d.engine ?: return
		main.removeCallbacks(d.autosave)
		d.token?.stopped = true
		d.notesToken?.stopped = true
		if (e.dirty) e.save(true) { }
		e.close()
		d.engine = null
		d.opened = false
		d.backgroundStarted = false
		d.outline = null
		d.notes = null
		d.pageThumbs.evictAll()
		d.parked?.let { recycle(it) }
		d.parked = null
	}

	private fun closeTab(d: Doc, switch: Boolean = true) {
		val i = docs.indexOf(d)
		if (i < 0) return
		focusPane(false)
		d.book?.let { b -> if (d === cur && d.opened) b.page = pages.page; Store.put(this, b) }
		if (d === cur) { pages.clearAll(); cur = null; hideSelBar(); closeEditor(false) }
		shutDoc(d)
		docs.removeAt(i)
		if (docs.isEmpty()) { saveTabs(); goLibrary(); return }
		if (switch && cur == null) activate(docs[minOf(i, docs.size - 1)])
		else { renderTabs(); saveTabs() }
	}

	private fun closeAllTabs() {
		for (d in docs.toList()) closeTab(d, switch = false)
	}

	private var exiting = false
	private var compactNoticeShown = false

	/** Saves everything, waits until the files are written, then closes Margin completely. */
	private fun closeMargin() {
		val d = cur
		if (d != null && d.opened) d.book?.page = pages.page
		for (x in docs) x.book?.let { Store.put(this, it) }
		saveTabs()
		val dirty = docs.filter { it.engine != null && (it.engine?.dirty == true || it.saving) }
		if (dirty.isEmpty()) { exitNow(); return }
		val c = this
		val wait = AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Saving…")
			.setMessage("Margin closes when your notes are written into the PDF" + (if (dirty.size > 1) "s" else "") + ".")
			.setCancelable(false).create()
		wait.show()
		var left = dirty.size
		for (x in dirty) {
			main.removeCallbacks(x.autosave)
			val e = x.engine ?: continue
			e.save(true) { err ->
				if (err != null) e.log("save on close failed: $err")
				left--
				if (left <= 0) { try { wait.dismiss() } catch (_: Throwable) { }; exitNow() }
			}
		}
		// Never stay open forever.
		main.postDelayed({ try { wait.dismiss() } catch (_: Throwable) { }; exitNow() }, 90_000)
	}

	private fun exitNow() {
		if (exiting) return
		exiting = true
		for (x in docs) shutDoc(x)
		// Close the whole app: the Library (under this screen) closes the task.
		startActivity(Intent(this, LibraryActivity::class.java).putExtra(LibraryActivity.EXTRA_EXIT, true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
		finish()
	}

	private fun recycle(p: PageScrollView.Parked) {
		for (b in p.thumbs.values) b.recycle()
		for (b in p.fulls.values) b.recycle()
	}

	private fun saveTabs() = Store.setTabs(this, docs.map { it.uri.toString() }, bookDoc()?.uri?.toString())

	private fun renderTabs() {
		val c = this
		tabRow.removeAllViews()
		for (d in docs) {
			val active = d === cur
			val chip = LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 4f), 0)
				val r = Ui.dpf(c, 10f)
				background = if (active) Ui.round(Ui.PANEL, 0f).apply { cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) } else Ui.ripple(null, r)
				isClickable = true
				setOnClickListener { activate(d) }
				setOnLongClickListener { v -> tabMenu(v, d); true }
			}
			if (d.unsaved) chip.addView(View(c).apply { background = Ui.round(Ui.MARK, Ui.dpf(c, 3f)) },
				LinearLayout.LayoutParams(Ui.dp(c, 6f), Ui.dp(c, 6f)).apply { rightMargin = Ui.dp(c, 6f) })
			chip.addView(Ui.text(c, d.title, 13.5f, if (active) Ui.INK else Ui.MUTED, if (active) Ui.SANS_MEDIUM else Ui.SANS).apply {
				setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 190f)
			})
			chip.addView(ImageView(c).apply {
				setImageResource(R.drawable.ic_close_s)
				imageTintList = ColorStateList.valueOf(if (active) Ui.INK else Ui.MUTED)
				scaleType = ImageView.ScaleType.CENTER
				background = Ui.ripple(null, Ui.dpf(c, 14f))
				setOnClickListener { closeTab(d) }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { leftMargin = Ui.dp(c, 2f) })
			tabRow.addView(chip, LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 36f)).apply { rightMargin = Ui.dp(c, 2f) })
			if (active) chip.post { tabScroll.requestChildRectangleOnScreen(tabRow, android.graphics.Rect(chip.left, 0, chip.right, chip.height), false) }
		}
	}

	private fun tabMenu(anchor: View, d: Doc) {
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Close")
		if (docs.size > 1) m.menu.add(0, 2, 1, "Close other tabs")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> closeTab(d)
				2 -> { activate(d); for (o in docs.filter { it !== d }) closeTab(o, switch = false) }
			}
			true
		}
		m.show()
	}

	private fun plusMenu(anchor: View) {
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Open PDF…")
		m.menu.add(0, 2, 1, "From the Library")
		val recent = Store.recent(this).filter { b -> docs.none { it.uri.toString() == b.uri || it.book?.key == b.key } }.take(6)
		for ((k, b) in recent.withIndex()) m.menu.add(1, 10 + k, 2 + k, Files.prettyName(b.name))
		m.setOnMenuItemClickListener { item ->
			when {
				item.itemId == 1 -> pickPdf()
				item.itemId == 2 -> goLibrary()
				item.itemId >= 10 -> openTab(Uri.parse(recent[item.itemId - 10].uri))
			}
			true
		}
		m.show()
	}

	private fun pickPdf() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		try { startActivityForResult(i, REQ_OPEN) } catch (t: Throwable) { toast("No file picker on this device") }
	}

	/* ---------- opening a tab's PDF ---------- */

	private fun startOpen(d: Doc) {
		val u = d.uri
		Files.keepAccess(this, u)
		val meta = Files.meta(this, u)
		val key = Files.key(meta)
		val b = Store.find(this, key) ?: Store.findByUri(this, u.toString()) ?: Book(key, u.toString(), meta.name, meta.size)
		b.key = key; b.uri = u.toString(); b.name = meta.name; b.size = meta.size
		b.opened = System.currentTimeMillis()
		Store.put(this, b)
		d.book = b
		d.error = null
		val e = PdfEngine(applicationContext)
		d.engine = e
		e.log("file: " + meta.name + ", " + (if (meta.size >= 0) (meta.size / 1024).toString() + " KB" else "size unknown"))
		showLoading(d)
		renderTabs()
		e.open(u) { r -> onOpened(d, e, r, false) }
	}

	private fun onOpened(d: Doc, e: PdfEngine, r: PdfEngine.OpenResult, retry: Boolean) {
		if (d.engine !== e) return
		if (r.needsPassword) {
			Sheets.askPassword(this, retry, { pw -> e.authenticate(pw) { r2 -> onOpened(d, e, r2, true) } }, { closeTab(d) })
			return
		}
		if (!r.ok) {
			d.error = r.error ?: "unknown error"
			if (d === cur) showLoading(d)
			return
		}
		d.opened = true
		val b = d.book ?: return
		b.pages = r.pages
		if (b.page >= r.pages) b.page = 0
		if (notesActive && d === mainCur) focusPane(false)
		val thumb = Store.thumb(this, b.key)
		if (!thumb.exists()) e.saveThumb(thumb, 300)
		if (d === cur) showDoc(d)
		if (r.repaired) autoRepair(d)
	}

	private fun showLoading(d: Doc) {
		pages.clearAll()
		titleView.text = d.title
		loading.visibility = View.VISIBLE
		val err = d.error
		loading.getChildAt(0).visibility = if (err == null) View.VISIBLE else View.GONE
		loadingButton.visibility = if (err == null) View.GONE else View.VISIBLE
		loadingText.text = if (err == null) "Opening…" else
			"Margin can't open this file.\n\n$err\n\nIf it was opened before, Android may no longer allow access to it. Open it again with Open PDF."
		subView.text = if (err == null) "Opening…" else "Could not open"
	}

	private fun showDoc(d: Doc) {
		val e = d.engine ?: return
		val b = d.book ?: return
		titleView.text = d.title
		pages.setPageColour(colourOf(d))
		applyColourToBars()
		slider.count = e.pageCount
		slider.page = b.page
		slider.setMarks(sliderMarks(d))
		slider.setHits(sliderHits(d))
		val parked = d.parked
		d.parked = null
		pages.show(e, b.page, 0f, parked, d.layout, b.crop)
		pages.calloutMode = Store.calloutView(this)
		if (pages.calloutMode == 1 && !compactNoticeShown) {
			compactNoticeShown = true
			toast("Callouts are compact (small flags). Layout → Callouts → Full shows them whole.")
		}
		e.setDrawFilter(pages.calloutMode, emptySet()) { changed -> if (changed && cur === d) pages.redrawAll() }
		if (tool != Tool.NONE) setTool(tool, keep = true)
		loadMarks()
		loading.visibility = if ((parked != null && parked.fulls.isNotEmpty()) || d.backgroundStarted) View.GONE else View.VISIBLE
		loading.getChildAt(0).visibility = View.VISIBLE
		loadingButton.visibility = View.GONE
		loadingText.text = "Opening…"
		updateSub()
	}

	private fun colourOf(d: Doc?) = d?.book?.colour?.takeIf { it >= 0 } ?: Store.defaultColour(this)

	/** A damaged PDF (MuPDF repaired it while opening): write the repaired file back once, quietly. */
	private fun autoRepair(d: Doc) {
		val e = d.engine ?: return
		val size = d.book?.size ?: -1L
		if (!e.isPdf || size < 0 || size > 200L * 1024 * 1024) { if (d === cur) repairedNotice(); return }
		e.repairSave { err ->
			if (err == null) { toast("This PDF was damaged — Margin fixed it"); renderTabs(); if (d === cur) updateSub() }
			else if (d === cur) repairedNotice()
		}
	}

	private fun repairedNotice() {
		AlertDialog.Builder(this, R.style.MarginDialog)
			.setTitle("This PDF was damaged")
			.setMessage("MuPDF repaired it while opening, which is why it was slow. Save a repaired copy? The copy opens quickly next time, and notes save into it quickly.")
			.setPositiveButton("Save copy") { _, _ -> saveCopy() }
			.setNegativeButton("Not now", null)
			.show()
	}

	private fun saveCopy() {
		val name = Files.prettyName(cur?.book?.name ?: "Document") + " (copy).pdf"
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_SAVE_COPY) } catch (t: Throwable) { toast("No app can save files here") }
	}

	private fun exportNotesPdf() {
		val d = cur ?: return
		if (d.noteCounts.none { it > 0 }) { toast("This PDF has no notes yet"); return }
		val name = d.title + " (notes).pdf"
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_EXPORT) } catch (t: Throwable) { toast("No app can save files here") }
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		super.onActivityResult(requestCode, resultCode, data)
		if (resultCode != RESULT_OK) { if (requestCode == REQ_GALLERY || requestCode == REQ_CAMERA) pendingPicture = null; return }
		if (requestCode == REQ_NB_PDF || requestCode == REQ_NB_PNG || requestCode == REQ_NB_TEXT) { data?.data?.let { notebookSaved(requestCode, it) }; return }
		if (requestCode == REQ_CAMERA) {
			val f = cameraFile
			val done = pendingPicture
			pendingPicture = null
			val bm = if (f != null && f.exists()) Art.load(this, Uri.fromFile(f)) else null
			if (bm != null && done != null) done(bm) else toast("No photo was taken")
			return
		}
		val u = data?.data ?: return
		when (requestCode) {
			REQ_FIND_LINK -> {
				val l = pendingLink ?: return
				pendingLink = null
				Files.keepAccess(this, u)
				val meta = Files.meta(this, u)
				val key = Files.key(meta)
				val b = Store.find(this, key) ?: Book(key, u.toString(), meta.name, meta.size)
				b.uri = u.toString(); b.page = l.page
				Store.put(this, b)
				openTab(u)
			}
			REQ_NOTE_FILE -> {
				if (editor.visibility != View.VISIBLE) return
				edNewFiles.add(Pair(u, Files.meta(this, u).name))
				fillEditorAttach()
			}
			REQ_GALLERY -> {
				val done = pendingPicture
				pendingPicture = null
				val bm = Art.load(this, u)
				if (bm != null && done != null) done(bm) else toast("Could not read that picture")
			}
			REQ_ATTACH -> {
				val d = cur ?: return
				val at = pendingAttach ?: return
				pendingAttach = null
				toast("Attaching…")
				d.engine?.addAttachment(at.first, at.second, at.third, u, colourFor("note")) { list, id -> edited(d, at.first, list, "File attached", null, id) }
			}
			REQ_SAVE_COPY -> {
				val e = cur?.engine ?: return
				toast("Saving…")
				e.saveCopy(u) { err -> toast(if (err == null) "Copy saved" else "Could not save: $err") }
			}
			REQ_EXPORT -> {
				val d = cur ?: return
				val e = d.engine ?: return
				val list = d.noteCounts.indices.filter { d.noteCounts[it] > 0 }
				toast("Making the PDF…")
				e.exportPages(list, u) { err -> toast(if (err == null) "Saved: " + list.size + " pages with notes" else "Could not save: $err") }
			}
			REQ_OPEN -> { Files.keepAccess(this, u); openTab(u) }
		}
	}

	override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode == Images.REQ_STORAGE) {
			val bm = pendingImage
			pendingImage = null
			if (bm != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) Images.saveToGallery(this, bm)
			else if (bm != null) toast("Margin needs storage permission to save pictures")
		}
	}

	/* ---------- saving ---------- */

	private fun markDirty(d: Doc) {
		renderTabs()
		updateSub()
		main.removeCallbacks(d.autosave)
		val size = d.book?.size ?: -1L
		if (Store.autoSave(this) && size in 0..AUTOSAVE_LIMIT) main.postDelayed(d.autosave, 2500)
	}

	private fun saveDoc(d: Doc, done: ((String?) -> Unit)? = null) {
		val e = d.engine ?: return
		main.removeCallbacks(d.autosave)
		if (d.saving) { d.saveAgain = true; if (done != null) main.postDelayed({ saveDoc(d, done) }, 600); return }
		if (!e.dirty) { done?.invoke(null); return }
		d.saving = true
		d.saveAgain = false
		if (d === cur) updateSub()
		e.save { err ->
			d.saving = false
			if (err != null && !d.saveProblemShown) { d.saveProblemShown = true; saveProblem(d, err) }
			renderTabs()
			if (d === cur) updateSub()
			if (err == null) d.savedOnce = true
			if (d === cur) updateSub()
			done?.invoke(err)
			// Changes made while this save ran are saved right after it.
			if (err == null && (d.saveAgain || e.dirty) && d.engine === e) { d.saveAgain = false; main.postDelayed(d.autosave, 800) }
		}
	}

	private fun saveProblem(d: Doc, err: String) {
		AlertDialog.Builder(this, R.style.MarginDialog)
			.setTitle("Can't save into “" + d.title + "”")
			.setMessage("Android didn't let Margin write to this file ($err).\n\nIf you opened it with an older version of Margin, open it again with Open PDF (that gives permission to save). Or save your notes in a copy.")
			.setPositiveButton("Save a copy") { _, _ -> if (d === cur) saveCopy() }
			.setNegativeButton("Later", null)
			.show()
	}

	/* ---------- PageScrollView.Listener ---------- */

	/** Passes on what a page view reports, only while it is the active one (the book or the notebook). */
	private inner class Router(val v: PageScrollView) : PageScrollView.Listener {
		private val on: Boolean get() = pages === v
		override fun onPageChanged(page: Int) { if (on) this@ReaderActivity.onPageChanged(page) else if (v === notePages) noteNb?.page = page }
		override fun onTap() { if (on) this@ReaderActivity.onTap() }
		override fun onPageTap(page: Int, x: Float, y: Float) {
			if (v === notePages && noteNb?.kind != Docx.KIND_TEXT) openNotebookTextEditor(page, x, y)
			else if (on) this@ReaderActivity.onTap()
		}
		override fun onUserScroll() { if (on) this@ReaderActivity.onUserScroll() }
		override fun onFirstPageShown() { if (v === mainPages) { if (on) this@ReaderActivity.onFirstPageShown() else loading.visibility = View.GONE } }
		override fun onLink(link: PdfEngine.PLink) { if (on) this@ReaderActivity.onLink(link) }
		override fun onSelectionChanged() { if (on) this@ReaderActivity.onSelectionChanged() }
		override fun onHighlighterDone(page: Int, quads: List<FloatArray>) { if (on) this@ReaderActivity.onHighlighterDone(page, quads) }
		override fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean) { if (on) this@ReaderActivity.onStroke(page, stroke, highlighter) }
		override fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float) { if (on) this@ReaderActivity.onShape(page, kind, x0, y0, x1, y1) }
		override fun onErase(page: Int, ids: List<Int>) { if (on) this@ReaderActivity.onErase(page, ids) }
		override fun onErasePartial(page: Int, path: FloatArray, radius: Float) { if (on) this@ReaderActivity.onErasePartial(page, path, radius) }
		override fun onOpenPicture(page: Int, an: PdfEngine.Annot) { if (on) this@ReaderActivity.onOpenPicture(page, an) }
		override fun onWidget(page: Int, w: PdfEngine.Widget) { if (on) this@ReaderActivity.onWidget(page, w) }
		override fun onPlaceNote(page: Int, x: Float, y: Float) { if (on) this@ReaderActivity.onPlaceNote(page, x, y) }
		override fun onLongPressEmpty(page: Int, x: Float, y: Float) { if (on) this@ReaderActivity.onLongPressEmpty(page, x, y) }
		override fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float) { if (on) this@ReaderActivity.onMoveAnnot(page, id, dx, dy) }
		override fun onObjChange(page: Int, id: Int, o: Obj) { if (on) this@ReaderActivity.onObjChange(page, id, o) }
		override fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) { if (on) this@ReaderActivity.onPlace(page, x0, y0, x1, y1, dragged) }
		override fun onResize(page: Int, id: Int, from: RectF, to: RectF) { if (on) this@ReaderActivity.onResize(page, id, from, to) }
		override fun onEditSelected() { if (on) this@ReaderActivity.onEditSelected() }
	}

	override fun onPageChanged(page: Int) {
		slider.page = page
		cur?.book?.page = page
		updateSub()
	}

	override fun onPageTap(page: Int, x: Float, y: Float) {
		onTap()
	}

	override fun onTap() {
		if (editor.visibility == View.VISIBLE) { if (inline != null) closeEditor(true); return }
		if (emptyPress != null) { emptyPress = null; hideSelBar(); return }
		if (panel.visibility == View.VISIBLE && !isWide()) { closePanel(); return }
		// Phone Split: collapse notebook when tapping the book (unless selecting / tool / keyboard)
		if (isPhone() && Store.phoneLayout(this) == 0 && notesOpen() && !noteCollapsed
			&& !notesActive && tool == Tool.NONE && pages.selection == null
			&& pages.selectedAnnot == null && keyboard == 0
			&& Store.collapseNotebookOnTap(this)) {
			noteCollapsed = true
			placeNotebookPane()
			return
		}
		showBars(!barsShown)
	}

	override fun onUserScroll() {
		if (barsShown && Store.hideBars(this) && panel.visibility != View.VISIBLE && tool == Tool.NONE &&
			pages.selection == null && pages.selectedAnnot == null && editor.visibility != View.VISIBLE) showBars(false)
		if (emptyPress != null) { emptyPress = null; updateSelBar() }
	}

	override fun onFirstPageShown() {
		loading.visibility = View.GONE
		val d = cur ?: return
		val e = d.engine ?: return
		if (d.backgroundStarted) return
		d.backgroundStarted = true
		e.measurePages { if (cur === d) pages.sizesChanged() }
		if (e.isPdf) rescanNotes(d)
	}

	private fun rescanNotes(d: Doc) {
		val e = d.engine ?: return
		d.noteCounts = IntArray(e.pageCount)
		d.noteColours = IntArray(e.pageCount)
		e.scanNotes { from, counts, cols ->
			for (k in counts.indices) if (from + k < d.noteCounts.size) { d.noteCounts[from + k] = counts[k]; d.noteColours[from + k] = cols[k] }
			noteCountsChanged(d)
		}
	}

	/** Slider marks: each page with notes, in the colour of its first note. */
	private fun sliderMarks(d: Doc): IntArray {
		val n = d.noteCounts.size
		return IntArray(n) { if (d.noteCounts[it] > 0) (d.noteColours.getOrNull(it)?.takeIf { c -> c != 0 } ?: Ui.MARK) else 0 }
	}

	/** Slider dots: pages where the current search found something. */
	private fun sliderHits(d: Doc): BooleanArray {
		val n = d.engine?.pageCount ?: 0
		val a = BooleanArray(n)
		for (h in d.hits) if (h.page in 0 until n) a[h.page] = true
		return a
	}

	private fun noteCountsChanged(d: Doc) {
		d.totalNotes = d.noteCounts.sum()
		d.book?.notes = d.totalNotes
		if (d === cur) {
			slider.setMarks(sliderMarks(d))
			updateSub()
		}
	}

	override fun onLink(link: PdfEngine.PLink) {
		val u = link.uri
		if (u != null) {
			try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (t: Throwable) { toast("No app can open $u") }
		} else if (link.page >= 0) pages.goToPage(link.page)
	}

	override fun onSelectionChanged() {
		// Tapping something else while writing on the page keeps what was written.
		if (inline != null && editor.visibility == View.VISIBLE && (pages.selection != null || pages.selectedAnnot != null)) closeEditor(true)
		emptyPress = null
		updateSelBar()
	}

	override fun onHighlighterDone(page: Int, quads: List<FloatArray>) {
		val d = cur ?: return
		val e = d.engine ?: return
		val type = markType(Store.markKind(this))
		e.addMarkup(page, type, quads, colourFor("highlighter"), null, null, emptyList()) { list, _ -> edited(d, page, list, markLabel(type)) }
	}

	override fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean) {
		val d = cur ?: return
		if (highlighter) d.engine?.addInk(page, stroke, colourFor("hpen"), 12f, 0.35f) { list, _ -> edited(d, page, list, null) }
		else d.engine?.addInk(page, stroke, colourFor("pen"), if (Store.penWide(this)) 4f else 1.5f, 1f) { list, _ -> edited(d, page, list, null) }
	}

	override fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
		val d = cur ?: return
		d.engine?.addShape(page, kind, x0, y0, x1, y1, colourFor("pen"), if (Store.penWide(this)) 3f else 1.5f) { list, _ -> edited(d, page, list, "Shape added") }
	}

	override fun onErase(page: Int, ids: List<Int>) {
		val d = cur ?: return
		d.engine?.deleteAnnots(page, ids) { list, _ -> edited(d, page, list, "Erased") }
	}

	override fun onErasePartial(page: Int, path: FloatArray, radius: Float) {
		val d = cur ?: return
		d.engine?.eraseInk(page, path, radius) { list, _ -> edited(d, page, list, "Erased") }
	}

	override fun onPlaceNote(page: Int, x: Float, y: Float) {
		openEditor(EditTarget.NewNote(page, x - 10f, y - 10f, colourFor("note")), "")
	}

	override fun onLongPressEmpty(page: Int, x: Float, y: Float) {
		if (cur?.engine?.isPdf != true) return
		emptyPress = Triple(page, x, y)
		updateSelBar()
	}

	override fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float) {
		val d = cur ?: return
		d.engine?.moveAnnot(page, id, dx, dy) { list, nid -> edited(d, page, list, "Moved", { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onObjChange(page: Int, id: Int, o: Obj) {
		val d = cur ?: return
		if (o.kind == Obj.STAMP) Store.setStampH(this, o.box.height())
		d.engine?.updateObj(page, id, o) { list, nid -> edited(d, page, list, null, { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onOpenPicture(page: Int, an: PdfEngine.Annot) = openPictures(page, an.id, 0)

	/** Filling in a form field. */
	override fun onWidget(page: Int, w: PdfEngine.Widget) {
		val d = cur ?: return
		val e = d.engine ?: return
		val done: (List<PdfEngine.Annot>?, Int) -> Unit = { list, _ -> edited(d, page, list, "Filled in") }
		when (w.type) {
			com.artifex.mupdf.fitz.PDFWidget.TYPE_CHECKBOX, com.artifex.mupdf.fitz.PDFWidget.TYPE_RADIOBUTTON -> e.setWidget(page, w.id, null, done)
			com.artifex.mupdf.fitz.PDFWidget.TYPE_COMBOBOX, com.artifex.mupdf.fitz.PDFWidget.TYPE_LISTBOX -> {
				if (w.options.isEmpty()) return
				AlertDialog.Builder(this, R.style.MarginDialog).setTitle(w.name.ifEmpty { "Choose" })
					.setSingleChoiceItems(w.options, w.options.indexOf(w.value)) { dlg, which -> dlg.dismiss(); e.setWidget(page, w.id, w.options[which], done) }
					.setNegativeButton("Cancel", null).show()
			}
			else -> {
				val c = this
				val et = EditText(c).apply {
					setText(w.value)
					setSelection(text.length)
					if (w.multiline) { minLines = 3; gravity = Gravity.TOP } else setSingleLine()
				}
				val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(et) }
				val dlg = AlertDialog.Builder(c, R.style.MarginDialog).setTitle(w.name.ifEmpty { "Fill in" }).setView(pad)
					.setPositiveButton("OK") { _, _ -> e.setWidget(page, w.id, et.text.toString(), done) }
					.setNegativeButton("Cancel", null).create()
				dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
				dlg.show()
			}
		}
	}

	private fun markType(k: Int) = when (k) {
		1 -> PDFAnnotation.TYPE_UNDERLINE
		2 -> PDFAnnotation.TYPE_STRIKE_OUT
		3 -> PDFAnnotation.TYPE_SQUIGGLY
		else -> PDFAnnotation.TYPE_HIGHLIGHT
	}

	private fun markLabel(type: Int) = when (type) {
		PDFAnnotation.TYPE_UNDERLINE -> "Underlined"
		PDFAnnotation.TYPE_STRIKE_OUT -> "Struck out"
		PDFAnnotation.TYPE_SQUIGGLY -> "Squiggled"
		else -> "Highlighted"
	}

	/** After any edit: redraw the page, mark unsaved, update counts and the Notes panel, offer Undo. */
	private fun edited(d: Doc, page: Int, list: List<PdfEngine.Annot>?, label: String?, then: ((Int) -> Unit)? = null, newId: Int = 0) {
		if (list == null) { toast("That didn't work. More → Open log has details."); return }
		val view = when { d === noteDoc -> notePages; d === bookDoc() -> mainPages; else -> null }
		view?.pageEdited(page, list)
		markDirty(d)
		d.notes = null
		if (d === cur && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES)
		d.engine?.notesOnPage(page) { c ->
			if (page < d.noteCounts.size) {
				d.noteCounts[page] = c
				if (page < d.noteColours.size) d.noteColours[page] = list.firstOrNull { !it.hidden && it.type != PDFAnnotation.TYPE_LINK && it.type != PDFAnnotation.TYPE_POPUP }?.color ?: 0
				noteCountsChanged(d)
			}
		}
		// Undo works on the active side: something added to the other side just says so.
		if (label != null) { if (d === cur) showUndo(label, false) else toast(label) }
		then?.invoke(newId)
	}

	/* ---------- undo ---------- */

	private fun showUndo(label: String, redo: Boolean) {
		undoText.text = label
		undoAction.text = if (redo) "Redo" else "Undo"
		undoAction.setOnClickListener { undo(redo) }
		undoBar.visibility = View.VISIBLE
		undoBar.translationY = -(if (barsShown) bottomBar.height.toFloat() else 0f) - Ui.dpf(this, 10f)
		main.removeCallbacks(hideUndo)
		main.postDelayed(hideUndo, 4500)
	}

	private fun undo(redo: Boolean) {
		val d = cur ?: return
		val e = d.engine ?: return
		undoBar.visibility = View.GONE
		pages.clearSelection()
		e.undo(redo) { ok ->
			if (!ok) { toast(if (redo) "Nothing to redo" else "Nothing to undo"); return@undo }
			if (d === cur) pages.refreshAll()
			markDirty(d)
			d.notes = null
			rescanNotes(d)
			if (d === cur && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES)
			showUndo(if (redo) "Redone" else "Undone", !redo)
		}
	}

	/* ---------- tools ---------- */

	private fun colourFor(tool: String) = colours[Store.toolColour(this, tool)]

	private fun toolKey(t: Tool) = when (t) { Tool.HIGHLIGHTER -> "highlighter"; Tool.NOTE -> "note"; Tool.HPEN -> "hpen"; else -> "pen" }

	private fun setTool(t: Tool, keep: Boolean = false) {
		if (!keep && t != Tool.NONE && cur?.engine?.isPdf != true) { toast("Notes can only be added to PDF files"); return }
		tool = t
		pages.clearSelection()
		pages.shapeKind = Store.shapeKind(this)
		pages.eraserPartial = Store.eraserPartial(this)
		val width = when (t) { Tool.HPEN -> 12f; Tool.SHAPE -> if (Store.penWide(this)) 3f else 1.5f; else -> if (Store.penWide(this)) 4f else 1.5f }
		pages.setTool(t, colourFor(toolKey(t)), width)
		pages.marginHighlight = pages === mainPages && Store.marginHighlight(this)
		pages.placeKind = placeKind
		markDock()
		fillToolStrip()
		if (t != Tool.NONE) showBars(true)
	}

	/* ---------- the bottom bar (arranged in Settings) ---------- */

	private fun buildDock() {
		val c = this
		dockIds = Store.mainBar(c)
		dock.removeAllViews()
		val list = ArrayList<Pair<String, LinearLayout>>()
		for (id in dockIds) list.add(Pair(id, Ui.tile(c, Store.itemIcon(id), Store.itemLabel(id)) { v -> runItem(id, v) }))
		list.add(Pair("more", Ui.tile(c, R.drawable.ic_more, "More") { moreSheet() }))
		dockTiles = list
		for ((_, t) in list) dock.addView(t, Ui.lp(0, Ui.WRAP, 1f))
		markDock()
	}

	private fun markDock() {
		for ((id, tile) in dockTiles) {
			val on = when (id) {
				"highlighter" -> tool == Tool.HIGHLIGHTER
				"pen" -> tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.SHAPE || tool == Tool.ERASER
				"note" -> tool == Tool.NOTE
				else -> tool == Tool.PLACE && placeKind == id
			}
			tile.background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(this, 10f)) else Ui.ripple(null, Ui.dpf(this, 10f))
		}
	}

	/** Runs a bar / More item. Things that go somewhere on the page wait for a tap there. */
	private fun runItem(id: String, anchor: View?) {
		when (id) {
			"contents" -> togglePanel(lastSideTab)
			"highlighter" -> setTool(if (tool == Tool.HIGHLIGHTER) Tool.NONE else Tool.HIGHLIGHTER)
			"pen" -> setTool(if (tool == Tool.PEN || tool == Tool.HPEN || tool == Tool.SHAPE || tool == Tool.ERASER) Tool.NONE else Tool.PEN)
			"note" -> setTool(if (tool == Tool.NOTE) Tool.NONE else Tool.NOTE)
			"callout", "textbox", "typewriter", "picture", "stamp", "file" -> {
				if (tool == Tool.PLACE && placeKind == id) { setTool(Tool.NONE); return }
				placeKind = id
				setTool(Tool.PLACE)
			}
			"capture" -> capture()
			"notebook" -> toggleNotebook()
			"goto" -> goToDialog()
			"search" -> togglePanel(P_SEARCH)
			"undo" -> undo(false)
		}
	}

	/** A tap (or, for a callout, a drag from the point to where the text goes) while placing. */
	override fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) {
		val kind = placeKind
		val anchor: View = bottomBar
		setTool(Tool.NONE)
		when (kind) {
			"callout" -> if (dragged) newCalloutAt(page, x0, y0, x1, y1) else newCallout(page, x0, y0)
			"textbox" -> newObj(page, Obj.TEXTBOX, RectF(x0, y0, x0 + 120f, y0 + 20f), Float.NaN, Float.NaN)
			"typewriter" -> newObj(page, Obj.TYPEWRITER, RectF(x0, y0 - 8f, x0 + 120f, y0 + 8f), Float.NaN, Float.NaN)
			"picture" -> pictureSource(anchor) { bm -> addPictureAt(page, x0, y0, bm) }
			"stamp" -> stampMenu(anchor, page, x0, y0)
			"file" -> { pendingAttach = Triple(page, x0, y0); pickAttachment() }
		}
	}

	override fun onEditSelected() = editSelected()

	override fun onResize(page: Int, id: Int, from: RectF, to: RectF) {
		val d = cur ?: return
		d.engine?.resizeAnnot(page, id, from, to) { list, _ -> edited(d, page, list, "Resized", { pages.selectAnnotById(page, id) }) }
	}

	/** Callouts in full, as compact marks, or hidden (Layout sheet). Only how Margin shows them; the PDF keeps them. */
	private fun applyCalloutMode() {
		val m = Store.calloutView(this)
		pages.calloutMode = m
		applyFilter()
	}

	/** Tells the engine what to leave out when drawing: callouts (compact/hidden) and the object being written. */
	private fun applyFilter(then: (() -> Unit)? = null) {
		val d = cur ?: return
		val e = d.engine ?: return
		val skip = if (inlineExisting != 0) setOf(inlineExisting) else emptySet()
		e.setDrawFilter(pages.calloutMode, skip) { changed -> if (cur === d) { if (changed) pages.redrawAll(); then?.invoke() } }
	}

	private fun sep(): View = View(this).apply { setBackgroundColor(Ui.LINE); layoutParams = LinearLayout.LayoutParams(1, Ui.dp(context, 24f)).apply { setMargins(Ui.dp(context, 8f), 0, Ui.dp(context, 8f), 0) } }

	private fun colourDots(row: LinearLayout, key: String, enabled: Boolean) {
		val c = this
		val sel = Store.toolColour(c, key)
		for (i in 0..3) {
			row.addView(View(c).apply {
				val on = i == sel && enabled
				background = Ui.ripple(Ui.round(colours[i], Ui.dpf(c, 13f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 13f))
				alpha = if (enabled) 1f else 0.4f
				isClickable = true
				setOnClickListener {
					Store.setToolColour(c, key, i)
					if (tool == Tool.ERASER) tool = Tool.PEN
					setTool(tool, keep = true)
				}
			}, LinearLayout.LayoutParams(Ui.dp(c, 26f), Ui.dp(c, 26f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
		}
	}

	private fun fillToolStrip() {
		val c = this
		toolStrip.removeAllViews()
		if (tool == Tool.NONE) { toolStrip.visibility = View.GONE; return }
		toolStrip.visibility = View.VISIBLE
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0) }
		when (tool) {
			Tool.NOTE -> {
				row.addView(Ui.text(c, "Tap the page where the note goes", 13f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
				colourDots(row, "note", true)
			}
			Tool.PLACE -> {
				val hint = when (placeKind) {
					"callout" -> "Tap the point — or drag from the point to where the text goes"
					"picture" -> "Tap where the picture goes"
					"stamp" -> "Tap where the stamp goes"
					"file" -> "Tap where the file goes"
					else -> "Tap where the text goes"
				}
				row.addView(Ui.text(c, hint, 13f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
				if (placeKind == "callout" || placeKind == "textbox") colourDots(row, "note", true)
			}
			Tool.HIGHLIGHTER -> {
				colourDots(row, "highlighter", true)
				row.addView(sep())
				val k = Store.markKind(c)
				for ((i, lbl) in listOf("H", "U", "S", "~").withIndex()) row.addView(stripText(lbl, k == i) { Store.setMarkKind(c, i); fillToolStrip() })
			}
			else -> {
				// Pen · Highlighter pen · Shapes · Eraser
				row.addView(stripIcon(R.drawable.ic_pen, tool == Tool.PEN) { setTool(Tool.PEN, keep = true) })
				row.addView(stripIcon(R.drawable.ic_hpen, tool == Tool.HPEN) { setTool(Tool.HPEN, keep = true) })
				row.addView(stripIcon(R.drawable.ic_shapes, tool == Tool.SHAPE) { setTool(Tool.SHAPE, keep = true) })
				row.addView(stripIcon(R.drawable.ic_eraser, tool == Tool.ERASER) { setTool(Tool.ERASER, keep = true) })
				row.addView(sep())
				colourDots(row, if (tool == Tool.HPEN) "hpen" else "pen", tool != Tool.ERASER)
				row.addView(sep())
				when (tool) {
					Tool.SHAPE -> {
						val sk = Store.shapeKind(c)
						for ((i, ic) in listOf(R.drawable.ic_rect, R.drawable.ic_oval, R.drawable.ic_line, R.drawable.ic_arrow).withIndex())
							row.addView(stripIcon(ic, sk == i) { Store.setShapeKind(c, i); setTool(Tool.SHAPE, keep = true) })
						row.addView(stripText(if (Store.penWide(c)) "Thick" else "Thin", false) { Store.setPenWide(c, !Store.penWide(c)); setTool(Tool.SHAPE, keep = true) })
					}
					Tool.ERASER -> {
						val part = Store.eraserPartial(c)
						row.addView(stripText("Whole", !part) { Store.setEraserPartial(c, false); setTool(Tool.ERASER, keep = true) })
						row.addView(stripText("Partial", part) { Store.setEraserPartial(c, true); setTool(Tool.ERASER, keep = true) })
					}
					Tool.PEN -> {
						val wide = Store.penWide(c)
						row.addView(stripText("Thin", !wide) { Store.setPenWide(c, false); setTool(Tool.PEN, keep = true) })
						row.addView(stripText("Thick", wide) { Store.setPenWide(c, true); setTool(Tool.PEN, keep = true) })
					}
					else -> { }
				}
				// Saved styles: tap to use, long-press to delete, + to save the current one.
				if (tool == Tool.PEN || tool == Tool.HPEN) {
					row.addView(sep())
					val styles = Store.penStyles(c)
					for (st in styles) row.addView(styleChip(st, styles))
					row.addView(stripText("+", false) {
						val ns = Store.PenStyle(if (tool == Tool.HPEN) 1 else 0, Store.toolColour(c, if (tool == Tool.HPEN) "hpen" else "pen"), Store.penWide(c))
						val l = Store.penStyles(c)
						if (l.none { it.kind == ns.kind && it.colour == ns.colour && it.wide == ns.wide }) { l.add(ns); Store.setPenStyles(c, l.takeLast(6)); toast("Style saved") }
						fillToolStrip()
					})
				}
				row.addView(sep())
				row.addView(stripIcon(R.drawable.ic_undo, false) { undo(false) })
			}
		}
		row.addView(stripIcon(R.drawable.ic_close, false) { setTool(Tool.NONE) })
		toolStrip.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
	}

	private fun styleChip(st: Store.PenStyle, all: MutableList<Store.PenStyle>): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER
			background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
			val col = colours[st.colour.coerceIn(0, 3)]
			val h = if (st.kind == 1) Ui.dp(c, 8f) else if (st.wide) Ui.dp(c, 5f) else Ui.dp(c, 2f)
			addView(View(c).apply { background = Ui.round(if (st.kind == 1) (col and 0x00FFFFFF) or 0x66000000 else col, Ui.dpf(c, 2f)) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), h))
			isClickable = true
			setOnClickListener {
				Store.setToolColour(c, if (st.kind == 1) "hpen" else "pen", st.colour)
				Store.setPenWide(c, st.wide)
				setTool(if (st.kind == 1) Tool.HPEN else Tool.PEN, keep = true)
			}
			setOnLongClickListener { all.remove(st); Store.setPenStyles(c, all); fillToolStrip(); toast("Style removed"); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) }
		}
	}

	private fun stripText(s: String, on: Boolean, click: () -> Unit): View =
		Ui.text(this, s, 14f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			when (s) {
				"U" -> paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
				"S" -> paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
				"H" -> { setBackgroundColor(0); }
			}
			setPadding(Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 10f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun stripIcon(res: Int, on: Boolean, click: () -> Unit): View = ImageView(this).apply {
		setImageResource(res)
		imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK)
		scaleType = ImageView.ScaleType.CENTER
		background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 20f))
		layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click() }
	}

	/* ---------- the selection bar and the note card ---------- */

	private fun hideSelBar() { selBar.visibility = View.GONE; noteCard.visibility = View.GONE }

	private fun updateSelBar() {
		if (editor.visibility == View.VISIBLE) { hideSelBar(); return }
		val sel = pages.selection
		val sa = pages.selectedAnnot
		val ep = emptyPress
		if ((sel == null && sa == null && ep == null) || pages.isDraggingSelection) { hideSelBar(); return }
		val r: RectF = if (ep != null) {
			val (x, y) = pages.lastTouch()
			RectF(x - 1f, y - 1f, x + 1f, y + 1f)
		} else pages.selectionRect() ?: run { hideSelBar(); return }
		val kind = when {
			ep != null -> "e"
			sel != null -> "t"
			else -> "a" + sa!!.second.id + ":" + sa.second.color + ":" + sa.second.type + ":" + sa.second.text.hashCode() + ":" + sa.second.pics + ":" + (sa.second.obj?.json() ?: "") + ":" + sa.second.files.size + ":" + (sa.second.link != null)
		}
		if (selBar.tag != kind || selBar.visibility != View.VISIBLE) {
			selBar.tag = kind
			fillSelBar(sel != null, sa?.second, ep != null)
		}
		selBar.visibility = View.VISIBLE
		showBars(true)
		selBar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
		val w = minOf(selBar.measuredWidth, root.width - Ui.dp(this, 16f))
		val h = Ui.dp(this, 46f)
		val m = Ui.dpf(this, 8f)
		val topLimit = (if (barsShown) topWrap.bottom.toFloat() else 0f) + m
		val bottomLimit = root.height - (if (barsShown) bottomBar.height.toFloat() else 0f) - m
		var y = r.top - h - Ui.dpf(this, 14f)
		var below = false
		if (y < topLimit) { y = r.bottom + Ui.dpf(this, 30f); below = true }
		if (y + h > bottomLimit) y = maxOf(topLimit, minOf(r.centerY(), bottomLimit - h))
		val x = (r.centerX() - w / 2f).coerceIn(m, maxOf(m, root.width - w - m))
		selBar.translationX = x
		selBar.translationY = y
		// The note card: a note's text, its pictures and replies, under the bar.
		val an = sa?.second
		val p = sa?.first ?: -1
		val replies = if (an != null) pages.annotsOf(p).filter { it.replyTo == an.id } else emptyList()
		val extra = an != null && (an.pics > 0 || an.files.isNotEmpty() || an.link != null)
		val showCard = an != null && (an.isNote || an.isAttachment || (an.isMarkup && (an.contents.isNotBlank() || extra)) || replies.isNotEmpty() || (an.obj?.isText == true && an.files.isNotEmpty()))
		if (showCard && an != null) {
			val key = p.toString() + ":" + an.id + ":" + an.text.hashCode() + ":" + an.pics + ":" + replies.size + ":" + (an.style?.json() ?: "") + ":" + an.files.size + ":" + (an.link?.json() ?: "")
			if (key != cardKey || noteCard.visibility != View.VISIBLE) { cardKey = key; fillNoteCard(p, an, replies) }
			noteCard.visibility = View.VISIBLE
			noteCard.measure(View.MeasureSpec.makeMeasureSpec(noteCard.layoutParams.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
			val cw = noteCard.measuredWidth
			val ch = noteCard.measuredHeight
			val cx = (r.centerX() - cw / 2f).coerceIn(m, maxOf(m, root.width - cw - m))
			var cy = if (below) y + h + Ui.dpf(this, 8f) else r.bottom + Ui.dpf(this, 12f)
			if (cy + ch > bottomLimit) cy = maxOf(topLimit, y - ch - Ui.dpf(this, 8f))
			noteCard.translationX = cx
			noteCard.translationY = cy
		} else noteCard.visibility = View.GONE
	}

	/** A note's text with its style (sizes in points shown at [panelK]). */
	private fun styledText(tv: TextView, text: String, st: TextStyle?) {
		val s = st ?: TextStyle()
		tv.setTextColor(s.color)
		tv.setTypeface(Typeface.SANS_SERIF, (if (s.bold) Typeface.BOLD else 0) or (if (s.italic) Typeface.ITALIC else 0))
		tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, s.pt * panelK)
		tv.text = s.spanned(text, panelK)
	}

	private fun cardChip(icon: Int, label: String, click: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.GROUND, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 16f), Ui.dp(c, 16f)).apply { rightMargin = Ui.dp(c, 5f) })
			addView(Ui.text(c, label, 13f, Ui.ACCENT).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 220f) })
			isClickable = true
			setOnClickListener { click() }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f); topMargin = Ui.dp(c, 8f) }
		}
	}

	private fun fillNoteCard(p: Int, an: PdfEngine.Annot, replies: List<PdfEngine.Annot>) {
		val c = this
		noteCard.removeAllViews()
		val tv = Ui.text(c, "", 15f).apply { maxLines = 8; ellipsize = TextUtils.TruncateAt.END }
		if (an.isAttachment) {
			tv.text = "📎 " + an.fileName.ifEmpty { an.contents.ifEmpty { "Attached file" } }
		} else {
			val t = an.text.ifBlank { if (an.pics > 0 || an.files.isNotEmpty() || an.link != null) "" else "Empty note — tap to write" }
			styledText(tv, t, an.obj?.style ?: an.style)
		}
		if (tv.text.isNotEmpty()) noteCard.addView(tv)
		if (an.pics > 0 && !an.isPicture) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 8f), 0, 0) }
			noteCard.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
			val e = cur?.engine
			e?.loadPictures(p, an.id) { list ->
				for ((k, bytes) in list.withIndex()) {
					val bm = Art.decode(bytes, 240) ?: continue
					row.addView(ImageView(c).apply {
						setImageBitmap(bm)
						scaleType = ImageView.ScaleType.CENTER_CROP
						background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f))
						clipToOutline = true
						setOnClickListener { openPictures(p, an.id, k) }
					}, LinearLayout.LayoutParams(Ui.dp(c, 64f), Ui.dp(c, 64f)).apply { rightMargin = Ui.dp(c, 6f) })
				}
				updateSelBar()
			}
		}
		// Files kept in the note, and where it links to.
		if (an.files.isNotEmpty() || an.link != null) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			for ((k, f) in an.files.withIndex()) row.addView(cardChip(R.drawable.ic_attach, f) { openNoteFile(p, an.id, k) })
			an.link?.let { l -> row.addView(cardChip(R.drawable.ic_link, l.chip(cur?.book?.key)) { openLink(l) }) }
			noteCard.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
		}
		for (r in replies) noteCard.addView(Ui.text(c, "↳ " + r.contents, 13.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0); maxLines = 4 })
		// A note can be shown on the page as a callout.
		if ((an.isNote || (an.isMarkup && (an.contents.isNotBlank() || an.pics > 0 || an.files.isNotEmpty() || an.link != null))) && cur?.engine?.isPdf == true) {
			noteCard.addView(Ui.text(c, "Show on page", 13f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
				setPadding(0, Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 2f))
				isClickable = true
				setOnClickListener { showOnPage() }
			})
		}
	}

	/** The long-press menu on an empty place: Note · Callout · Text box · … (arranged in Settings). */
	private fun emptyAction(id: String, v: View?) {
		val ep = emptyPress ?: return
		val (p, x, y) = ep
		fun go(f: () -> Unit) { emptyPress = null; hideSelBar(); f() }
		when (id) {
			"note" -> go { openEditor(EditTarget.NewNote(p, x - 10f, y - 10f, colourFor("note")), "") }
			"callout" -> go { newCallout(p, x, y) }
			"textbox" -> go { newObj(p, Obj.TEXTBOX, RectF(x, y, x + 120f, y + 20f), Float.NaN, Float.NaN) }
			"typewriter" -> go { newObj(p, Obj.TYPEWRITER, RectF(x, y - 8f, x + 120f, y + 8f), Float.NaN, Float.NaN) }
			"picture" -> pictureSource(v ?: selBar) { bm -> go { addPictureAt(p, x, y, bm) } }
			"file" -> go { pendingAttach = Triple(p, x, y); pickAttachment() }
			"stamp" -> stampMenu(v ?: selBar, p, x, y)
			"copylink" -> go { copyLink(p, y) }
		}
	}

	/** The menu on selected text: colours, then the items arranged in Settings, then ⋯ with the rest. */
	private fun textAction(id: String, v: View?) {
		val c = this
		when (id) {
			"underline" -> markup(PDFAnnotation.TYPE_UNDERLINE, Store.toolColour(c, "highlighter"))
			"strike" -> markup(PDFAnnotation.TYPE_STRIKE_OUT, Store.toolColour(c, "highlighter"))
			"squiggly" -> markup(PDFAnnotation.TYPE_SQUIGGLY, Store.toolColour(c, "highlighter"))
			"note" -> {
				val sel = pages.selection ?: return
				val quads = pages.selectionQuads()
				if (quads.isEmpty()) return
				pages.clearSelection()
				openEditor(EditTarget.HighlightNote(sel.page, quads, colourFor("highlighter"), PDFAnnotation.TYPE_HIGHLIGHT), "")
			}
			"callout" -> {
				val sel = pages.selection ?: return
				val tip = pages.selectionTip() ?: return
				pages.clearSelection()
				newCallout(sel.page, tip.first, tip.second)
			}
			"copy" -> { copy(pages.selectionText()); pages.clearSelection() }
			"tonote" -> selectionToNotebook(null)
			"copylink" -> {
				val sel = pages.selection ?: return
				val q = pages.selectionQuads().firstOrNull()
				pages.clearSelection()
				copyLink(sel.page, q?.get(1) ?: 0f)
			}
			"share" -> { Images.shareText(this, pages.selectionText(), cur?.title ?: ""); pages.clearSelection() }
			"search" -> { val t = pages.selectionText(); cur?.query = t.trim().take(120); pages.clearSelection(); openPanel(P_SEARCH); runSearch(cur?.query ?: "") }
		}
	}

	private fun fillSelBar(text: Boolean, an: PdfEngine.Annot?, empty: Boolean) {
		val c = this
		selBar.removeAllViews()
		val isPdf = cur?.engine?.isPdf == true
		fun more(items: List<String>, run: (String, View) -> Unit) {
			if (items.isEmpty()) return
			selBar.addView(barIcon(R.drawable.ic_more_w) { v ->
				val m = PopupMenu(c, v)
				for ((k, id) in items.withIndex()) m.menu.add(0, k, k, Store.itemLabel(id))
				m.setOnMenuItemClickListener { item -> run(items[item.itemId], v); true }
				m.show()
			})
		}
		if (empty) {
			val shown = Store.emptyMenu(c)
			for (id in shown) selBar.addView(barTextButton(Store.itemLabel(id), 0) { v -> emptyAction(id, v) })
			more(Store.EMPTY_ITEMS.filter { it !in shown }) { id, v -> emptyAction(id, v) }
			return
		}
		fun dots(onPick: (Int, Int) -> Unit) {
			for ((i, col) in colours.withIndex()) {
				val on = an != null && sameColour(an.color, col)
				selBar.addView(View(c).apply {
					background = Ui.ripple(Ui.round(col, Ui.dpf(c, 11f), Ui.dp(c, if (on) 3f else 0f), Color.WHITE), Ui.dpf(c, 11f))
					isClickable = true
					setOnClickListener { onPick(i, col) }
				}, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
			}
		}
		fun divider() = selBar.addView(View(c).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(1, Ui.dp(c, 22f)).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		if (text) {
			val pdfOnly = setOf("underline", "strike", "squiggly", "note", "callout")
			val all = Store.TEXT_ITEMS.filter { isPdf || it !in pdfOnly }
			val shown = Store.textMenu(c).filter { it in all }
			if (isPdf) dots { i, _ -> markup(PDFAnnotation.TYPE_HIGHLIGHT, i) }
			var divided = !isPdf
			for (id in shown) {
				val isMark = id == "underline" || id == "strike" || id == "squiggly"
				if (!isMark && !divided) { divider(); divided = true }
				selBar.addView(when (id) {
					"underline" -> barText("U", 1) { textAction(id, null) }
					"strike" -> barText("S", 2) { textAction(id, null) }
					"squiggly" -> barText("~", 0) { textAction(id, null) }
					"note" -> barIcon(R.drawable.ic_note_w) { v -> textAction(id, v) }
					"callout" -> barIcon(R.drawable.ic_callout_w) { v -> textAction(id, v) }
					"tonote" -> if (pages === notePages) View(c) else dragButton(R.drawable.ic_tonote_w, { pieceCard(pages.selectionText(), null) }) { at -> selectionToNotebook(at) }
					"copy" -> barIcon(R.drawable.ic_copy) { v -> textAction(id, v) }
					"copylink" -> barIcon(R.drawable.ic_link_w) { v -> textAction(id, v) }
					"share" -> barIcon(R.drawable.ic_share_w) { v -> textAction(id, v) }
					else -> barTextButton("Find", 0) { v -> textAction(id, v) }
				})
			}
			more(all.filter { it !in shown }) { id, v -> textAction(id, v) }
			return
		}
		if (an == null) return
		val o = an.obj
		when {
			an.isAttachment -> {
				selBar.addView(barTextButton("Open", R.drawable.ic_open_w) { openAttachment(false) })
				selBar.addView(barTextButton("Share", R.drawable.ic_share_w) { openAttachment(true) })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isPicture -> {
				selBar.addView(barTextButton("View", R.drawable.ic_image_w) { val (p, a) = pages.selectedAnnot ?: return@barTextButton; openPictures(p, a.id, 0) })
				selBar.addView(barTextButton("Text box", R.drawable.ic_text_w) {
					val (p, a) = pages.selectedAnnot ?: return@barTextButton
					val b = a.obj?.box ?: return@barTextButton
					pages.clearSelection()
					val ob = Obj(Obj.TEXTBOX, RectF(b.left, b.top - 26f, b.left + maxOf(130f, b.width()), b.top - 6f), color = colourFor("note"), group = a.id)
					ob.style = Store.lastStyle(c, "textbox") ?: TextStyle()
					openEditor(EditTarget.NewObj(p, ob), "")
				})
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			o != null && o.kind == Obj.STAMP -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			o != null -> {
				dots { i, col -> Store.setToolColour(c, "note", i); recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				if (o.kind == Obj.CALLOUT && o.hasTip) {
					selBar.addView(barText("‹", 0) { movePlace(-1) })
					selBar.addView(barText("›", 0) { movePlace(1) })
				}
				if (an.pics > 0) selBar.addView(barIcon(R.drawable.ic_image_w) { val (p, a) = pages.selectedAnnot ?: return@barIcon; openPictures(p, a.id, 0) })
				// The words are already on the page, so no card covers it: the link opens from here.
				an.link?.let { l -> selBar.addView(barIcon(R.drawable.ic_link_w) { openLink(l) }) }
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
				selBar.addView(barIcon(R.drawable.ic_more_w) { v -> objMore(v) })
			}
			an.isNote -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				selBar.addView(barIcon(R.drawable.ic_reply_w) { replySelected() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isMarkup -> {
				dots { _, col -> recolour(col) }
				if (an.type == PDFAnnotation.TYPE_HIGHLIGHT || an.type == PDFAnnotation.TYPE_UNDERLINE)
					selBar.addView(barText(if (an.type == PDFAnnotation.TYPE_HIGHLIGHT) "U" else "H", if (an.type == PDFAnnotation.TYPE_HIGHLIGHT) 1 else 0) { switchType() })
				divider()
				if (pages === mainPages) selBar.addView(dragButton(R.drawable.ic_tonote_w, { pieceCard(pages.annotText(), null) }) { at -> highlightToNotebook(at) })
				selBar.addView(barIcon(R.drawable.ic_note_w) { editSelected() })
				selBar.addView(barIcon(R.drawable.ic_copy) { copy(pages.annotText()); pages.clearSelection() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
				selBar.addView(barIcon(R.drawable.ic_more_w) { v -> selMore(v, false) })
			}
			else -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
		}
	}

	/* ---------- links ---------- */

	/** "4.2 Photosynthesis · p.12": the chapter (from the contents) and the page. */
	private fun placeLabel(d: Doc, page: Int): String {
		val items = d.outline
		if (items == null) d.engine?.outline { list -> d.outline = list }
		val ch = items?.lastOrNull { it.page in 0..page }?.title?.trim()
		return if (ch.isNullOrEmpty()) "p." + (page + 1) else (if (ch.length > 22) ch.take(21) + "…" else ch) + " · p." + (page + 1)
	}

	/** Copies a link to this place (PDF, page, height on the page); paste it in a note's Link. */
	private fun copyLink(page: Int, y: Float) {
		val d = cur ?: return
		val e = d.engine ?: return
		// The label names the chapter, so wait for the contents list the first time.
		if (d.outline == null) { e.outline { list -> d.outline = list; if (cur === d) copyLink(page, y) }; return }
		val b = d.book ?: return
		val l = NoteLink('p', key = b.key, name = b.name, page = page, y = y, label = placeLabel(d, page), uri = b.uri)
		(getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Margin link", l.clip()))
		toast("Link copied — paste it into a note with Link")
	}

	/** Follows a note's link: a website, a place in this PDF, or another PDF (opened in a tab). */
	private fun openLink(l: NoteLink) {
		if (l.isWeb) {
			try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l.url))) } catch (_: Throwable) { toast("No app can open " + l.url) }
			return
		}
		// A link in the notebook opens its place in the book beside it.
		focusPane(false)
		val d = cur
		fun go(e: PdfEngine) {
			val p = l.page.coerceIn(0, e.pageCount - 1)
			val h = e.heights[p]
			pages.goToPage(p, if (h > 0f) ((l.y - e.originY[p]) / h - 0.1f).coerceIn(0f, 0.95f) else 0f)
		}
		fun same(x: Book?) = x != null && (x.key == l.key || (l.uri.isNotEmpty() && x.uri == l.uri) || x.name == l.name)
		if (d != null && same(d.book) && d.opened) { hideSelBar(); pages.clearSelection(); d.engine?.let { go(it) }; return }
		val open = docs.firstOrNull { same(it.book) }
		if (open != null) {
			open.book?.page = l.page
			activate(open)
			if (open.opened) open.engine?.let { go(it) }
			return
		}
		// A closed PDF: by its key, its address, or its name (the key changes when notes are saved into it).
		val all = Store.books(this)
		val b = all.firstOrNull { it.key == l.key }
			?: (if (l.uri.isNotEmpty()) all.firstOrNull { it.uri == l.uri } else null)
			?: all.filter { it.name == l.name }.let { if (it.size == 1) it[0] else it.maxByOrNull { x -> x.opened } }
		if (b != null && canOpen(Uri.parse(b.uri))) {
			b.page = l.page
			Store.put(this, b)
			openTab(Uri.parse(b.uri))
			return
		}
		// Not found (moved or never opened here): let the person find the file once.
		pendingLink = l
		AlertDialog.Builder(this, R.style.MarginDialog).setTitle("Find “" + Files.prettyName(l.name) + "”")
			.setMessage("Margin can't find this PDF (it may have been moved). Choose the file once; the link will work from then on.")
			.setPositiveButton("Find this PDF") { _, _ ->
				val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
					.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
				try { startActivityForResult(i, REQ_FIND_LINK) } catch (_: Throwable) { toast("No file picker on this device") }
			}
			.setNegativeButton("Cancel", null).show()
	}

	private var pendingLink: NoteLink? = null

	/** Can this address still be opened (file there, permission kept)? */
	private fun canOpen(u: Uri): Boolean = try {
		if (u.scheme == "file") java.io.File(u.path ?: "").exists()
		else contentResolver.openFileDescriptor(u, "r")?.use { true } ?: false
	} catch (_: Throwable) { false }

	private fun openNoteFile(page: Int, id: Int, index: Int) {
		val e = cur?.engine ?: return
		e.openNoteFile(page, id, index) { f ->
			if (f == null) { toast("Could not open the file. More → Open log has details."); return@openNoteFile }
			val u = ShareProvider.uriFor(this, f)
			val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
			val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			try { startActivity(i) } catch (_: Throwable) { toast("No app can open " + f.name) }
		}
	}

	/* ---------- a note on the page (callout) and back ---------- */

	private fun showOnPage() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		val tip = if (an.isMarkup && an.quads.isNotEmpty()) { val q = an.quads[0]; Pair(maxOf(q[2], q[6]), (q[3] + q[7]) / 2f) } else Pair(an.rect.centerX(), an.rect.centerY())
		val o = Obj(Obj.CALLOUT, RectF(0f, 0f, 120f, 20f), tip.first, tip.second, if (an.isNote) an.color else colourFor("note"),
			(an.style ?: Store.lastStyle(this, "callout") ?: TextStyle()).copy(), Store.lastSolid(this, "callout"), Store.calloutDesign(this), text = an.contents, tipStyle = Store.tipStyle(this))
		val area = pages.pageArea(p) ?: return
		Art.autoSize(o, 40f, area.width() * 0.4f)
		pages.linesOf(p) { lines ->
			val best = Art.places(tip.first, tip.second, o.box.width(), o.box.height(), area, lines).firstOrNull() ?: return@linesOf
			o.box = RectF(best)
			pages.clearSelection()
			d.engine?.noteToCallout(p, an.id, o) { list, id -> edited(d, p, list, "Shown on the page", { n -> if (n != 0) pages.selectAnnotById(p, n) }, id) }
		}
	}

	private fun backToNote() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.calloutToNote(p, an.id, "Note") { list, id -> edited(d, p, list, "Back to a note", { n -> if (n != 0) pages.selectAnnotById(p, n) }, id) }
	}

	/** ‹ ›: the selected callout's box moves to the previous / next free place around its point. */
	private fun movePlace(dir: Int) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		val o0 = an.obj ?: return
		if (!o0.hasTip) return
		val area = pages.pageArea(p) ?: return
		pages.linesOf(p) { lines ->
			val list = Art.places(o0.tipX, o0.tipY, o0.box.width(), o0.box.height(), area, lines)
			if (list.isEmpty()) return@linesOf
			val here = list.indices.minByOrNull { Math.hypot((list[it].left - o0.box.left).toDouble(), (list[it].top - o0.box.top).toDouble()) } ?: 0
			val near = Math.hypot((list[here].left - o0.box.left).toDouble(), (list[here].top - o0.box.top).toDouble()) < 6.0
			val next = if (near) ((here + dir) % list.size + list.size) % list.size else here
			val o = o0.copy()
			o.box = RectF(list[next])
			d.engine?.updateObj(p, an.id, o) { l2, nid -> edited(d, p, l2, null, { n -> pages.selectAnnotById(p, if (n != 0) n else an.id) }, nid) }
		}
	}

	private fun sameColour(a: Int, b: Int) =
		Math.abs(Color.red(a) - Color.red(b)) < 12 && Math.abs(Color.green(a) - Color.green(b)) < 12 && Math.abs(Color.blue(a) - Color.blue(b)) < 12

	private fun barIcon(res: Int, click: (View) -> Unit): View = ImageView(this).apply {
		setImageResource(res)
		scaleType = ImageView.ScaleType.CENTER
		background = Ui.ripple(null, Ui.dpf(context, 20f))
		layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click(it) }
	}

	/** A text button in the dark bar; deco 1 underlines, 2 strikes through the letter. */
	private fun barText(s: String, deco: Int, click: () -> Unit): View =
		Ui.text(this, s, 16f, Color.WHITE, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			if (deco == 1) paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
			if (deco == 2) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
			background = Ui.ripple(null, Ui.dpf(context, 20f))
			layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 38f), Ui.dp(context, 42f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun barTextButton(s: String, icon: Int, click: (View) -> Unit): View = LinearLayout(this).apply {
		orientation = LinearLayout.HORIZONTAL
		gravity = Gravity.CENTER_VERTICAL
		setPadding(Ui.dp(context, 10f), 0, Ui.dp(context, 10f), 0)
		background = Ui.ripple(null, Ui.dpf(context, 20f))
		if (icon != 0) addView(ImageView(context).apply { setImageResource(icon) }, LinearLayout.LayoutParams(Ui.dp(context, 22f), Ui.dp(context, 22f)).apply { rightMargin = Ui.dp(context, 6f) })
		addView(Ui.text(context, s, 14.5f, Color.WHITE, Ui.SANS_MEDIUM))
		layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click(it) }
	}

	private fun selMore(anchor: View, text: Boolean) {
		val t = if (text) pages.selectionText() else pages.annotText()
		val sa = pages.selectedAnnot
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Share text")
		m.menu.add(0, 2, 1, "Search in this PDF")
		if (!text) m.menu.add(0, 3, 2, "Reply")
		if (!text && sa != null) m.menu.add(0, 4, 3, "Copy link to here")
		if (!text && sa != null && sa.second.isMarkup && (sa.second.contents.isNotBlank() || sa.second.pics > 0)) m.menu.add(0, 5, 4, "Show the note on the page")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> Images.shareText(this, t, cur?.title ?: "")
				2 -> { cur?.query = t.trim().take(120); pages.clearSelection(); openPanel(P_SEARCH); runSearch(cur?.query ?: "") }
				3 -> replySelected()
				4 -> { val (p, an) = pages.selectedAnnot ?: return@setOnMenuItemClickListener true; pages.clearSelection(); copyLink(p, an.rect.top) }
				5 -> showOnPage()
			}
			true
		}
		m.show()
	}

	private fun objMore(anchor: View) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		val o0 = an.obj ?: return
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, if (o0.solid) "See-through background" else "Solid background")
		if (o0.kind == Obj.CALLOUT) {
			m.menu.add(0, 2, 1, if (o0.hasTip) "Remove the pointer" else "Add a pointer")
			if (o0.hasTip) m.menu.add(0, 4, 2, if (o0.tipStyle == 1) "Pointer: arrowhead" else "Pointer: dot")
			m.menu.add(0, 5, 3, "Back to a note")
		}
		m.menu.add(0, 3, 4, "Add a picture")
		m.menu.add(0, 6, 5, "Copy link to here")
		m.setOnMenuItemClickListener { item ->
			val o = o0.copy()
			when (item.itemId) {
				1 -> { o.solid = !o.solid; Store.setLastSolid(this, if (o.kind == Obj.CALLOUT) "callout" else "textbox", o.solid) }
				2 -> if (o.hasTip) { o.tipX = Float.NaN; o.tipY = Float.NaN } else { o.tipX = o.box.left - 30f; o.tipY = o.box.bottom + 30f }
				4 -> { o.tipStyle = if (o.tipStyle == 1) 0 else 1; Store.setTipStyle(this, o.tipStyle) }
				5 -> { backToNote(); return@setOnMenuItemClickListener true }
				6 -> { pages.clearSelection(); copyLink(p, o.box.top); return@setOnMenuItemClickListener true }
				3 -> { pictureSource(anchor) { bm -> d.engine?.addPictures(p, an.id, listOf(Art.jpeg(bm))) { list, _ -> edited(d, p, list, "Picture added") } }; return@setOnMenuItemClickListener true }
			}
			d.engine?.updateObj(p, an.id, o) { list, nid -> edited(d, p, list, null, { n -> if (n != 0) pages.selectAnnotById(p, n) }, nid) }
			true
		}
		m.show()
	}

	private fun copy(t: String) {
		if (t.isEmpty()) { toast("No text here"); return }
		(getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Margin", t))
		toast("Copied")
	}

	private fun markup(type: Int, colourIndex: Int) {
		val d = cur ?: return
		val e = d.engine ?: return
		val sel = pages.selection ?: return
		val quads = pages.selectionQuads()
		if (quads.isEmpty()) return
		Store.setToolColour(this, "highlighter", colourIndex)
		pages.clearSelection()
		e.addMarkup(sel.page, type, quads, colours[colourIndex], null, null, emptyList()) { list, _ -> edited(d, sel.page, list, markLabel(type)) }
	}

	private fun recolour(col: Int) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		d.engine?.recolor(p, an.id, col) { list, nid -> edited(d, p, list, null, { n -> if (n != 0 && n != an.id) pages.selectAnnotById(p, n) }, nid) }
	}

	private fun switchType() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.switchType(p, an.id) { list, _ -> edited(d, p, list, "Changed") }
	}

	private fun deleteSelected() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.deleteAnnots(p, listOf(an.id)) { list, _ -> edited(d, p, list, "Deleted") }
	}

	private fun replySelected() {
		val (p, an) = pages.selectedAnnot ?: return
		openEditor(EditTarget.Reply(p, an.id), "")
	}

	/* ---------- new objects ---------- */

	/** A new callout pointing at (tipX, tipY): its box goes to the best free place nearby. */
	private fun newCallout(page: Int, tipX: Float, tipY: Float) {
		val area = pages.pageArea(page) ?: return
		pages.linesOf(page) { lines ->
			val best = Art.places(tipX, tipY, 110f, 22f, area, lines).firstOrNull() ?: RectF(tipX + 24f, tipY - 30f, tipX + 134f, tipY - 8f)
			newObj(page, Obj.CALLOUT, best, tipX, tipY)
		}
	}

	/** A callout made with one drag: from the point (tipX, tipY) to where the text goes (bx, by). */
	private fun newCalloutAt(page: Int, tipX: Float, tipY: Float, bx: Float, by: Float) {
		val box = if (bx >= tipX) RectF(bx, by - 11f, bx + 110f, by + 11f) else RectF(bx - 110f, by - 11f, bx, by + 11f)
		newObj(page, Obj.CALLOUT, box, tipX, tipY)
	}

	private fun newObj(page: Int, kind: Int, box: RectF, tipX: Float, tipY: Float) {
		val key = when (kind) { Obj.CALLOUT -> "callout"; Obj.TYPEWRITER -> "typewriter"; else -> "textbox" }
		val ll = Store.lineLook(this)
		val o = Obj(kind, box, tipX, tipY, if (kind == Obj.TYPEWRITER) Art.INK else colourFor("note"), Store.lastStyle(this, key) ?: TextStyle(),
			Store.lastSolid(this, key), if (kind == Obj.CALLOUT) Store.calloutDesign(this) else 0, tipStyle = ll[1],
			lineKind = ll[0], head = ll[2], lineW = ll[3], dashed = ll[4] == 1)
		openEditor(EditTarget.NewObj(page, o), "")
	}

	/** Stamps: the five built in, then your own (long-press to delete), then "+ New stamp". */
	private fun stampMenu(anchor: View, page: Int, x: Float, y: Float) {
		val c = this
		emptyPress = null
		hideSelBar()
		val all = ArrayList<Store.Stamp>()
		for ((l, col) in STAMPS) all.add(Store.Stamp(l, col, 0))
		val mine = Store.stamps(c)
		all.addAll(mine)
		var dlg: Dialog? = null
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var row: LinearLayout? = null
		fun place(s: Store.Stamp) {
			dlg?.dismiss()
			val d = cur ?: return
			val h = Store.stampH(c)
			val o = Obj(Obj.STAMP, RectF(x, y, x + h * 2.5f, y + h), color = s.colour, design = s.design, label = s.label)
			d.engine?.addObj(page, o, emptyList()) { list, id -> edited(d, page, list, "Stamp added", { n -> if (n != 0) pages.selectAnnotById(page, n) }, id) }
		}
		val tiles = all.size + 1
		for (k in 0 until tiles) {
			if (k % 3 == 0) { row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; box.addView(row) }
			val cell: View = if (k < all.size) {
				val s = all[k]
				ImageView(c).apply {
					setImageBitmap(stampPicture(s))
					scaleType = ImageView.ScaleType.CENTER_INSIDE
					setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f))
					background = Ui.ripple(Ui.round(Color.WHITE, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
					setOnClickListener { place(s) }
					if (k >= STAMPS.size) setOnLongClickListener {
						AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete this stamp?")
							.setMessage("Stamps already on pages stay.")
							.setPositiveButton("Delete") { _, _ -> Store.setStamps(c, Store.stamps(c).filter { it.label != s.label || it.colour != s.colour || it.design != s.design }); dlg?.dismiss(); stampMenu(anchor, page, x, y) }
							.setNegativeButton("Cancel", null).show()
						true
					}
				}
			} else Ui.text(c, "+ New stamp", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER
				background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT), Ui.dpf(c, 10f))
				setOnClickListener { dlg?.dismiss(); newStamp { s -> place(s) } }
			}
			row!!.addView(cell, LinearLayout.LayoutParams(0, Ui.dp(c, 56f), 1f).apply { setMargins(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f)) })
		}
		val left = (3 - tiles % 3) % 3
		for (k in 0 until left) row?.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
		if (mine.isNotEmpty()) box.addView(Ui.text(c, "Long-press one of your stamps to delete it. Select a stamp on the page and drag its corner to make it bigger or smaller.", 12f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 8f), 0, 0) })
		dlg = Sheets.bottom(this, "Stamps", ScrollView(c).apply { addView(box) })
	}

	private fun stampPicture(s: Store.Stamp): Bitmap {
		val o = Obj(Obj.STAMP, RectF(0f, 0f, 60f, 24f), color = s.colour, design = s.design, label = s.label)
		Art.fit(o)
		return Art.render(o, null, 240f).first
	}

	private val STAMP_SYMBOLS = arrayOf("", "✓", "★", "!", "?", "✗", "♥", "⚑", "☐", "➜", "☺")

	/** "+ New stamp": text, an optional symbol, colour and design, with a preview. */
	private fun newStamp(done: (Store.Stamp) -> Unit) {
		val c = this
		var symbol = ""
		var colour = 0xFFD7263D.toInt()
		var design = 0
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val preview = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_INSIDE; background = Ui.round(Ui.GROUND, Ui.dpf(c, 10f)); setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f)) }
		val text = EditText(c).apply { hint = "Text, e.g. EXAM (can be empty with a symbol)"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
		val syms = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		val shapes = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		fun label() = (if (symbol.isEmpty()) "" else symbol + (if (text.text.isBlank()) "" else " ")) + text.text.toString().trim()
		fun build() {
			val l = label()
			preview.setImageBitmap(if (l.isEmpty()) null else stampPicture(Store.Stamp(l, colour, design)))
			syms.removeAllViews()
			for (s in STAMP_SYMBOLS) syms.addView(toolText(if (s.isEmpty()) "None" else s, symbol == s) { symbol = s; build() }.apply { setTextColor(if (symbol == s) Ui.ACCENT else colour) })
			cols.removeAllViews()
			val list = colours.toMutableList(); for (x in intArrayOf(0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF2E9E5B.toInt(), Art.INK)) if (x !in list) list.add(x)
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 8f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Stamp colour", colour) { col -> colour = col; build() } } })
			shapes.removeAllViews()
			for ((k, n) in listOf("Box", "Text only", "Round").withIndex()) shapes.addView(toolText(n, design == k) { design = k; build() })
		}
		text.addTextChangedListener(object : android.text.TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: android.text.Editable?) { build() }
		})
		box.addView(preview, LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 64f)))
		box.addView(text)
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(syms) })
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(cols); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 4f)) })
		box.addView(shapes)
		build()
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("New stamp").setView(ScrollView(c).apply { addView(box) })
			.setPositiveButton("Save and place") { _, _ ->
				val l = label()
				if (l.isEmpty()) { toast("Write a text or choose a symbol"); return@setPositiveButton }
				val s = Store.Stamp(l, colour, design)
				val all = Store.stamps(c); all.add(s); Store.setStamps(c, all)
				done(s)
			}
			.setNegativeButton("Cancel", null).show()
	}

	private fun addPictureAt(page: Int, x: Float, y: Float, bm: Bitmap) {
		val d = cur ?: return
		val jpeg = Art.jpeg(bm)
		d.engine?.addPicture(page, x, y, jpeg, bm.width, bm.height) { list, id -> edited(d, page, list, "Picture added", { n -> if (n != 0) pages.selectAnnotById(page, n) }, id) }
	}

	/* ---------- pictures: where they come from, and seeing them ---------- */

	/** Asks where a picture should come from (last capture, clipboard, gallery, camera), then calls [done]. */
	private fun pictureSource(anchor: View, done: (Bitmap) -> Unit) {
		val m = PopupMenu(this, anchor)
		val clips = Clips.list(this)
		if (lastCapture != null || clips.isNotEmpty()) m.menu.add(0, 1, 0, "Last capture")
		if (clips.isNotEmpty()) m.menu.add(0, 5, 0, "Clips (" + clips.size + ")…")
		m.menu.add(0, 2, 1, "Paste from clipboard")
		m.menu.add(0, 3, 2, "Gallery")
		m.menu.add(0, 4, 3, "Camera")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> (lastCapture ?: clips.firstOrNull()?.let { Clips.load(it) })?.let { done(it) }
				5 -> clipsGrid(done)
				2 -> {
					val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
					val clip = cm.primaryClip
					var bm: Bitmap? = null
					if (clip != null) for (k in 0 until clip.itemCount) { val u = clip.getItemAt(k).uri ?: continue; bm = Art.load(this, u); if (bm != null) break }
					if (bm != null) done(bm) else toast("There is no picture in the clipboard. Use Copy after a capture, or copy a picture in another app.")
				}
				3 -> {
					pendingPicture = done
					val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
					try { startActivityForResult(i, REQ_GALLERY) } catch (_: Throwable) { toast("No gallery app") }
				}
				4 -> {
					pendingPicture = done
					val f = java.io.File(ShareProvider.dir(this), "camera-" + System.currentTimeMillis() + ".jpg")
					cameraFile = f
					val u = ShareProvider.uriFor(this, f)
					val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).putExtra(android.provider.MediaStore.EXTRA_OUTPUT, u)
						.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
					i.clipData = ClipData.newRawUri("", u)
					try { startActivityForResult(i, REQ_CAMERA) } catch (_: Throwable) { toast("No camera app") }
				}
			}
			true
		}
		m.show()
	}

	/** The last captures, to put into a note (any PDF). */
	private fun clipsGrid(done: (Bitmap) -> Unit) {
		val c = this
		val files = Clips.list(c)
		var dlg: Dialog? = null
		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 100f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 8f)
			verticalSpacing = Ui.dp(c, 8f)
		}
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = files.size
			override fun getItem(p: Int) = files[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val img = (cv as? ImageView) ?: ImageView(c).apply {
					scaleType = ImageView.ScaleType.CENTER_CROP
					background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f), 1, Ui.LINE)
					layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.dp(c, 100f))
				}
				img.setImageBitmap(Clips.load(files[p], 300))
				return img
			}
		}
		grid.setOnItemClickListener { _, _, p, _ -> dlg?.dismiss(); Clips.load(files[p])?.let { done(it) } ?: toast("Could not read that clip") }
		dlg = Sheets.bottom(this, "Clips", FrameLayout(c).apply { addView(grid, FrameLayout.LayoutParams(Ui.MATCH, minOf(Ui.dp(c, 420f), (resources.displayMetrics.heightPixels * 0.6f).toInt()))) })
	}

	private fun openPictures(page: Int, id: Int, start: Int) {
		val e = cur?.engine ?: return
		e.loadPictures(page, id) { list ->
			val bms = list.mapNotNull { Art.decode(it, 2400) }
			if (bms.isEmpty()) { toast("No picture found"); return@loadPictures }
			showViewer(bms, start.coerceIn(0, bms.size - 1))
		}
	}

	/** Pictures full screen, in a window of their own (nothing on the page can cover it). */
	private fun showViewer(bms: List<Bitmap>, start: Int) {
		val c = this
		if (bms.isEmpty()) return
		var index = start.coerceIn(0, bms.size - 1)
		val dlg = Dialog(c, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
		val holder = FrameLayout(c).apply { setBackgroundColor(0xFF0E0E0E.toInt()) }
		val img = ZoomImage(c)
		holder.addView(img, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		val counter = Ui.text(c, "", 15f, Color.WHITE, Ui.SANS_MEDIUM)
		fun show() { img.bitmap = bms[index]; counter.text = if (bms.size > 1) (index + 1).toString() + " / " + bms.size else "" }
		img.onSwipe = { dir -> val n = (index + dir).coerceIn(0, bms.size - 1); if (n != index) { index = n; show() } }
		val top = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 12f), Ui.dp(c, 8f), 0) }
		top.addView(counter, Ui.lp(0, Ui.WRAP, 1f))
		top.addView(barIcon(R.drawable.ic_close_w) { dlg.dismiss() })
		holder.addView(top, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.TOP))
		val bar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 24f))
			setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0)
		}
		bar.addView(barTextButton("Share", R.drawable.ic_share_w) { Images.share(this, bms[index]) })
		bar.addView(barTextButton("Copy", R.drawable.ic_copy) { Images.copy(this, bms[index]) })
		bar.addView(barTextButton("Save", R.drawable.ic_camera_w) { savePicture(bms[index]) })
		holder.addView(bar, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 50f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 24f) })
		// The note's card and bar stay hidden while the pictures are open.
		selBar.visibility = View.GONE
		noteCard.visibility = View.GONE
		dlg.setContentView(holder)
		dlg.setOnDismissListener { selBar.tag = null; updateSelBar() }
		dlg.show()
		show()
	}


	private fun savePicture(bm: Bitmap) {
		if (!Images.saveToGallery(this, bm)) pendingImage = bm
	}

	/* ---------- attachments ---------- */

	private fun pickAttachment() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
		try { startActivityForResult(i, REQ_ATTACH) } catch (_: Throwable) { toast("No file picker") }
	}

	private fun openAttachment(share: Boolean) {
		val e = cur?.engine ?: return
		val (p, an) = pages.selectedAnnot ?: return
		e.openAttachment(p, an.id) { f ->
			if (f == null) { toast("Could not open the file. More → Open log has details."); return@openAttachment }
			val u = ShareProvider.uriFor(this, f)
			val mime = contentResolver.getType(u) ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
			val i = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, u)
			else Intent(Intent.ACTION_VIEW).setDataAndType(u, mime)
			i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			try { startActivity(if (share) Intent.createChooser(i, "Share file") else i) } catch (_: Throwable) { toast("No app can open " + f.name) }
		}
	}

	/* ---------- the text designer (notes in a panel; callouts and text boxes on the page) ---------- */

	private fun editSelected() {
		val (p, an) = pages.selectedAnnot ?: return
		openEditor(EditTarget.Existing(p, an), an.text)
	}

	private fun targetObjKind(t: EditTarget?): Int = when (t) {
		is EditTarget.NewObj -> t.o.kind
		is EditTarget.Existing -> t.an.obj?.kind ?: -1
		else -> -1
	}

	private fun targetIsNote(t: EditTarget?) = t is EditTarget.NewNote || (t is EditTarget.Existing && t.an.isNote)

	private fun styleKey(t: EditTarget?) = when (targetObjKind(t)) { Obj.CALLOUT -> "callout"; Obj.TEXTBOX -> "textbox"; Obj.TYPEWRITER -> "typewriter"; else -> "note" }

	private fun curEdit(): RichEdit = if (inline != null) inlineText else editorText
	private fun curK(): Float = if (inline != null) inlineK else panelK

	private fun faceOf(st: TextStyle): Typeface = Typeface.create(Art.family(st.font), (if (st.bold) Typeface.BOLD else 0) or (if (st.italic) Typeface.ITALIC else 0))

	/** The editor's base look (the parts with their own style keep it). */
	private fun applyBase(et: EditText, k: Float) {
		et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, edStyle.pt * k)
		et.setTextColor(edStyle.color)
		et.typeface = faceOf(edStyle)
	}

	private fun openEditor(t: EditTarget, text: String) {
		if (editor.visibility == View.VISIBLE) closeEditor(false)
		editTarget = t
		emptyPress = null
		hideSelBar()
		edNewPics.clear(); edOldPics.clear(); edRemoved.clear()
		edNewFiles.clear(); edOldFiles.clear(); edRemovedFiles.clear()
		edStyle = Store.lastStyle(this, styleKey(t)) ?: TextStyle()
		edIcon = "Note"; edCat = ""; edNoteColour = colourFor("note"); edNoteSize = Store.noteSize(this)
		edLink = null; edLinkChanged = false; edShowMore = false
		edDesign = Store.calloutDesign(this)
		edSolid = Store.lastSolid(this, styleKey(t))
		when (t) {
			is EditTarget.Existing -> {
				val an = t.an
				edStyle = (an.obj?.style ?: an.style ?: TextStyle()).copy()
				edIcon = an.icon.ifEmpty { "Note" }
				edCat = an.cat
				edNoteColour = an.color
				if (an.isNote) edNoteSize = Math.round(an.rect.width()).coerceIn(10, 72)
				edLink = an.link
				edOldFiles.addAll(an.files)
				an.obj?.let { edDesign = it.design; edSolid = it.solid }
				if (an.pics > 0 && !an.isPicture) cur?.engine?.loadPictures(t.page, an.id) { list ->
					if (editTarget !== t) return@loadPictures
					for (b in list) edOldPics.add(Art.decode(b, 240))
					fillEditorAttach()
				}
			}
			is EditTarget.NewObj -> { edStyle = t.o.style.copy(); edDesign = t.o.design; edSolid = t.o.solid }
			is EditTarget.NewNote -> edNoteColour = t.colour
			else -> { }
		}
		val kind = targetObjKind(t)
		if (kind == Obj.CALLOUT || kind == Obj.TEXTBOX || kind == Obj.TYPEWRITER) { startInline(t, text); return }
		editorTitle.text = when (t) {
			is EditTarget.HighlightNote -> "Note on the highlight"
			is EditTarget.NewNote -> "New note"
			is EditTarget.Reply -> "Reply"
			is EditTarget.Existing -> "Edit note"
			else -> "Note"
		}
		editorTitle.visibility = View.VISIBLE
		editorText.visibility = View.VISIBLE
		editorButtons.visibility = View.VISIBLE
		applyBase(editorText, panelK)
		editorText.setText(edStyle.spanned(text, panelK))
		editorText.setSelection(editorText.text.length)
		fillEditorTools()
		fillEditorAttach()
		editor.visibility = View.VISIBLE
		positionEditor()
		editorText.requestFocus()
		editorText.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(editorText, 0) }, 120)
	}

	/** The editor sits just above the keyboard. */
	private fun positionEditor() {
		val lp = editor.layoutParams as FrameLayout.LayoutParams
		val m = Ui.dp(this, 8f)
		if (lp.bottomMargin != m) { lp.bottomMargin = m; editor.layoutParams = lp }
	}

	private fun onKeyboard() {
		if (editor.visibility == View.VISIBLE) { positionEditor(); editor.post { layoutInline() } }
	}

	/* ----- writing on the page ----- */

	private var inlineGrowLeft = false
	private var inlineMinW = 40f
	private var inlineBusy = false

	private fun startInline(t: EditTarget, text: String) {
		val page: Int
		val o: Obj
		when (t) {
			is EditTarget.NewObj -> { page = t.page; o = t.o.copy() }
			is EditTarget.Existing -> { page = t.page; o = t.an.obj?.copy() ?: return }
			else -> return
		}
		o.style = edStyle; o.design = edDesign; o.solid = edSolid; o.text = text
		inline = Pair(page, o)
		inlineExisting = if (t is EditTarget.Existing) t.an.id else 0
		if (inlineExisting != 0) applyFilter()
		inlineK = pages.screenScale(page)
		inlineGrowLeft = o.hasTip && o.box.right <= o.tipX + 1f
		inlineMinW = if (inlineExisting != 0) o.box.width() else 40f
		inlineBusy = true
		applyBase(inlineText, inlineK)
		inlineText.setText(edStyle.spanned(text, inlineK))
		inlineText.setSelection(inlineText.text.length)
		inlineBusy = false
		inlineText.visibility = View.VISIBLE
		pages.previewText = false
		inlineChanged()
		editorTitle.visibility = View.GONE
		editorText.visibility = View.GONE
		editorButtons.visibility = View.GONE
		fillEditorTools()
		fillEditorAttach()
		editor.visibility = View.VISIBLE
		positionEditor()
		inlineText.requestFocus()
		inlineText.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(inlineText, 0) }, 120)
	}

	private fun inlineMaxW(page: Int, o: Obj): Float {
		val area = pages.pageArea(page) ?: return 200f
		val lim = maxOf(inlineMinW, area.width() * 0.4f)
		val room = if (inlineGrowLeft) o.box.right - area.left - 6f else area.right - 6f - o.box.left
		return maxOf(40f, minOf(lim, room))
	}

	/** The text changed: the box takes the text's size, the frame is drawn again under the text. */
	private fun inlineChanged() {
		if (inlineBusy) return
		val (page, o) = inline ?: return
		o.text = inlineText.text.toString()
		o.style = TextStyle.fromSpanned(inlineText.text, edStyle)
		o.design = edDesign; o.solid = edSolid
		o.pics = edOldPics.indices.count { it !in edRemoved } + edNewPics.size
		val right = o.box.right
		Art.autoSize(o, minOf(inlineMinW, inlineMaxW(page, o)), inlineMaxW(page, o))
		if (inlineGrowLeft) o.box.offset(right - o.box.right, 0f)
		pages.editPreview = Pair(page, o)
		layoutInline()
	}

	/** Puts the text field exactly over the box on the screen, and keeps it above the keyboard. */
	private fun layoutInline() {
		val (page, o) = inline ?: return
		if (inlineBusy) return
		val k = pages.screenScale(page)
		if (Math.abs(k - inlineK) > 0.001f) {
			// Zoomed: the text is drawn at the new size.
			inlineK = k
			val st = TextStyle.fromSpanned(inlineText.text, edStyle)
			val a = inlineText.selectionStart; val b = inlineText.selectionEnd
			val txt = inlineText.text.toString()
			inlineBusy = true
			applyBase(inlineText, k)
			inlineText.setText(st.spanned(txt, k))
			if (a >= 0 && b <= txt.length) inlineText.setSelection(a, b)
			inlineBusy = false
		}
		val r = pages.toScreen(page, o.box)
		// Keep the box between the top bar and the editor above the keyboard.
		// The screen above the keyboard (the window gets shorter while it is open).
		val visible = root.height - root.paddingTop - root.paddingBottom
		val editorTop = visible - (if (editor.height > 0) editor.height else Ui.dp(this, 120f)) - Ui.dp(this, 16f)
		val topLimit = (if (barsShown) topWrap.bottom else 0) + Ui.dp(this, 8f)
		var ty = 0f
		if (r.bottom > editorTop) ty = editorTop - r.bottom
		if (r.top + ty < topLimit) ty = topLimit - r.top
		ty = minOf(0f, ty)
		if (Math.abs(pages.translationY - ty) > 1f) pages.translationY = ty
		r.offset(0f, ty)
		val pad = (Art.textInset(o) * k).toInt()
		val lp = inlineText.layoutParams as FrameLayout.LayoutParams
		val w = maxOf(r.width().toInt(), Ui.dp(this, 24f))
		val h = maxOf(r.height().toInt() + pad, Ui.dp(this, 20f))
		if (lp.leftMargin != r.left.toInt() || lp.topMargin != r.top.toInt() || lp.width != w || lp.height != h) {
			lp.leftMargin = r.left.toInt(); lp.topMargin = r.top.toInt(); lp.width = w; lp.height = h
			inlineText.layoutParams = lp
		}
		if (inlineText.paddingLeft != pad || inlineText.paddingTop != pad) inlineText.setPadding(pad, pad, pad, 0)
	}

	private fun endInline() {
		inline = null
		inlineText.visibility = View.GONE
		pages.translationY = 0f
	}

	/* ----- the tools: colour, size, B, I, U, S, Highlight, pictures, files, link ----- */

	/** Colour, bold, italic, size, underline, strike, highlight where the cursor (or selection start) is.
	 *  Indices: 0 colour, 1 bold, 2 italic, 3 pt, 4 underline, 5 strike, 6 highlight. */
	private fun effective(): IntArray {
		val et = curEdit()
		val a = et.selectionStart; val b = et.selectionEnd
		val e = et.text
		if (e == null || a < 0 || b <= a) return intArrayOf(edStyle.color, if (edStyle.bold) 1 else 0, if (edStyle.italic) 1 else 0, edStyle.pt, 0, 0, 0)
		return TextStyle.fromSpanned(e, edStyle).at(a)
	}

	private fun copySpan(sp: Any): Any = when (sp) {
		is ColSpan -> ColSpan(sp.c)
		is BoldSpan -> BoldSpan(sp.on)
		is ItalSpan -> ItalSpan(sp.on)
		is PtSpan -> PtSpan(sp.pt, sp.k)
		is UnderlineSpan -> UnderlineSpan(sp.on)
		is StrikeSpan -> StrikeSpan(sp.on)
		is HighlightSpan -> HighlightSpan(sp.c)
		else -> sp
	}

	/** Sets colour ('c'), bold ('b'), italic ('i'), size ('p'), underline ('u'), strike ('s') or highlight ('h'). */
	private fun setAttr(type: Char, v: Int) {
		val et = curEdit()
		val e = et.text ?: return
		val a = et.selectionStart; val b = et.selectionEnd
		if (a >= 0 && b > a) {
			val cls: Class<*> = when (type) {
				'c' -> ColSpan::class.java
				'b' -> BoldSpan::class.java
				'i' -> ItalSpan::class.java
				'u' -> UnderlineSpan::class.java
				's' -> StrikeSpan::class.java
				'h' -> HighlightSpan::class.java
				else -> PtSpan::class.java
			}
			for (sp in e.getSpans(a, b, cls)) {
				val s0 = e.getSpanStart(sp); val e0 = e.getSpanEnd(sp)
				e.removeSpan(sp)
				if (s0 < a) e.setSpan(copySpan(sp), s0, a, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
				if (e0 > b) e.setSpan(copySpan(sp), b, e0, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
			}
			val span: Any = when (type) {
				'c' -> ColSpan(v)
				'b' -> BoldSpan(v == 1)
				'i' -> ItalSpan(v == 1)
				'u' -> UnderlineSpan(v == 1)
				's' -> StrikeSpan(v == 1)
				'h' -> HighlightSpan(v)
				else -> PtSpan(v, curK())
			}
			e.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
		} else {
			when (type) {
				'c' -> edStyle.color = v
				'b' -> edStyle.bold = v == 1
				'i' -> edStyle.italic = v == 1
				'p' -> edStyle.pt = v
				// underline / strike / highlight only apply to selection for now
			}
			if (type == 'c' || type == 'b' || type == 'i' || type == 'p') applyBase(et, curK())
		}
		inlineChanged()
		fillEditorTools()
	}

	private fun toolText(s: String, on: Boolean, click: (View) -> Unit): TextView =
		Ui.text(this, s, 14f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(context, 10f), Ui.dp(context, 10f), Ui.dp(context, 10f), Ui.dp(context, 10f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 10f))
			isClickable = true
			setOnClickListener { click(it) }
		}

	private var shownEff = IntArray(0)

	/** The cursor moved: show the style there (only rebuilt when it differs). */
	private fun toolsIfChanged() {
		if (editTarget == null) return
		if (!effective().contentEquals(shownEff)) fillEditorTools()
	}

	private fun fillEditorTools() {
		val c = this
		val t = editTarget ?: return
		shownEff = effective()
		editorTools.removeAllViews()
		editorExtra.removeAllViews()
		if (t is EditTarget.Reply) { editorTools.visibility = View.GONE; editorExtra.visibility = View.GONE; return }
		editorTools.visibility = View.VISIBLE
		val eff = effective()
		val kind = targetObjKind(t)
		// Text colour: "A" over a bar in the colour.
		editorTools.addView(LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			background = Ui.ripple(null, Ui.dpf(c, 10f))
			addView(Ui.text(c, "A", 17f, Ui.INK, Ui.SANS_MEDIUM).apply { gravity = Gravity.CENTER })
			addView(View(c).apply { background = Ui.round(eff[0], Ui.dpf(c, 2f), 1, Ui.LINE) }, LinearLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 4f)))
			isClickable = true
			setOnClickListener { v -> colourPalette(v, eff[0]) }
		})
		editorTools.addView(sep())
		// Size in points.
		editorTools.addView(toolText("−", false) { setAttr('p', PT_SIZES.lastOrNull { it < eff[3] } ?: maxOf(4, eff[3] - 1)) })
		editorTools.addView(toolText(eff[3].toString() + " pt", false) { v -> sizeMenu(v, eff[3]) }.apply { minWidth = Ui.dp(c, 52f) })
		editorTools.addView(toolText("+", false) { setAttr('p', PT_SIZES.firstOrNull { it > eff[3] } ?: minOf(96, eff[3] + 1)) })
		editorTools.addView(sep())
		editorTools.addView(toolText("B", eff[1] == 1) { setAttr('b', if (eff[1] == 1) 0 else 1) }.apply { setTypeface(Ui.SANS, Typeface.BOLD) })
		editorTools.addView(toolText("I", eff[2] == 1) { setAttr('i', if (eff[2] == 1) 0 else 1) }.apply { setTypeface(Ui.SANS, Typeface.ITALIC) })
		editorTools.addView(toolText("U", (eff.getOrNull(4) ?: 0) == 1) { setAttr('u', if ((eff.getOrNull(4) ?: 0) == 1) 0 else 1) })
		editorTools.addView(toolText("S", (eff.getOrNull(5) ?: 0) == 1) { setAttr('s', if ((eff.getOrNull(5) ?: 0) == 1) 0 else 1) })
		// Highlight: cycle the 4 Settings colours, or clear
		val hl = eff.getOrNull(6) ?: 0
		val cols = Store.colours(c)
		editorTools.addView(toolText("H", hl != 0) {
			val next = when {
				hl == 0 -> cols[0]
				hl == cols[0] -> cols[1]
				hl == cols[1] -> cols[2]
				hl == cols[2] -> cols[3]
				else -> 0
			}
			setAttr('h', next)
		}.apply {
			if (hl != 0) setBackgroundColor((hl and 0x00FFFFFF) or 0x66000000)
		})
		editorTools.addView(sep())
		if (kind != Obj.TYPEWRITER) {
			editorTools.addView(stripIcon(R.drawable.ic_image, false) { pictureSource(editorTools) { bm -> edNewPics.add(bm); fillEditorAttach(); inlineChanged() } })
			if (kind < 0) editorTools.addView(stripIcon(R.drawable.ic_attach, false) { pickNoteFile() })
			editorTools.addView(stripIcon(R.drawable.ic_link, edLink != null) { linkMenu(editorTools) })
		}
		if (inline != null) {
			if (kind == Obj.CALLOUT || kind == Obj.TEXTBOX || kind == Obj.TYPEWRITER) editorTools.addView(stripIcon(R.drawable.ic_more, edShowMore) { edShowMore = !edShowMore; fillEditorTools() })
			editorTools.addView(sep())
			editorTools.addView(stripIcon(R.drawable.ic_close, false) { closeEditor(false) })
			editorTools.addView(toolText("Done", true) { closeEditor(true) })
		}
		// More rows: kinds of sticky note, or (⋯) the look of a callout or text box.
		editorExtra.removeAllViews()
		editorExtra.visibility = View.GONE
		fun row(title: String? = null): LinearLayout {
			val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
			if (title != null) r.addView(Ui.text(c, title, 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, Ui.dp(c, 8f), 0) })
			editorExtra.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(r); setPadding(0, Ui.dp(c, 3f), 0, Ui.dp(c, 3f)) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			editorExtra.visibility = View.VISIBLE
			return r
		}
		if (targetIsNote(t)) {
			val r = row()
			for ((k, name) in NOTE_ICONS.withIndex()) r.addView(noteChip(NOTE_ICON_RES[k], name, null, edCat.isEmpty() && edIcon == name) { edIcon = name; edCat = ""; fillEditorTools() })
			val cats = Store.noteCats(c)
			for (cat in cats) r.addView(noteChip(iconRes(cat.icon), cat.name, cat.colour, edCat == cat.name, {
				AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete the kind “" + cat.name + "”?")
					.setMessage("Notes of this kind stay as they are.")
					.setPositiveButton("Delete") { _, _ -> Store.setNoteCats(c, Store.noteCats(c).filter { it.name != cat.name }); if (edCat == cat.name) edCat = ""; fillEditorTools() }
					.setNegativeButton("Cancel", null).show()
			}) { edIcon = cat.icon; edCat = cat.name; edNoteColour = cat.colour; fillEditorTools() })
			r.addView(toolText("+ New", false) { newNoteKind() })
			r.addView(sep())
			// Icon size: S standard (20 pt), M, L. The corner handle on the page sets any size.
			for ((lbl, sz) in listOf(Pair("S", 20), Pair("M", 28), Pair("L", 40))) r.addView(toolText(lbl, edNoteSize == sz) { edNoteSize = sz; fillEditorTools() })
			return
		}
		val o = inline?.second
		if (inline == null || !edShowMore || o == null) return
		fun redo() { inlineChanged(); fillEditorTools() }
		if (kind == Obj.CALLOUT) {
			// One tap: a whole style. Your own styles: long-press to delete.
			val r1 = row("Style")
			val mine = Store.presets(c)
			for (pr in Store.PRESETS_BUILTIN + mine) r1.addView(toolText(pr.name, false) { applyPreset(pr) }.apply {
				if (pr in mine) setOnLongClickListener {
					AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete the style “" + pr.name + "”?")
						.setPositiveButton("Delete") { _, _ -> Store.setPresets(c, Store.presets(c).filter { it.name != pr.name }); fillEditorTools() }
						.setNegativeButton("Cancel", null).show()
					true
				}
			})
			r1.addView(toolText("+ Save style", false) { savePreset() })
			// Designs, drawn as they will look.
			val r2 = row()
			for (i in Obj.CHOICES) {
				val sample = Obj(Obj.CALLOUT, RectF(26f, 6f, 74f, 22f), 6f, 36f, o.color, TextStyle(pt = 7, font = edStyle.font), edSolid, i, text = Obj.DESIGNS[i],
					lineKind = o.lineKind, tipStyle = o.tipStyle, head = o.head, lineW = o.lineW, dashed = o.dashed)
				val bm = Art.render(sample, null, 200f).first
				r2.addView(ImageView(c).apply {
					setImageBitmap(bm)
					scaleType = ImageView.ScaleType.FIT_CENTER
					val on = edDesign == i
					background = Ui.ripple(Ui.round(Color.WHITE, Ui.dpf(c, 8f), Ui.dp(c, if (on) 2f else 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 8f))
					setPadding(Ui.dp(c, 4f), Ui.dp(c, 2f), Ui.dp(c, 4f), Ui.dp(c, 2f))
					setOnClickListener { edDesign = i; redo() }
				}, LinearLayout.LayoutParams(Ui.dp(c, 80f), Ui.dp(c, 50f)).apply { rightMargin = Ui.dp(c, 6f) })
			}
		}
		val r3 = row()
		if (kind != Obj.TYPEWRITER) {
			r3.addView(stripText("See-through", !edSolid) { edSolid = false; redo() })
			r3.addView(stripText("Solid", edSolid) { edSolid = true; redo() })
			r3.addView(sep())
		}
		r3.addView(Ui.text(c, "Font", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 6f), 0) })
		for ((k, n) in listOf("Sans", "Comic", "Serif").withIndex()) r3.addView(toolText(n, edStyle.font == k) {
			edStyle.font = k; applyBase(inlineText, inlineK); redo()
		}.apply { typeface = Art.family(k) })
		if (kind == Obj.CALLOUT && o.hasTip && !o.bubbly) {
			val r4 = row("Line")
			for ((k, n) in listOf("Straight", "Curved", "Elbow").withIndex()) r4.addView(toolText(n, o.lineKind == k) { o.lineKind = k; if (k != 1) { o.cx = Float.NaN; o.cy = Float.NaN }; redo() })
			r4.addView(toolText("- - -", o.dashed) { o.dashed = !o.dashed; redo() })
			r4.addView(sep())
			for ((k, n) in listOf("Thin", "Normal", "Bold").withIndex()) r4.addView(toolText(n, o.lineW == k) { o.lineW = k; redo() })
			val r5 = row("End")
			for ((k, n) in listOf("▶ Arrow", "> Open", "● Dot", "None").withIndex()) r5.addView(toolText(n, o.tipStyle == k) { o.tipStyle = k; redo() })
			r5.addView(sep())
			for ((k, n) in listOf("S", "M", "L").withIndex()) r5.addView(toolText(n, o.head == k) { o.head = k; redo() })
		} else if (kind == Obj.CALLOUT && o.hasTip) {
			val r4 = row("Tail")
			for ((k, n) in listOf("Straight", "Curved").withIndex()) r4.addView(toolText(n, (o.lineKind == 1) == (k == 1)) { o.lineKind = k; if (k == 0) { o.cx = Float.NaN; o.cy = Float.NaN }; redo() })
			r4.addView(sep())
			for ((k, n) in listOf("Thin", "Normal", "Bold").withIndex()) r4.addView(toolText(n, o.lineW == k) { o.lineW = k; redo() })
		}
		if (kind == Obj.CALLOUT) {
			val r6 = row("Label")
			r6.addView(toolText("None", o.tag.isEmpty()) { o.tag = ""; o.tagColor = 0; redo() })
			val tags = Store.tags(c)
			for (tg in tags) r6.addView(noteChip(R.drawable.ic_note, tg.name, tg.colour, o.tag == tg.name, {
				AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete the label “" + tg.name + "”?")
					.setMessage("Callouts that have it keep it.")
					.setPositiveButton("Delete") { _, _ -> Store.setTags(c, Store.tags(c).filter { it.name != tg.name }); fillEditorTools() }
					.setNegativeButton("Cancel", null).show()
			}) { o.tag = tg.name; o.tagColor = tg.colour; redo() }.apply { (this as LinearLayout).getChildAt(0).visibility = View.GONE })
			r6.addView(toolText("+ New", false) { newTag() })
		}
	}

	/** One tap: design, colour, font, line and label of a style. */
	private fun applyPreset(pr: Store.Preset) {
		val o = inline?.second ?: return
		edDesign = pr.design; edSolid = pr.solid
		edStyle.font = pr.font
		o.color = pr.colour
		o.lineKind = pr.lineKind; o.cx = Float.NaN; o.cy = Float.NaN
		o.tipStyle = pr.tipStyle; o.head = pr.head; o.lineW = pr.lineW; o.dashed = pr.dashed
		o.tag = pr.tag; o.tagColor = pr.tagColour
		applyBase(inlineText, inlineK)
		inlineChanged()
		fillEditorTools()
	}

	/** "+ Save style": keeps this callout's look under a name. */
	private fun savePreset() {
		val o = inline?.second ?: return
		val c = this
		val e = EditText(c).apply { hint = "Name, e.g. Anatomy"; setSingleLine() }
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Save this style").setView(FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) })
			.setPositiveButton("Save") { _, _ ->
				val n = e.text.toString().trim()
				if (n.isEmpty()) return@setPositiveButton
				val l = Store.presets(c).filter { it.name != n }.toMutableList()
				l.add(Store.Preset(n, edDesign, o.color, edStyle.font, o.lineKind, o.tipStyle, o.head, o.lineW, o.dashed, edSolid, o.tag, o.tagColor))
				Store.setPresets(c, l)
				fillEditorTools()
			}
			.setNegativeButton("Cancel", null).show()
	}

	/** "+ New" label: a name and a colour. */
	private fun newTag() {
		val c = this
		var colour = 0xFFD7263D.toInt()
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val name = EditText(c).apply { hint = "Label, e.g. Viva"; setSingleLine() }
		box.addView(name)
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		fun build() {
			cols.removeAllViews()
			val list = mutableListOf(0xFF1E5EFF.toInt(), 0xFFD7263D.toInt(), 0xFFE08A00.toInt(), 0xFF2E9E5B.toInt(), 0xFF7C3AED.toInt(), 0xFF6B6B6B.toInt())
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 8f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Label colour", colour) { col -> colour = col; build() } } })
		}
		build()
		box.addView(cols)
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("New label").setView(box)
			.setPositiveButton("Add") { _, _ ->
				val n = name.text.toString().trim()
				if (n.isEmpty()) return@setPositiveButton
				val l = Store.tags(c).filter { it.name != n }.toMutableList(); l.add(Store.Tag(n, colour)); Store.setTags(c, l)
				inline?.second?.let { it.tag = n; it.tagColor = colour; inlineChanged() }
				fillEditorTools()
			}
			.setNegativeButton("Cancel", null).show()
	}


	private fun noteChip(icon: Int, label: String, colour: Int?, on: Boolean, longClick: (() -> Unit)? = null, click: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 7f), Ui.dp(c, 12f), Ui.dp(c, 7f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK) }, LinearLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 18f)).apply { rightMargin = Ui.dp(c, 6f) })
			if (colour != null) addView(View(c).apply { background = Ui.round(colour, Ui.dpf(c, 5f)) }, LinearLayout.LayoutParams(Ui.dp(c, 10f), Ui.dp(c, 10f)).apply { rightMargin = Ui.dp(c, 6f) })
			addView(Ui.text(c, label, 13f, if (on) Ui.ACCENT else Ui.INK))
			isClickable = true
			setOnClickListener { click() }
			if (longClick != null) setOnLongClickListener { longClick(); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
	}

	/** "+ New": the user's own kind of sticky note (name, icon, colour), for every PDF. */
	private fun newNoteKind() {
		val c = this
		var icon = "Note"
		var colour = colours[0]
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val name = EditText(c).apply { hint = "Name, e.g. Exam or Ask sir"; setSingleLine() }
		box.addView(name)
		val icons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		fun build() {
			icons.removeAllViews()
			for ((k, n) in NOTE_ICONS.withIndex()) icons.addView(ImageView(c).apply {
				setImageResource(NOTE_ICON_RES[k])
				val on = icon == n
				imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK)
				scaleType = ImageView.ScaleType.CENTER
				background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f)) else Ui.ripple(null, Ui.dpf(c, 10f))
				setOnClickListener { icon = n; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 40f), Ui.dp(c, 40f)))
			cols.removeAllViews()
			val list = colours.toMutableList()
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 10f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Note colour", colour) { col -> colour = col; build() } } })
		}
		build()
		box.addView(icons)
		box.addView(cols)
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("New kind of note").setView(box)
			.setPositiveButton("Add") { _, _ ->
				val n = name.text.toString().trim()
				if (n.isEmpty()) return@setPositiveButton
				val l = Store.noteCats(c).filter { it.name != n }.toMutableList()
				l.add(Store.NoteCat(n, icon, colour))
				Store.setNoteCats(c, l)
				edIcon = icon; edCat = n; edNoteColour = colour
				fillEditorTools()
			}
			.setNegativeButton("Cancel", null).show()
	}

	/** The text colours: black, grey, the four colours, red, blue, green, purple, your own; + adds one. */
	private fun colourPalette(anchor: View, current: Int) {
		val c = this
		val row = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 8f), Ui.dp(c, 10f), Ui.dp(c, 8f))
		}
		val holder = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row); background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE); elevation = Ui.dpf(c, 8f) }
		val pw = android.widget.PopupWindow(holder, minOf(root.width - Ui.dp(c, 24f), Ui.dp(c, 560f)), Ui.WRAP, false).apply { isOutsideTouchable = true; elevation = Ui.dpf(c, 8f) }
		val mine = Store.textColours(c)
		val all = ArrayList<Int>()
		all.add(TEXT_COLOURS[0]); all.add(TEXT_COLOURS[1]); for (x in colours) all.add(x); for (k in 2 until TEXT_COLOURS.size) all.add(TEXT_COLOURS[k])
		for (x in mine) if (x !in all) all.add(x)
		for (col in all) row.addView(View(c).apply {
			val on = sameColour(col, current)
			background = Ui.ripple(Ui.round(col, Ui.dpf(c, 15f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 15f))
			isClickable = true
			setOnClickListener { pw.dismiss(); setAttr('c', col) }
			if (col in mine) setOnLongClickListener { Store.setTextColours(c, Store.textColours(c).filter { it != col }); pw.dismiss(); toast("Colour removed"); true }
		}, LinearLayout.LayoutParams(Ui.dp(c, 30f), Ui.dp(c, 30f)).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		row.addView(Ui.text(c, "+", 20f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 8f), 0)
			setOnClickListener {
				pw.dismiss()
				Sheets.pickColour(c, "Text colour", current) { col ->
					val l = Store.textColours(c).filter { it != col }.toMutableList(); l.add(col)
					Store.setTextColours(c, l.takeLast(8))
					setAttr('c', col)
				}
			}
		})
		val loc = IntArray(2)
		editor.getLocationInWindow(loc)
		val rl = IntArray(2)
		root.getLocationInWindow(rl)
		pw.showAtLocation(root, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, maxOf(0, loc[1] - Ui.dp(c, 58f)))
	}

	private fun sizeMenu(anchor: View, current: Int) {
		val m = PopupMenu(this, anchor)
		for ((k, pt) in PT_SIZES.withIndex()) m.menu.add(0, k, k, (if (pt == current) "✓ " else "") + pt + " pt")
		m.setOnMenuItemClickListener { item -> setAttr('p', PT_SIZES[item.itemId]); true }
		m.show()
	}

	/** Link: paste a copied place link or web address, type a web address, or remove the link. */
	private fun linkMenu(anchor: View) {
		val c = this
		val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
		val clip = try { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString() } catch (_: Throwable) { null }
		val pasted = NoteLink.fromClip(clip)
		val m = PopupMenu(c, anchor)
		if (pasted != null) m.menu.add(0, 1, 0, "Paste link: " + pasted.chip(cur?.book?.key))
		else m.menu.add(0, 9, 0, "Copy a link first (long-press → Copy link)").isEnabled = false
		m.menu.add(0, 2, 1, "Website address…")
		if (edLink != null) m.menu.add(0, 3, 2, "Remove the link")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> { edLink = pasted; edLinkChanged = true; fillEditorAttach(); fillEditorTools() }
				2 -> {
					val e = EditText(c).apply { hint = "https://"; setSingleLine(); inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI; setText(if (edLink?.isWeb == true) edLink?.url else "") }
					val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
					AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Link to a website").setView(pad)
						.setPositiveButton("OK") { _, _ ->
							var u = e.text.toString().trim()
							if (u.isNotEmpty()) {
								if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
								edLink = NoteLink('u', url = u); edLinkChanged = true; fillEditorAttach(); fillEditorTools()
							}
						}
						.setNegativeButton("Cancel", null).show()
				}
				3 -> { edLink = null; edLinkChanged = true; fillEditorAttach(); fillEditorTools() }
			}
			true
		}
		m.show()
	}

	private fun pickNoteFile() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
		try { startActivityForResult(i, REQ_NOTE_FILE) } catch (_: Throwable) { toast("No file picker") }
	}

	private fun fillEditorAttach() {
		fillEditorPics()
		val c = this
		editorLinks.removeAllViews()
		fun chip(icon: Int, label: String, remove: () -> Unit) = editorLinks.addView(LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.GROUND, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 3f), Ui.dp(c, 2f), Ui.dp(c, 3f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 16f), Ui.dp(c, 16f)).apply { rightMargin = Ui.dp(c, 5f) })
			addView(Ui.text(c, label, 13f, Ui.INK).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 200f) })
			addView(ImageView(c).apply { setImageResource(R.drawable.ic_close_s); scaleType = ImageView.ScaleType.CENTER; setOnClickListener { remove() } }, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)))
		}, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) })
		for ((k, n) in edOldFiles.withIndex()) if (k !in edRemovedFiles) chip(R.drawable.ic_attach, n) { edRemovedFiles.add(k); fillEditorAttach() }
		for (f in edNewFiles.toList()) chip(R.drawable.ic_attach, f.second) { edNewFiles.remove(f); fillEditorAttach() }
		edLink?.let { l -> chip(R.drawable.ic_link, l.chip(cur?.book?.key)) { edLink = null; edLinkChanged = true; fillEditorAttach(); fillEditorTools() } }
		(editorLinks.parent as View).visibility = if (editorLinks.childCount > 0) View.VISIBLE else View.GONE
	}

	private fun fillEditorPics() {
		val c = this
		editorPics.removeAllViews()
		fun thumb(bm: Bitmap?, remove: () -> Unit) {
			val f = FrameLayout(c)
			f.addView(ImageView(c).apply {
				setImageBitmap(bm); scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f)); clipToOutline = true
				if (bm != null) setOnClickListener { showViewer(listOf(bm), 0) }
			}, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			f.addView(ImageView(c).apply {
				setImageResource(R.drawable.ic_close_w)
				background = Ui.round(0xAA000000.toInt(), Ui.dpf(c, 10f))
				setOnClickListener { remove() }
			}, FrameLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f), Gravity.TOP or Gravity.END))
			editorPics.addView(f, LinearLayout.LayoutParams(Ui.dp(c, 60f), Ui.dp(c, 60f)).apply { rightMargin = Ui.dp(c, 8f) })
		}
		for ((k, bm) in edOldPics.withIndex()) if (k !in edRemoved) thumb(bm) { edRemoved.add(k); fillEditorPics(); inlineChanged() }
		for (bm in edNewPics.toList()) thumb(bm) { edNewPics.remove(bm); fillEditorPics(); inlineChanged() }
		(editorPics.parent as View).visibility = if (editorPics.childCount > 0) View.VISIBLE else View.GONE
	}

	private fun closeEditor(save: Boolean) {
		if (editor.visibility != View.VISIBLE) return
		val t = editTarget
		val inl = inline
		val et = curEdit()
		val raw = et.text?.toString() ?: ""
		val text = raw.trimEnd()
		val st = TextStyle.fromSpanned(et.text ?: android.text.SpannableString(""), edStyle)
		st.spans.removeAll { it.start >= text.length }
		for (sp in st.spans) if (sp.end > text.length) sp.end = text.length
		editor.visibility = View.GONE
		editTarget = null
		(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(et.windowToken, 0)
		if (inl != null) endInline()
		val d = cur
		val e = d?.engine
		val wasExisting = inlineExisting
		inlineExisting = 0
		if (d == null || e == null || !save || t == null || (inl != null && text.isBlank() && t is EditTarget.NewObj)) {
			pages.editPreview = null
			if (wasExisting != 0) applyFilter()
			updateSelBar()
			return
		}
		// The saved object replaces the preview when its page is drawn again.
		if (inl != null) {
			inl.second.text = text; inl.second.style = st
			pages.previewText = true
			pages.editPreview = inl
			if (wasExisting != 0) e.setDrawFilter(pages.calloutMode, emptySet()) { }
		}
		Store.setLastStyle(this, styleKey(t), st)
		val pics = edNewPics.map { Art.jpeg(it) }
		val sizeNow = (t as? EditTarget.Existing)?.an?.let { if (it.isNote) Math.round(it.rect.width()) else null }
		val noteSize = if (targetIsNote(t) && (t is EditTarget.NewNote || sizeNow != edNoteSize)) edNoteSize else null
		if (targetIsNote(t)) Store.setNoteSize(this, edNoteSize)
		val ex = PdfEngine.Extras(edLink, edLinkChanged, if (targetIsNote(t)) edCat else null, edNewFiles.map { it.first }, edRemovedFiles.toList(), noteSize)
		val hasContent = text.isNotEmpty() || pics.isNotEmpty() || edNewFiles.isNotEmpty() || edLink != null
		when (t) {
			is EditTarget.HighlightNote ->
				e.addMarkup(t.page, t.type, t.quads, t.colour, text.ifEmpty { null }, st, pics, ex) { list, id ->
					edited(d, t.page, list, if (hasContent) "Note added" else "Highlighted", { nid -> if (nid != 0 && hasContent) pages.selectAnnotById(t.page, nid) }, id)
				}
			is EditTarget.NewNote -> {
				if (!hasContent) return
				e.addNote(t.page, t.x, t.y, edNoteColour, text, st, edIcon, pics, ex) { list, id -> edited(d, t.page, list, "Note added", null, id) }
				if (tool == Tool.NOTE) setTool(Tool.NONE)
			}
			is EditTarget.Reply -> if (text.isNotEmpty()) e.addReply(t.page, t.parentId, text) { list, _ -> edited(d, t.page, list, "Reply added", { pages.selectAnnotById(t.page, t.parentId) }) }
			is EditTarget.NewObj -> {
				val o = inl?.second ?: t.o
				o.text = text; o.style = st; o.design = edDesign; o.solid = edSolid
				saveObjLook(o)
				e.addObj(t.page, o, pics, ex) { list, id -> edited(d, t.page, list, "Added", { nid -> if (nid != 0) pages.selectAnnotById(t.page, nid) }, id) }
			}
			is EditTarget.Existing -> {
				val an = t.an
				val removed = edRemoved.sortedDescending()
				fun more(id: Int) {
					for (k in removed) e.removePicture(t.page, id, k) { list, _ -> edited(d, t.page, list, null) }
					if (pics.isNotEmpty()) e.addPictures(t.page, id, pics) { list, _ -> edited(d, t.page, list, null) }
					if (!ex.empty) e.setExtras(t.page, id, ex) { list, _ -> edited(d, t.page, list, null) }
				}
				val o0 = an.obj
				if (o0 != null) {
					val o = inl?.second ?: o0.copy()
					o.text = text; o.style = st; o.design = edDesign; o.solid = edSolid
					saveObjLook(o)
					e.updateObj(t.page, an.id, o) { list, nid -> edited(d, t.page, list, "Changed", { n -> if (n != 0) { more(n); pages.selectAnnotById(t.page, n) } }, nid) }
				} else {
					e.setText(t.page, an.id, text, st) { list, _ -> edited(d, t.page, list, "Changed") }
					if (an.isNote && (edIcon != an.icon || edNoteColour != an.color)) e.setIcon(t.page, an.id, edIcon, if (edNoteColour != an.color) edNoteColour else null) { list, _ -> edited(d, t.page, list, null) }
					more(an.id)
				}
			}
		}
	}

	/** The next callout / text box starts with this one's look. */
	private fun saveObjLook(o: Obj) {
		val key = when (o.kind) { Obj.CALLOUT -> "callout"; Obj.TYPEWRITER -> "typewriter"; else -> "textbox" }
		Store.setLastSolid(this, key, o.solid)
		if (o.kind == Obj.CALLOUT) { Store.setCalloutDesign(this, o.design); if (o.hasTip) { Store.setTipStyle(this, o.tipStyle); Store.setLineLook(this, o) } }
	}

	/* ---------- PageSlider.Listener ---------- */

	override fun onSeekStart() { pages.fastMode = true }

	override fun onSeek(page: Int) {
		pages.goToPage(page)
		subView.text = "Page " + (page + 1) + " of " + (cur?.engine?.pageCount ?: 0)
	}

	override fun onSeekEnd(page: Int) {
		pages.goToPage(page)
		pages.fastMode = false
	}

	/* ---------- bars ---------- */

	private fun updateSub() {
		val d = cur ?: return
		val e = d.engine ?: return
		if (!d.opened) return
		val p = pages.page
		var s = if (pages.pagesPerScreen == 2 && p + 1 < e.pageCount) "Pages " + (p + 1) + "–" + (p + 2) + " of " + e.pageCount else "Page " + (p + 1) + " of " + e.pageCount
		if (d.totalNotes > 0) s += " · " + d.totalNotes + (if (d.totalNotes == 1) " note" else " notes")
		if (d.saving) s += " · Saving…" else if (e.dirty) s += " · Not saved yet" else if (d.savedOnce) s += " · Saved"
		if (d === noteDoc) s = "Notebook · $s"
		subView.text = s
	}

	private fun showBars(show: Boolean) {
		if (show == barsShown) return
		barsShown = show
		topWrap.animate().translationY(if (show) 0f else -topWrap.height.toFloat()).setDuration(180).start()
		bottomBar.animate().translationY(if (show) 0f else bottomBar.height.toFloat()).setDuration(180).start()
		if (slider.vertical) slider.animate().translationX(if (show) 0f else Ui.dpf(this, 48f)).setDuration(180).start()
	}

	/** The page slider along the bottom (in the bottom bar) or down the right edge (Settings). */
	private fun placeSlider() {
		val v = Store.sliderVertical(this)
		(slider.parent as? ViewGroup)?.removeView(slider)
		slider.vertical = v
		slider.translationX = 0f
		if (v) {
			root.addView(slider, root.indexOfChild(topWrap), FrameLayout.LayoutParams(Ui.dp(this, 140f), Ui.MATCH, Gravity.END))
			sliderMargins()
			if (!barsShown) slider.translationX = Ui.dpf(this, 48f)
		} else bottomBar.addView(slider, 1, Ui.lp(Ui.MATCH, Ui.dp(this, 46f)))
	}

	/** Vertical slider: between the top and bottom bars, beside a docked panel. */
	private fun sliderMargins() {
		val lp = slider.layoutParams as? FrameLayout.LayoutParams ?: return
		val t = topWrap.height + Ui.dp(this, 10f)
		val b = bottomBar.height + Ui.dp(this, 10f)
		val rm = if (panel.visibility == View.VISIBLE) panel.width else 0
		if (lp.topMargin != t || lp.bottomMargin != b || lp.rightMargin != rm) { lp.topMargin = t; lp.bottomMargin = b; lp.rightMargin = rm; slider.layoutParams = lp }
	}

	private fun applyColourToBars() {
		val c = if (colourOf(cur) >= Store.NIGHT) 0xFF1A1917.toInt() else Ui.PANEL
		window.statusBarColor = c
		if (android.os.Build.VERSION.SDK_INT >= 23) {
			@Suppress("DEPRECATION")
			window.decorView.systemUiVisibility = if (c == Ui.PANEL) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0
		}
	}

	/* ---------- the side panel ---------- */

	/** Wide screens (the Fire in landscape) keep the panel beside the pages instead of over them. */
	private fun isWide() = resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 900f

	/** Phone-sized width (< 600 dp): uses Split or Switch notebook layout from Settings. */
	private fun isPhone() = resources.displayMetrics.widthPixels / resources.displayMetrics.density < 600f

	/** In Split mode on phone: notebook can be collapsed to a bottom tab. */
	private var noteCollapsed = false
	/** Switch mode: 0 = book full screen, 1 = notebook full screen. */
	private var switchSide = 0

	/**
	 * The same button opens and closes: tapping it while its own tab is showing closes the panel;
	 * tapping it while another tab is showing switches to its tab.
	 */
	private fun togglePanel(t: Int) {
		val mine = if (t == P_SEARCH) panelTab == P_SEARCH else panelTab != P_SEARCH
		if (panel.visibility == View.VISIBLE && mine) closePanel() else openPanel(t)
	}

	private fun openPanel(t: Int) {
		if (cur?.opened != true) return
		val wasOpen = panel.visibility == View.VISIBLE
		panel.visibility = View.VISIBLE
		val lp = panel.layoutParams as FrameLayout.LayoutParams
		lp.width = panelWidth()
		panel.layoutParams = lp
		if (isWide() && !wasOpen) {
			panel.elevation = Ui.dpf(this, 3f)
			placeNotebookPane()
		} else if (!isWide()) panel.elevation = Ui.dpf(this, 3f)
		showBars(true)
		showPanelTab(t)
	}

	private fun closePanel() {
		panel.visibility = View.GONE
		hideKeyboard()
		placeNotebookPane()
	}

	private fun showPanelTab(t: Int) {
		panelTab = t
		if (t != P_SEARCH) lastSideTab = t
		for ((i, v) in panelTabs.withIndex()) {
			v.setTextColor(if (i == t) Ui.ACCENT else Ui.MUTED)
			v.paintFlags = if (i == t) v.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG else v.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
		}
		panelBody.removeAllViews()
		val d = cur ?: return
		if (!d.opened) return
		when (t) {
			P_CONTENTS -> showOutline(d)
			P_NOTES -> showNotes(d)
			P_PAGES -> showPages(d)
			else -> showSearch(d)
		}
	}

	private fun padded(s: String) = Ui.text(this, s, 14f, Ui.MUTED).apply { setPadding(Ui.dp(context, 20f), Ui.dp(context, 20f), Ui.dp(context, 20f), 0) }

	private fun jumpTo(page: Int) {
		pages.goToPage(page)
		if (!isWide()) closePanel()
	}

	private fun showOutline(d: Doc) {
		val items = d.outline
		if (items == null) {
			panelBody.addView(padded("Loading contents…"))
			d.engine?.outline { list ->
				d.outline = list
				if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_CONTENTS) showPanelTab(P_CONTENTS)
			}
			return
		}
		if (items.isEmpty()) { panelBody.addView(padded("This PDF has no contents list.")); return }
		val cx = this
		// The chapter you are in: the last entry at or before the current page.
		val here = items.indexOfLast { it.page in 0..pages.page }
		fun hasKids(i: Int) = i + 1 < items.size && items[i + 1].depth > items[i].depth
		// At first only chapters show, plus the way down to where you are; ▸ opens the parts of a chapter.
		if (!d.openSet) {
			d.openSet = true
			if (here >= 0) { var dep = items[here].depth; for (k in here downTo 0) if (items[k].depth < dep) { d.open.add(k); dep = items[k].depth } }
		}
		val vis = ArrayList<Int>()
		fun rebuild() {
			vis.clear()
			var hide = -1
			for (i in items.indices) {
				val dp = items[i].depth
				if (hide >= 0 && dp > hide) continue
				hide = -1
				vis.add(i)
				if (hasKids(i) && i !in d.open) hide = dp
			}
		}
		rebuild()
		val lv = ListView(cx).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = vis.size
			override fun getItem(p: Int) = vis[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val i = vis[p]
				val it = items[i]
				val row = (cv as? LinearLayout) ?: LinearLayout(cx).apply {
					orientation = LinearLayout.HORIZONTAL
					gravity = Gravity.CENTER_VERTICAL
					minimumHeight = Ui.dp(cx, 44f)
					addView(ImageView(cx).apply { scaleType = ImageView.ScaleType.CENTER; background = Ui.ripple(null, Ui.dpf(cx, 16f)) }, LinearLayout.LayoutParams(Ui.dp(cx, 32f), Ui.dp(cx, 32f)).apply { rightMargin = Ui.dp(cx, 4f) })
					addView(Ui.text(cx, "", 14.5f), Ui.lp(0, Ui.WRAP, 1f))
					addView(Ui.text(cx, "", 12.5f, Ui.MUTED))
				}
				val chev = row.getChildAt(0) as ImageView
				if (hasKids(i)) {
					chev.setImageResource(if (i in d.open) R.drawable.ic_chev_d else R.drawable.ic_chev_r)
					chev.visibility = View.VISIBLE
					chev.setOnClickListener { if (!d.open.remove(i)) d.open.add(i); rebuild(); notifyDataSetChanged() }
				} else { chev.setImageDrawable(null); chev.visibility = View.INVISIBLE; chev.setOnClickListener(null) }
				val t = row.getChildAt(1) as TextView
				t.text = it.title
				t.typeface = if (it.depth == 0) Ui.SANS_MEDIUM else Ui.SANS
				t.setTextColor(if (i == here) Ui.ACCENT else Ui.INK)
				row.setBackgroundColor(if (i == here) Ui.ACCENT_SOFT else Color.TRANSPARENT)
				(row.getChildAt(2) as TextView).text = if (it.page >= 0) (it.page + 1).toString() else ""
				row.setPadding(Ui.dp(cx, 8f + 16f * minOf(it.depth, 5)), Ui.dp(cx, 6f), Ui.dp(cx, 20f), Ui.dp(cx, 6f))
				return row
			}
		}
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val i = vis[p]
			val it = items[i]
			if (it.page >= 0) jumpTo(it.page)
			else if (hasKids(i)) { if (!d.open.remove(i)) d.open.add(i); rebuild(); ad.notifyDataSetChanged() }
		}
		panelBody.addView(lv)
		val pos = vis.indexOf(here)
		if (pos > 3) lv.setSelection(pos - 3)
	}

	/* ----- Notes ----- */

	private fun noteMatches(it: PdfEngine.NoteItem): Boolean {
		val a = it.annot
		return when (notesFilter) {
			0 -> true
			in 1..4 -> sameColour(a.color, colours[notesFilter - 1])
			5 -> a.isNote || (a.isMarkup && a.contents.isNotBlank()) || (a.obj?.isText == true)
			6 -> a.isMarkup
			7 -> a.isInk || a.isShape
			8 -> a.pics > 0 || a.isPicture
			9 -> a.isAttachment
			in 100..199 -> a.obj?.tag == tagList.getOrNull(notesFilter - 100)?.name
			else -> true
		}
	}

	private fun kindLabel(a: PdfEngine.Annot) = when {
		a.isAttachment -> "File: " + a.fileName
		a.isPicture -> "Picture"
		a.obj?.kind == Obj.STAMP -> "Stamp: " + (a.obj?.label ?: "")
		a.obj?.kind == Obj.TEXTBOX -> "Text box"
		a.obj?.kind == Obj.TYPEWRITER -> "Typewriter"
		a.isShape -> "Shape"
		a.type == PDFAnnotation.TYPE_STRIKE_OUT -> "Strike-out"
		a.type == PDFAnnotation.TYPE_SQUIGGLY -> "Squiggly"
		a.isCallout -> "Callout"
		a.isNote -> "Note"
		a.isInk -> "Pen"
		a.type == PDFAnnotation.TYPE_UNDERLINE -> "Underline"
		a.type == PDFAnnotation.TYPE_HIGHLIGHT -> "Highlight"
		else -> "Mark"
	}

	private fun showNotes(d: Doc) {
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		// Filters.
		val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 6f)) }
		val names = Store.colourNames(c)
		fun chip(label: String?, colour: Int?, idx: Int): View = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			val on = notesFilter == idx
			background = Ui.ripple(Ui.round(if (on) Ui.ACCENT_SOFT else Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 5f), Ui.dp(c, 10f), Ui.dp(c, 5f))
			if (colour != null) addView(View(c).apply { background = Ui.round(colour, Ui.dpf(c, 6f)) }, LinearLayout.LayoutParams(Ui.dp(c, 12f), Ui.dp(c, 12f)).apply { if (!label.isNullOrEmpty()) rightMargin = Ui.dp(c, 6f) })
			if (!label.isNullOrEmpty()) addView(Ui.text(c, label, 13f, if (on) Ui.ACCENT else Ui.INK))
			isClickable = true
			setOnClickListener { notesFilter = idx; showPanelTab(P_NOTES) }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
		chips.addView(chip("All", null, 0))
		for (i in 0..3) chips.addView(chip(names[i], colours[i], i + 1))
		chips.addView(chip("With notes", null, 5))
		chips.addView(chip("Highlights", null, 6))
		chips.addView(chip("Pen & shapes", null, 7))
		chips.addView(chip("Pictures", null, 8))
		chips.addView(chip("Files", null, 9))
		// Callout labels used in this PDF.
		tagList = Store.tags(c)
		val used = d.notes?.mapNotNull { it.annot.obj?.tag?.takeIf { t -> t.isNotEmpty() } }?.toSet() ?: emptySet()
		for ((k, tg) in tagList.withIndex()) if (tg.name in used || notesFilter == 100 + k) chips.addView(chip(tg.name, tg.colour, 100 + k))
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
		// Actions.
		val acts = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 20f), 0, Ui.dp(c, 8f), 0) }
		val status = Ui.text(c, "", 12.5f, Ui.MUTED)
		notesStatus = status
		acts.addView(status, Ui.lp(0, Ui.WRAP, 1f))
		acts.addView(Ui.icon(c, R.drawable.ic_copy, Ui.INK, 40f) { copy(notesText(d)) })
		acts.addView(Ui.icon(c, R.drawable.ic_share, Ui.INK, 40f) { Images.shareText(this, notesText(d), d.title) })
		acts.addView(Ui.icon(c, R.drawable.ic_doc, Ui.INK, 40f) { exportNotesPdf() })
		box.addView(acts)
		box.addView(Ui.line(c))
		// List: "CHAPTER · PAGE n" headers and notes.
		val rows = ArrayList<Any>()
		if (d.outline == null) d.engine?.outline { l -> d.outline = l; if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES) }
		fun rebuild() {
			rows.clear()
			val list = d.notes ?: emptyList<PdfEngine.NoteItem>()
			var lastPage = -1
			for (it in list) if (noteMatches(it)) {
				if (it.page != lastPage) { rows.add(it.page); lastPage = it.page }
				rows.add(it)
			}
			val shown = rows.count { it is PdfEngine.NoteItem }
			status.text = when {
				!d.notesDone -> "Loading notes… $shown"
				list.isEmpty() -> "No notes yet. Highlight text or add a note."
				else -> "$shown of " + list.size
			}
		}
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = rows.size
			override fun getItem(p: Int) = rows[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getViewTypeCount() = 2
			override fun getItemViewType(p: Int) = if (rows[p] is Int) 0 else 1
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val r = rows[p]
				if (r is Int) {
					val tv = (cv as? TextView) ?: Ui.text(c, "", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 14f), Ui.dp(c, 20f), Ui.dp(c, 4f)) }
					val ch = d.outline?.lastOrNull { o -> o.page in 0..r }?.title?.trim()
					tv.text = (if (ch.isNullOrEmpty()) "" else ch.uppercase() + " · ") + "PAGE " + (r + 1)
					return tv
				}
				val it = r as PdfEngine.NoteItem
				val row = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.HORIZONTAL
					setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), Ui.dp(c, 8f))
					addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 4f), Ui.MATCH).apply { rightMargin = Ui.dp(c, 12f) })
					val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
					col.addView(Ui.text(c, "", 14f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
					col.addView(Ui.text(c, "", 14f, Ui.ACCENT).apply { maxLines = 4; ellipsize = TextUtils.TruncateAt.END; setPadding(0, Ui.dp(c, 4f), 0, 0) })
					addView(col, Ui.lp(0, Ui.WRAP, 1f))
				}
				row.getChildAt(0).background = Ui.round(it.annot.color, Ui.dpf(c, 2f))
				val col = row.getChildAt(1) as LinearLayout
				val q = col.getChildAt(0) as TextView
				val note = col.getChildAt(1) as TextView
				val a = it.annot
				if (it.quote.isNotEmpty()) { q.text = "“" + it.quote + "”"; q.setTypeface(Ui.SERIF, Typeface.ITALIC); q.setTextColor(Ui.INK) }
				else { q.text = kindLabel(a); q.typeface = Ui.SANS_MEDIUM; q.setTextColor(Ui.MUTED) }
				val nt = a.text
				note.text = nt
				note.visibility = if (nt.isBlank() || (it.quote.isEmpty() && a.isInk)) View.GONE else View.VISIBLE
				return row
			}
		}
		notesAdapter = ad
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val r = rows[p]
			if (r is Int) jumpTo(r)
			else if (r is PdfEngine.NoteItem) { jumpTo(r.page); pages.selectAnnotById(r.page, r.annot.id) }
		}
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		if (d.notes == null) {
			d.notes = ArrayList()
			d.notesDone = false
			d.notesToken?.stopped = true
			d.notesToken = d.engine?.allNotes({ _, items ->
				d.notes?.addAll(items)
				if (cur === d && panelTab == P_NOTES) { rebuild(); ad.notifyDataSetChanged() }
			}, {
				d.notesDone = true
				if (cur === d && panelTab == P_NOTES) { rebuild(); ad.notifyDataSetChanged() }
			})
		}
		rebuild()
		ad.notifyDataSetChanged()
	}

	/** All notes as text, for copying or sending (WhatsApp, email…). */
	private fun notesText(d: Doc): String {
		val sb = StringBuilder()
		sb.append("# ").append(d.title).append("\n")
		var last = -1
		for (it in d.notes ?: emptyList<PdfEngine.NoteItem>()) {
			if (!noteMatches(it)) continue
			val a = it.annot
			val nt = a.text.trim()
			if (it.quote.isEmpty() && nt.isEmpty()) continue
			if (it.page != last) {
				val ch = d.outline?.lastOrNull { o -> o.page in 0..it.page }?.title?.trim()
				sb.append("\n## ").append(if (ch.isNullOrEmpty()) "" else "$ch · ").append("Page ").append(it.page + 1).append("\n"); last = it.page
			}
			if (it.quote.isNotEmpty()) sb.append("> ").append(it.quote.replace("\n", " ")).append("\n")
			if (nt.isNotEmpty()) sb.append(if (it.quote.isNotEmpty()) "  " else "- ").append(nt).append("\n")
		}
		return sb.toString()
	}

	/* ----- Pages ----- */

	private fun showPages(d: Doc) {
		val e = d.engine ?: return
		val c = this
		val n = e.pageCount
		val thumbW = Ui.dp(c, 96f)
		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 104f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 8f)
			verticalSpacing = Ui.dp(c, 12f)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 12f))
			clipToPadding = false
			selector = Ui.ripple(null)
		}
		val asked = HashSet<Int>()
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = n
			override fun getItem(p: Int) = p
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val cell = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					gravity = Gravity.CENTER_HORIZONTAL
					val f = FrameLayout(c)
					f.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER }, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
					f.addView(View(c).apply { background = Ui.round(Ui.MARK, Ui.dpf(c, 5f), Ui.dp(c, 2f), Color.WHITE) },
						FrameLayout.LayoutParams(Ui.dp(c, 12f), Ui.dp(c, 12f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 4f), Ui.dp(c, 4f), 0) })
					addView(f, LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 128f)))
					addView(Ui.text(c, "", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, 0) })
					layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
				}
				val f = cell.getChildAt(0) as FrameLayout
				val img = f.getChildAt(0) as ImageView
				val here = p == pages.page
				f.background = Ui.round(Color.WHITE, Ui.dpf(c, 4f), Ui.dp(c, if (here) 2f else 1f), if (here) Ui.ACCENT else Ui.LINE)
				f.getChildAt(1).visibility = if (p < d.noteCounts.size && d.noteCounts[p] > 0) View.VISIBLE else View.GONE
				val lbl = cell.getChildAt(1) as TextView
				lbl.text = (p + 1).toString()
				lbl.setTextColor(if (here) Ui.ACCENT else Ui.MUTED)
				img.tag = p
				val bm = d.pageThumbs.get(p)
				img.setImageBitmap(bm)
				if (bm == null && asked.add(p)) {
					e.post(e.RenderJob(p, thumbW, null, PdfEngine.P_PREFETCH) { _, b ->
						asked.remove(p)
						if (b == null) return@RenderJob
						d.pageThumbs.put(p, b)
						if (img.tag == p) img.setImageBitmap(b)
					})
				}
				return cell
			}
		}
		grid.setOnItemClickListener { _, _, p, _ -> jumpTo(p) }
		panelBody.addView(grid)
		grid.setSelection(maxOf(0, pages.page - 3))
	}

	/* ----- Search ----- */

	private fun showSearch(d: Doc) {
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val e = EditText(c).apply {
			hint = "Search in this PDF"
			setSingleLine()
			imeOptions = EditorInfo.IME_ACTION_SEARCH
			background = Ui.round(Color.WHITE, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			setText(d.query)
			setSelection(text.length)
			setOnEditorActionListener { _, action, ev ->
				if (action == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { runSearch(text.toString()); true } else false
			}
		}
		searchBox = e
		box.addView(e, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(Ui.dp(c, 16f), Ui.dp(c, 14f), Ui.dp(c, 16f), Ui.dp(c, 6f)) })
		val status = Ui.text(c, if (d.hits.isEmpty()) "" else d.hits.size.toString() + " results", 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 4f), Ui.dp(c, 20f), Ui.dp(c, 8f)) }
		searchStatus = status
		box.addView(status)
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = d.hits.size
			override fun getItem(p: Int) = d.hits[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val h = d.hits[p]
				val row = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					setPadding(Ui.dp(c, 20f), Ui.dp(c, 10f), Ui.dp(c, 20f), Ui.dp(c, 10f))
					addView(Ui.text(c, "", 12f, Ui.ACCENT, Ui.SANS_MEDIUM))
					addView(Ui.text(c, "", 14f).apply { setPadding(0, Ui.dp(c, 4f), 0, 0); maxLines = 3 })
				}
				(row.getChildAt(0) as TextView).text = "Page " + (h.page + 1)
				(row.getChildAt(1) as TextView).text = marked(h.snippet.ifEmpty { "…" }, d.query)
				return row
			}
		}
		hitsAdapter = ad
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val h = d.hits[p]
			pages.showHit(h.page, h.quads)
			if (!isWide()) closePanel()
		}
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		if (d.query.isEmpty()) {
			e.requestFocus()
			e.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(e, 0) }, 150)
		}
	}

	private fun marked(s: String, q: String): CharSequence {
		val sp = SpannableString(s)
		if (q.isEmpty()) return sp
		var i = s.indexOf(q, 0, true)
		while (i >= 0) {
			sp.setSpan(BackgroundColorSpan(0x66F2B33D), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			sp.setSpan(StyleSpan(Typeface.BOLD), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			i = s.indexOf(q, i + q.length, true)
		}
		return sp
	}

	private fun runSearch(q0: String) {
		val d = cur ?: return
		val e = d.engine ?: return
		val q = q0.trim()
		d.token?.stopped = true
		d.hits.clear()
		hitsAdapter?.notifyDataSetChanged()
		pages.clearHits()
		slider.setHits(BooleanArray(0))
		d.query = q
		searchBox?.let { if (it.text.toString() != q) it.setText(q) }
		hideKeyboard()
		if (q.isEmpty()) { searchStatus?.text = ""; return }
		searchStatus?.text = "Searching…"
		val from = pages.page
		d.token = e.search(q, from,
			{ h -> d.hits.add(h); if (cur === d) { hitsAdapter?.notifyDataSetChanged(); if (d.hits.size % 20 == 1) slider.setHits(sliderHits(d)) } },
			{ done, n -> if (cur === d) searchStatus?.text = "Searching… " + done + " / " + n + " pages · " + d.hits.size + " found" },
			{ found -> if (cur === d) { slider.setHits(sliderHits(d)); searchStatus?.text = if (found == 0) "No results" else found.toString() + (if (found == 1) " result" else " results") + " (from page " + (from + 1) + ")" } })
	}

	private fun hideKeyboard() {
		val e = searchBox ?: return
		(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(e.windowToken, 0)
	}

	/* ---------- View, Go to page, More ---------- */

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

	/** Layout of the PDF that is open now (the button at the top). */
	private fun layoutSheet() {
		val d = cur ?: return
		if (!d.opened) return
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val opts = listOf(Triple("Scroll", "Pages one below the other", Store.SCROLL), Triple("Single page", "One page at a time, swipe sideways", Store.SINGLE), Triple("Two pages", "Two pages side by side", Store.TWO))
		var dlg: Dialog? = null
		for ((name, sub, mode) in opts) {
			val on = d.layout == mode
			box.addView(LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
				background = Ui.ripple(Ui.round(if (on) Ui.ACCENT_SOFT else Color.TRANSPARENT, Ui.dpf(c, 12f), Ui.dp(c, 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 12f))
				addView(Ui.text(c, name, 15f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM))
				addView(Ui.text(c, sub, 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
				isClickable = true
				setOnClickListener {
					d.book?.layout = mode
					d.book?.let { Store.put(c, it) }
					pages.setLayout(mode, d.book?.crop == true)
					updateSub()
					dlg?.dismiss()
				}
			}, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		box.addView(Sheets.switchRow(c, "Crop margins", d.book?.crop == true) { v ->
			d.book?.crop = v
			d.book?.let { Store.put(c, it) }
			pages.setLayout(d.layout, v)
		})
		// Page colour (this PDF).
		box.addView(Ui.text(c, "Page colour", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		val names = arrayOf("Day", "Sepia", "Night", "Black")
		val paper = intArrayOf(0xFFFFFFFF.toInt(), 0xFFF5E6C7.toInt(), 0xFF2B2A27.toInt(), 0xFF000000.toInt())
		val inkc = intArrayOf(Ui.INK, 0xFF4A3B22.toInt(), 0xFFD8D4CC.toInt(), 0xFFCDCDCD.toInt())
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val tiles = ArrayList<TextView>()
		for (i in 0..3) {
			val t = Ui.text(c, "Aa\n" + names[i], 13f, inkc[i], Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER; setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f)); setLineSpacing(Ui.dpf(c, 3f), 1f); isClickable = true
			}
			tiles.add(t)
			row.addView(t, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		}
		fun mark(sel: Int) { for (i in 0..3) tiles[i].background = Ui.round(paper[i], Ui.dpf(c, 12f), Ui.dp(c, if (i == sel) 2f else 1f), if (i == sel) Ui.ACCENT else Ui.LINE) }
		mark(colourOf(d))
		for (i in 0..3) tiles[i].setOnClickListener {
			d.book?.colour = i
			d.book?.let { Store.put(c, it) }
			pages.setPageColour(i)
			applyColourToBars()
			mark(i)
		}
		box.addView(row)
		// Callouts: how Margin shows them (all PDFs). The PDF keeps them in full.
		box.addView(Ui.text(c, "Callouts", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 14f), 0, Ui.dp(c, 8f)) })
		box.addView(segment(arrayOf("Full", "Compact"), Store.calloutView(c)) { v -> Store.setCalloutView(c, v); pages.clearSelection(); applyCalloutMode() })
		box.addView(Ui.text(c, "Compact shows each callout as a small flag with its first words; tap the flag to see it whole. Only Margin shows them this way; the PDF keeps them in full.", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) })
		dlg = Sheets.bottom(this, "Layout", ScrollView(c).apply { addView(box) })
	}

	private fun goToDialog() {
		val e = cur?.engine ?: return
		if (cur?.opened != true) return
		Sheets.askNumber(this, "Go to page", "1 – " + e.pageCount) { p -> pages.goToPage(p - 1) }
	}

	private fun moreSheet() {
		val c = this
		val d = cur
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var dlg: Dialog? = null
		fun run(f: () -> Unit) { dlg?.dismiss(); f() }
		val grid = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		// Everything that is not in the bottom bar, then Settings.
		val bar = Store.mainBar(c)
		val tiles = ArrayList<Triple<Int, String, () -> Unit>>()
		for (id in Store.BAR_ITEMS) if (id !in bar) tiles.add(Triple(Store.itemIcon(id), Store.itemLabel(id)) { run { runItem(id, null) } })
		tiles.add(Triple(R.drawable.ic_settings, "Settings") { run { startActivity(Intent(c, SettingsActivity::class.java)) } })
		var r: LinearLayout? = null
		for ((k, t) in tiles.withIndex()) {
			if (k % 4 == 0) { r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; grid.addView(r) }
			r!!.addView(Ui.tile(c, t.first, t.second) { t.third() }.apply { setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f)) }, Ui.lp(0, Ui.WRAP, 1f))
		}
		val left = (4 - tiles.size % 4) % 4
		for (k in 0 until left) r?.addView(View(c), Ui.lp(0, 1, 1f))
		box.addView(grid)
		box.addView(Ui.line(c))
		box.addView(Sheets.row(c, R.drawable.ic_plus, "Open PDF in a new tab") { run { pickPdf() } })
		if (d != null && d.engine != null) {
			if (d.engine?.isPdf == true) box.addView(Sheets.row(c, R.drawable.ic_doc, "Save to this file now") {
				run {
					val e = d.engine
					if (e == null || (!e.dirty && !d.saving)) toast("Everything is already saved in the file")
					else { d.saveProblemShown = false; saveDoc(d) { err -> if (err == null) toast("Saved in the file ✓") } }
				}
			})
			box.addView(Sheets.row(c, R.drawable.ic_doc, "Save a copy…") { run { saveCopy() } })
			if (d.engine?.isPdf == true) box.addView(Sheets.row(c, R.drawable.ic_doc, "PDF of the pages with notes…") { run { exportNotesPdf() } })
			box.addView(Sheets.row(c, R.drawable.ic_share, "Share this PDF") {
				run {
					val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, d.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
					try { startActivity(Intent.createChooser(i, "Share PDF")) } catch (t: Throwable) { toast("No app to share with") }
				}
			})
			box.addView(Sheets.row(c, R.drawable.ic_outline, "Open log") { run { Sheets.textDialog(c, "Open log", d.engine?.logText() ?: "") } })
		}
		box.addView(Ui.line(c))
		val closes = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		closes.addView(Ui.button(c, "Close PDF", false) { run { cur?.let { closeTab(it) } } }, Ui.lp(0, Ui.WRAP, 1f))
		closes.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
		closes.addView(Ui.button(c, "Close all tabs", false) { run { closeAllTabs() } }, Ui.lp(0, Ui.WRAP, 1f))
		closes.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
		closes.addView(Ui.button(c, "Close Margin", true) { run { closeMargin() } }, Ui.lp(0, Ui.WRAP, 1f))
		box.addView(closes)
		val sv = ScrollView(c).apply { addView(box) }
		dlg = Sheets.bottom(this, "More", sv)
	}

	/* ---------- Capture ---------- */

	private fun capture() {
		pages.clearSelection()
		val bm = pages.snapshot() ?: run { toast("Not enough memory"); return }
		val c = this
		val holder = FrameLayout(c).apply { setBackgroundColor(Color.BLACK); isClickable = true }
		val cv = CaptureView(c, bm)
		holder.addView(cv, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		val bar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 24f))
			setPadding(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0)
		}
		fun done(): Bitmap { val b = cv.cropped(); lastCapture = b; Clips.add(this, b); root.removeView(holder); overlay = null; return b }
		bar.addView(barTextButton("Copy", R.drawable.ic_copy) { Images.copy(this, done()) })
		bar.addView(barTextButton("Note", R.drawable.ic_note_w) {
			val b = done()
			val pt = pages.centerPoint() ?: return@barTextButton
			edNewPics.clear()
			openEditor(EditTarget.NewNote(pt.first, pt.second, pt.third, colourFor("note")), "")
			edNewPics.add(b)
			fillEditorPics()
		})
		bar.addView(barTextButton("Picture", R.drawable.ic_image_w) {
			val b = done()
			val pt = pages.centerPoint() ?: return@barTextButton
			addPictureAt(pt.first, pt.second - 50f, pt.third - 40f, b)
		})
		if (pages === mainPages) bar.addView(barTextButton("Notebook", R.drawable.ic_tonote_w) {
			val b = done()
			sendToNotebook("", b, pages.centerPoint()?.first ?: pages.page, null)
		})
		bar.addView(barTextButton("Share", R.drawable.ic_share_w) { Images.share(this, done()) })
		bar.addView(barTextButton("Save", R.drawable.ic_camera_w) { savePicture(done()) })
		bar.addView(barIcon(R.drawable.ic_close_w) { root.removeView(holder); overlay = null })
		holder.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(bar) },
			FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 50f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 24f) })
		holder.addView(Ui.text(c, "Drag the frame to choose a part", 13f, Color.WHITE).apply {
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 14f)); setPadding(Ui.dp(c, 14f), Ui.dp(c, 6f), Ui.dp(c, 14f), Ui.dp(c, 6f))
		}, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = Ui.dp(c, 16f) })
		root.addView(holder, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		overlay = holder
	}

	/* ---------- notebooks (Study notes beside the book) ---------- */

	private lateinit var notePages: PageScrollView
	private lateinit var noteBox: LinearLayout
	private lateinit var noteHead: LinearLayout
	private lateinit var noteTitle: TextView
	private lateinit var noteGrip: View
	private var noteDoc: Doc? = null
	private var noteNb: Store.Notebook? = null
	/** The book's tab while the notebook is the active side. */
	private var mainCur: Doc? = null
	private var notesActive = false
	private var noteFloat = false
	private var floatX = Float.NaN
	private var floatY = Float.NaN
	private data class NbResizeHandle(val view: View, val horizontal: Int, val vertical: Int)
	private val noteResizeHandles = ArrayList<NbResizeHandle>()
	private val NOTE_COLOUR = 0xFF2F6F6A.toInt()

	/** The book shown on the left (also while the notebook is active). */
	private fun bookDoc(): Doc? = if (notesActive) mainCur else cur

	private fun notesOpen() = noteBox.visibility == View.VISIBLE && (noteDoc != null || noteNb?.kind == Docx.KIND_TEXT)

	private fun buildNotebookPane() {
		val c = this
		noteBox = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			setBackgroundColor(Ui.PANEL)
			visibility = View.GONE
			elevation = Ui.dpf(c, 2f)
			isClickable = true
		}
		// The grip on the notebook's edge: drag it to make the notebook wider or narrower.
		val grip = FrameLayout(c).apply {
			setBackgroundColor(Ui.GROUND)
			addView(View(c).apply { background = Ui.round(0xFFB9B4AA.toInt(), Ui.dpf(c, 2f)) }, FrameLayout.LayoutParams(Ui.dp(c, 4f), Ui.dp(c, 40f), Gravity.CENTER))
			setOnTouchListener { _, ev ->
				if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
					val loc = IntArray(2); root.getLocationOnScreen(loc)
					val w = root.width - (ev.rawX - loc[0])
					val f = (w / root.width.toFloat()).coerceIn(0.28f, 0.72f)
					Store.setNotebookWidth(c, f)
					placeNotebookPane()
				}
				true
			}
		}
		noteGrip = grip
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		noteHead = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), 0, Ui.dp(c, 2f), 0)
			minimumHeight = Ui.dp(c, 44f)
		}
		noteHead.addView(ImageView(c).apply { setImageResource(R.drawable.ic_notebook); imageTintList = ColorStateList.valueOf(NOTE_COLOUR) }, LinearLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f)).apply { rightMargin = Ui.dp(c, 8f) })
		noteTitle = Ui.text(c, "Notebook", 14.5f, Ui.INK, Ui.SANS_MEDIUM).apply {
			setSingleLine(); ellipsize = TextUtils.TruncateAt.END
			setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f))
			isClickable = true
			setOnClickListener { v -> notebookMenu(v) }
		}
		noteHead.addView(noteTitle, Ui.lp(0, Ui.WRAP, 1f))
		noteHead.addView(Ui.icon(c, R.drawable.ic_plus, Ui.INK, 40f) { addNotebookPage() })
		noteHead.addView(Ui.icon(c, R.drawable.ic_more, Ui.INK, 40f) { v -> notebookMenu(v) })
		noteHead.addView(Ui.icon(c, R.drawable.ic_close, Ui.INK, 40f) { closeNotebook() })
		// Floating: drag the notebook by its top.
		var dx = 0f; var dy = 0f
		noteHead.setOnTouchListener { _, ev ->
			if (!noteFloat) return@setOnTouchListener false
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = noteBox.translationX - ev.rawX; dy = noteBox.translationY - ev.rawY }
				android.view.MotionEvent.ACTION_MOVE -> {
					floatX = (ev.rawX + dx).coerceIn(0f, maxOf(0f, root.width - noteBox.width.toFloat()))
					floatY = (ev.rawY + dy).coerceIn(topWrap.height.toFloat(), maxOf(topWrap.height.toFloat(), (root.height - bottomBar.height - noteBox.height).toFloat()))
					noteBox.translationX = floatX; noteBox.translationY = floatY
					updateNotebookPageOffsets(); updateResizeHandlePositions()
				}
				android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
					Store.setFloatingNb(this, floatX, floatY, noteBox.width.toFloat(), noteBox.height.toFloat())
				}
			}
			true
		}
		notePages = PageScrollView(c)
		notePages.listener = Router(notePages)
		notePages.onTouchStart = { focusPane(true) }
		notePages.onFrame = { if (inline != null && pages === notePages) layoutInline() }
		notePages.onBackChip = { _, an -> an.link?.let { openLink(it) } ?: toast("This piece has no link") }
		col.addView(noteHead, Ui.lp(Ui.MATCH, Ui.WRAP))
		col.addView(Ui.line(c))
		col.addView(notePages, Ui.lp(Ui.MATCH, 0, 1f))
		noteBox.addView(grip, Ui.lp(Ui.dp(c, 14f), Ui.MATCH))
		noteBox.addView(col, Ui.lp(0, Ui.MATCH, 1f))
		root.addView(noteBox, FrameLayout.LayoutParams(Ui.dp(c, 320f), Ui.MATCH, Gravity.END))
		// Floating mode has eight independent resize hit zones: four edges and four corners.
		for (vertical in -1..1) for (horizontal in -1..1) {
			if (horizontal == 0 && vertical == 0) continue
			val handle = FrameLayout(c).apply {
				setBackgroundColor(Color.TRANSPARENT)
				isClickable = true
				val mark = View(c).apply { setBackgroundColor(0x665B5953) }
				val size = if (horizontal != 0 && vertical != 0) Ui.dp(c, 12f) else Ui.dp(c, 4f)
				addView(mark, FrameLayout.LayoutParams(if (horizontal == 0) size else Ui.dp(c, 18f), if (vertical == 0) size else Ui.dp(c, 18f), Gravity.CENTER))
			}
			val item = NbResizeHandle(handle, horizontal, vertical)
			handle.setOnTouchListener { _, ev -> resizeNotebook(item, ev) }
			root.addView(handle, FrameLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 18f)))
			noteResizeHandles.add(item)
		}
	}

	private fun resizeNotebook(handle: NbResizeHandle, ev: android.view.MotionEvent): Boolean {
		if (!noteFloat || noteBox.visibility != View.VISIBLE) return false
		val minW = Ui.dp(this, 240f).toFloat()
		val minH = Ui.dp(this, 180f).toFloat()
		val topLimit = topWrap.height.toFloat()
		val bottomLimit = (root.height - bottomBar.height).toFloat()
		when (ev.actionMasked) {
			android.view.MotionEvent.ACTION_DOWN -> {
				handle.view.tag = floatArrayOf(ev.rawX, ev.rawY, noteBox.width.toFloat(), noteBox.height.toFloat(), floatX, floatY)
				return true
			}
			android.view.MotionEvent.ACTION_MOVE -> {
				val start = handle.view.tag as? FloatArray ?: return true
				val dx = ev.rawX - start[0]; val dy = ev.rawY - start[1]
				var w = start[2]; var h = start[3]; var x = start[4]; var y = start[5]
				if (handle.horizontal < 0) { w -= dx; x += dx } else if (handle.horizontal > 0) w += dx
				if (handle.vertical < 0) { h -= dy; y += dy } else if (handle.vertical > 0) h += dy
				val maxW = maxOf(minW, root.width - Ui.dp(this, 24f).toFloat())
				val maxH = maxOf(minH, bottomLimit - topLimit - Ui.dp(this, 24f))
				w = w.coerceIn(minW, maxW)
				h = h.coerceIn(minH, maxH)
				x = x.coerceIn(0f, maxOf(0f, root.width - w))
				y = y.coerceIn(topLimit, maxOf(topLimit, bottomLimit - h))
				floatX = x; floatY = y
				val lp = noteBox.layoutParams as FrameLayout.LayoutParams
				lp.width = w.toInt(); lp.height = h.toInt(); noteBox.layoutParams = lp
				noteBox.translationX = x; noteBox.translationY = y
				updateNotebookPageOffsets()
				updateResizeHandlePositions()
				return true
			}
			android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
				Store.setFloatingNb(this, floatX, floatY, noteBox.width.toFloat(), noteBox.height.toFloat())
				updateResizeHandlePositions()
				return true
			}
		}
		return true
	}

	private fun updateNotebookPageOffsets() {
		if (!::notePages.isInitialized || noteBox.visibility != View.VISIBLE) return
		val a = IntArray(2); val b = IntArray(2)
		root.getLocationInWindow(a); notePages.getLocationInWindow(b)
		notePages.screenDx = (b[0] - a[0]).toFloat() - notePages.translationX
		notePages.screenDy = (b[1] - a[1]).toFloat() - notePages.translationY
	}

	private fun updateResizeHandlePositions() {
		if (noteResizeHandles.isEmpty()) return
		val visible = noteFloat && noteBox.visibility == View.VISIBLE && !isPhone()
		val left = noteBox.left + noteBox.translationX
		val top = noteBox.top + noteBox.translationY
		val right = left + noteBox.width
		val bottom = top + noteBox.height
		for (item in noteResizeHandles) {
			item.view.visibility = if (visible) View.VISIBLE else View.GONE
			if (!visible) continue
			val size = if (item.horizontal != 0 && item.vertical != 0) Ui.dp(this, 24f) else Ui.dp(this, 18f)
			val x = when (item.horizontal) { -1 -> left - size / 2f; 1 -> right - size / 2f; else -> (left + right - size) / 2f }
			val y = when (item.vertical) { -1 -> top - size / 2f; 1 -> bottom - size / 2f; else -> (top + bottom - size) / 2f }
			val lp = item.view.layoutParams as FrameLayout.LayoutParams
			lp.width = size; lp.height = size; lp.leftMargin = x.toInt(); lp.topMargin = y.toInt(); lp.gravity = Gravity.TOP or Gravity.START
			item.view.layoutParams = lp
		}
	}

	/** Puts the notebook beside / below / over the book, or full-screen in Switch mode. */
	private fun placeNotebookPane() {
		if (!::noteBox.isInitialized) return
		val open = noteBox.visibility == View.VISIBLE
		val top = topWrap.height
		val bottom = bottomBar.height
		val lp = noteBox.layoutParams as FrameLayout.LayoutParams
		val mlp = mainPages.layoutParams as FrameLayout.LayoutParams
		var right = if (panel.visibility == View.VISIBLE && isWide()) panel.layoutParams.width else 0
		var bottomMarginMain = 0

		val phone = isPhone()
		val phoneMode = if (phone) Store.phoneLayout(this) else -1 // 0 Split, 1 Switch

		if (!open) {
			mlp.rightMargin = right
			mlp.bottomMargin = 0
			mainPages.layoutParams = mlp
			return
		}

		when {
			// Phone Switch: one full screen at a time
			phoneMode == 1 -> {
				noteFloat = false
				noteGrip.visibility = View.GONE
				if (switchSide == 1) {
					// Notebook full screen
					lp.width = Ui.MATCH; lp.height = Ui.MATCH
					lp.gravity = Gravity.TOP or Gravity.START
					lp.topMargin = top; lp.bottomMargin = bottom
					noteBox.layoutParams = lp
					noteBox.translationX = 0f; noteBox.translationY = 0f
					noteBox.visibility = View.VISIBLE
					mlp.rightMargin = 0; mlp.bottomMargin = 0
					mainPages.layoutParams = mlp
					mainPages.visibility = View.INVISIBLE
				} else {
					// Book full screen; hide notebook
					noteBox.visibility = View.INVISIBLE
					mlp.rightMargin = right; mlp.bottomMargin = 0
					mainPages.layoutParams = mlp
					mainPages.visibility = View.VISIBLE
				}
			}
			// Phone Split: book on top, notebook on bottom (~45%), or collapsed to a tab
			phoneMode == 0 -> {
				noteFloat = false
				noteGrip.visibility = View.VISIBLE
				mainPages.visibility = View.VISIBLE
				if (noteCollapsed) {
					// Collapsed: thin bottom tab
					val tabH = Ui.dp(this, 36f)
					lp.width = Ui.MATCH; lp.height = tabH
					lp.gravity = Gravity.BOTTOM or Gravity.START
					lp.topMargin = 0; lp.bottomMargin = bottom
					noteBox.layoutParams = lp
					noteBox.translationX = 0f; noteBox.translationY = 0f
					noteBox.visibility = View.VISIBLE
					mlp.rightMargin = 0; mlp.bottomMargin = tabH
					mainPages.layoutParams = mlp
					// Tap the collapsed tab to expand
					noteBox.setOnClickListener {
						noteCollapsed = false
						noteBox.setOnClickListener(null)
						placeNotebookPane()
					}
				} else {
					noteBox.setOnClickListener(null)
					val nh = (root.height * 0.45f).toInt().coerceAtLeast(Ui.dp(this, 180f))
					lp.width = Ui.MATCH; lp.height = nh
					lp.gravity = Gravity.BOTTOM or Gravity.START
					lp.topMargin = 0; lp.bottomMargin = bottom
					noteBox.layoutParams = lp
					noteBox.translationX = 0f; noteBox.translationY = 0f
					noteBox.visibility = View.VISIBLE
					mlp.rightMargin = 0; mlp.bottomMargin = nh
					mainPages.layoutParams = mlp
				}
			}
			// Tablet / landscape docked
			!noteFloat -> {
				mainPages.visibility = View.VISIBLE
				val w = (root.width * Store.notebookWidth(this)).toInt()
				if (lp.width != w || lp.topMargin != top || lp.bottomMargin != bottom || lp.gravity != Gravity.END || lp.height != Ui.MATCH) {
					lp.width = w; lp.height = Ui.MATCH; lp.gravity = Gravity.END; lp.topMargin = top; lp.bottomMargin = bottom
					noteBox.layoutParams = lp
				}
				noteBox.translationX = 0f; noteBox.translationY = 0f
				noteBox.visibility = View.VISIBLE
				right = maxOf(right, w)
				noteGrip.visibility = View.VISIBLE
				mlp.rightMargin = right; mlp.bottomMargin = 0
				mainPages.layoutParams = mlp
			}
			// Floating
			else -> {
				mainPages.visibility = View.VISIBLE
				val storedW = Store.floatingNbWidth(this)
				val storedH = Store.floatingNbHeight(this)
				val minW = Ui.dp(this, 240f)
				val minH = Ui.dp(this, 180f)
				val maxW = maxOf(minW, root.width - Ui.dp(this, 24f))
				val maxH = maxOf(minH, root.height - top - bottom - Ui.dp(this, 24f))
				val w = if (storedW > 0) storedW.toInt().coerceIn(minW, maxW) else (root.width * 0.46f).toInt().coerceIn(minW, maxW)
				val h = if (storedH > 0) storedH.toInt().coerceIn(minH, maxH) else (root.height * 0.62f).toInt().coerceIn(minH, maxH)
				if (lp.width != w || lp.height != h || lp.gravity != (Gravity.TOP or Gravity.START) || lp.topMargin != 0) {
					lp.width = w; lp.height = h; lp.gravity = Gravity.TOP or Gravity.START; lp.topMargin = 0; lp.bottomMargin = 0
					noteBox.layoutParams = lp
				}
				val storedL = Store.floatingNbLeft(this)
				val storedT = Store.floatingNbTop(this)
				if (floatX.isNaN()) {
					floatX = if (storedL >= 0) storedL else (root.width - w - Ui.dpf(this, 16f))
					floatY = if (storedT >= 0) storedT else (top + Ui.dpf(this, 12f))
				}
				floatX = floatX.coerceIn(0f, maxOf(0f, root.width - w.toFloat()))
				floatY = floatY.coerceIn(0f, maxOf(0f, root.height - h.toFloat()))
				noteBox.translationX = floatX; noteBox.translationY = floatY
				noteBox.visibility = View.VISIBLE
				noteGrip.visibility = View.GONE
				mlp.rightMargin = right; mlp.bottomMargin = 0
				mainPages.layoutParams = mlp
			}
		}
		// Screen offsets for the notebook pages
		if (open && noteBox.visibility == View.VISIBLE) updateNotebookPageOffsets()
		updateResizeHandlePositions()
	}

	/** Makes the book (false) or the notebook (true) the side the tools and bars work on. */
	private fun focusPane(notes: Boolean) {
		if (notesActive == notes) return
		val textNb = noteNb?.kind == Docx.KIND_TEXT
		if (notes && (!notesOpen() || (noteDoc?.opened != true && !textNb))) return
		if (editor.visibility == View.VISIBLE) closeEditor(true)
		emptyPress = null
		pages.clearSelection()
		hideSelBar()
		val t = tool
		pages.setTool(Tool.NONE, 0, 1f)
		if (notes) {
			mainCur = cur
			if (!textNb) { cur = noteDoc; pages = notePages }
		} else {
			cur = mainCur ?: cur; mainCur = null; pages = mainPages
		}
		notesActive = notes
		if (t != Tool.NONE && !textNb) setTool(t, keep = true)
		markNotebookFocus()
		val d = cur ?: return
		val e = d.engine ?: return
		titleView.text = d.title
		slider.count = e.pageCount
		slider.page = pages.page
		slider.setMarks(sliderMarks(d))
		slider.setHits(sliderHits(d))
		updateSub()
		renderTabs()
		if (panel.visibility == View.VISIBLE) showPanelTab(panelTab)
	}

	private fun markNotebookFocus() {
		noteHead.setBackgroundColor(if (notesActive) Ui.ACCENT_SOFT else Color.TRANSPARENT)
		noteTitle.setTextColor(if (notesActive) Ui.ACCENT else Ui.INK)
	}

	private fun toggleNotebook() { if (notesOpen()) closeNotebook() else openNotebook(null) }

	/** Opens the notebook of the book on screen (asks which one the first time). */
	private fun openNotebook(then: (() -> Unit)?) {
		val d = bookDoc() ?: run { toast("Open a PDF first"); return }
		val b = d.book ?: return
		val id = Store.notebookFor(this, b.name)
		val nb = id?.let { x ->
			Store.notebooks(this).firstOrNull {
				it.id == x && (if (it.kind == Docx.KIND_TEXT) Docx.exists(this, it.id) else Notebooks.file(this, it.id).exists())
			}
		}
		if (nb != null) showNotebook(nb, then) else chooseNotebook(b, then)
	}

	/** Which notebook this book's notes go to: one for the book, one for a subject, or one made before. */
	private fun chooseNotebook(b: Book, then: (() -> Unit)?) {
		val c = this
		val all = Store.notebooks(c).filter {
			if (it.kind == Docx.KIND_TEXT) Docx.exists(c, it.id) else Notebooks.file(c, it.id).exists()
		}
		val bookName = Files.prettyName(b.name)
		val subject = Shelf.subjectOf(b, Store.subjects(c)).let { if (it == Shelf.OTHER) "" else it }
		val first = listOf("New notebook for this book", "New notebook for a subject" + (if (subject.isNotEmpty()) " ($subject)" else "") + "…")
		val ordered = if (Store.subjectNotebooks(c)) first.reversed() else first
		val items = (ordered + all.map {
			val kindLabel = if (it.kind == Docx.KIND_TEXT) "Text · " else ""
			(if (it.subject) "Subject · " else "Book · ") + kindLabel + it.name
		}).toTypedArray()
		fun use(nb: Store.Notebook) { Store.setNotebookFor(c, b.name, nb.id); showNotebook(nb, then) }
		fun make(name: String, subj: Boolean) {
			val kind = Store.newNotebookKind(c)
			val nb = Store.Notebook(Notebooks.newId(), name.ifBlank { "Notebook" }, subj, kind = kind)
			try {
				if (kind == Docx.KIND_TEXT) Docx.createEmpty(c, nb.id)
				else Notebooks.create(c, nb.id, Store.paper(c))
			} catch (t: Throwable) { toast("Could not make the notebook: " + (t.message ?: t)); return }
			Store.putNotebook(c, nb)
			use(nb)
		}
		AlertDialog.Builder(c, R.style.MarginDialog)
			.setTitle("Notebook for “" + bookName.take(40) + "”")
			.setItems(items) { _, i ->
				val pick = if (i < 2) ordered[i] else null
				when {
					pick == first[0] -> make(bookName, false)
					pick == first[1] -> askText("Subject notebook", "Name, e.g. Surgery", subject) { make(it, true) }
					else -> use(all[i - 2])
				}
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun askText(title: String, hint: String, value: String, ok: (String) -> Unit) {
		val c = this
		val e = EditText(c).apply { this.hint = hint; setText(value); setSingleLine(); setSelection(text.length) }
		val pad = LinearLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle(title).setView(pad)
			.setPositiveButton("OK") { _, _ -> val s = e.text.toString().trim(); if (s.isNotEmpty()) ok(s) }
			.setNegativeButton("Cancel", null).show()
	}

	/** Shows notebook [nb] (opens its file if another notebook, or none, was open). */
	private fun showNotebook(nb: Store.Notebook, then: (() -> Unit)? = null, page: Int = -1) {
		if (nb.kind == Docx.KIND_TEXT) {
			showTextNotebook(nb, then)
			return
		}
		val have = noteDoc
		if (have != null && noteNb?.id == nb.id && have.engine != null) {
			showNotebookPane()
			if (page >= 0) notePages.goToPage(page)
			if (have.opened) then?.invoke()
			return
		}
		shutNotebook {
			val u = Notebooks.uri(this, nb.id)
			val f = Notebooks.file(this, nb.id)
			val d = Doc(u)
			if (page >= 0) nb.page = page
			d.book = Book(nb.name + "|" + f.length(), u.toString(), nb.name + ".pdf", f.length(), page = nb.page)
			noteDoc = d
			noteNb = nb
			noteTitle.text = nb.name
			val e = PdfEngine(applicationContext)
			d.engine = e
			showNotebookPane()
			e.open(u) { r ->
				if (d.engine !== e) return@open
				if (!r.ok) { toast("Could not open the notebook: " + (r.error ?: "")); closeNotebook(); return@open }
				d.opened = true
				val b = d.book ?: return@open
				b.pages = r.pages
				if (b.page >= r.pages) b.page = r.pages - 1
				notePages.setPageColour(Color.WHITE)
				notePages.show(e, maxOf(0, b.page), 0f, null, Store.SCROLL, false)
				notePages.calloutMode = 0
				notePages.marginHighlight = false
				then?.invoke()
			}
		}
	}

	/** Opens a Text (.docx) notebook with a simple format bar (Heading / Body / bullet). */
	private fun showTextNotebook(nb: Store.Notebook, then: (() -> Unit)?) {
		shutNotebook {
			noteNb = nb
			noteTitle.text = nb.name + " (Text)"
			noteDoc = null
			notePages.visibility = View.GONE
			val col = notePages.parent as? LinearLayout ?: return@shutNotebook

			// Format bar (once)
			var fmtBar = noteBox.findViewWithTag<LinearLayout>("textNbFmt")
			if (fmtBar == null) {
				fmtBar = LinearLayout(this).apply {
					tag = "textNbFmt"
					orientation = LinearLayout.HORIZONTAL
					gravity = Gravity.CENTER_VERTICAL
					setBackgroundColor(Ui.GROUND)
					setPadding(Ui.dp(this@ReaderActivity, 6f), Ui.dp(this@ReaderActivity, 4f), Ui.dp(this@ReaderActivity, 6f), Ui.dp(this@ReaderActivity, 4f))
				}
				fun fbtn(label: String, action: (EditText) -> Unit) = Ui.text(this, label, 13f, Ui.INK, Ui.SANS_MEDIUM).apply {
					setPadding(Ui.dp(context, 10f), Ui.dp(context, 8f), Ui.dp(context, 10f), Ui.dp(context, 8f))
					background = Ui.ripple(Ui.round(Ui.PANEL, Ui.dpf(context, 8f)), Ui.dpf(context, 8f))
					setOnClickListener {
						val ed = noteBox.findViewWithTag<EditText>("textNbEditor") ?: return@setOnClickListener
						action(ed)
					}
				}
				fmtBar.addView(fbtn("H1") { ed ->
					val s = ed.selectionStart.coerceAtLeast(0)
					ed.text?.insert(s, "\n# ")
				})
				fmtBar.addView(fbtn("H2") { ed ->
					val s = ed.selectionStart.coerceAtLeast(0)
					ed.text?.insert(s, "\n## ")
				})
				fmtBar.addView(fbtn("Body") { ed ->
					val s = ed.selectionStart.coerceAtLeast(0)
					ed.text?.insert(s, "\n")
				})
				fmtBar.addView(fbtn("•") { ed ->
					val s = ed.selectionStart.coerceAtLeast(0)
					ed.text?.insert(s, "\n• ")
				})
				fmtBar.addView(fbtn("B") { ed ->
					val a = ed.selectionStart; val b = ed.selectionEnd
					if (a >= 0 && b > a) {
						ed.text?.insert(b, "**")
						ed.text?.insert(a, "**")
						ed.setSelection(a + 2, b + 2)
					}
				})
				col.addView(fmtBar, 1) // under the header line
			}
			fmtBar.visibility = View.VISIBLE

			val existing = noteBox.findViewWithTag<EditText>("textNbEditor")
			val editor = existing ?: EditText(this).apply {
				tag = "textNbEditor"
				setTextColor(Ui.INK)
				setBackgroundColor(Color.WHITE)
				textSize = 16f
				gravity = Gravity.TOP or Gravity.START
				setPadding(Ui.dp(this@ReaderActivity, 16f), Ui.dp(this@ReaderActivity, 12f), Ui.dp(this@ReaderActivity, 16f), Ui.dp(this@ReaderActivity, 12f))
				hint = "Start writing…\nUse H1 / H2 / • / B in the bar above"
			}
			if (existing == null) col.addView(editor, Ui.lp(Ui.MATCH, 0, 1f))
			editor.visibility = View.VISIBLE
			val doc = Docx.load(this, nb.id)
			editor.setText(Docx.plainText(doc))
			editor.setSelection(editor.text.length)
			showNotebookPane()
			then?.invoke()
			editor.setOnFocusChangeListener { _, has -> if (!has) saveTextNotebook(nb, editor) }
		}
	}

	private fun saveTextNotebook(nb: Store.Notebook, editor: EditText) {
		try {
			val doc = Docx.fromPlain(editor.text.toString())
			Docx.save(this, nb.id, doc)
		} catch (t: Throwable) {
			toast("Could not save text notebook: " + (t.message ?: t))
		}
	}

	/** Open the editable text layer for a Margin-created PDF notebook page. */
	private fun openNotebookTextEditor(page: Int, pageX: Float, pageY: Float) {
		val d = noteDoc ?: return
		val engine = d.engine ?: return
		if (noteNb?.kind == Docx.KIND_TEXT) return
		engine.notebookText(page) { raw ->
			if (noteDoc !== d || d.engine !== engine) return@notebookText
			val model = NotebookTextPage.Model.parse(raw)
			val dialog = Dialog(this)
			val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
			val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(this@ReaderActivity, 12f), 0, Ui.dp(this@ReaderActivity, 8f), 0); minimumHeight = Ui.dp(this@ReaderActivity, 48f); setBackgroundColor(Ui.PANEL) }
			header.addView(Ui.text(this, "Notebook page ${page + 1}", 15f, Ui.INK, Ui.SANS_MEDIUM), Ui.lp(0, Ui.WRAP, 1f))
			val undo = Ui.text(this, "Undo", 13f, Ui.ACCENT).apply { setPadding(Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f)) }
			val redo = Ui.text(this, "Redo", 13f, Ui.ACCENT).apply { setPadding(Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f)) }
			header.addView(undo); header.addView(redo)
			val close = Ui.text(this, "Done", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(context, 12f), Ui.dp(context, 12f), Ui.dp(context, 12f), Ui.dp(context, 12f)) }
			header.addView(close)
			shell.addView(header)
			val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.GROUND); setPadding(Ui.dp(this@ReaderActivity, 4f), Ui.dp(this@ReaderActivity, 3f), Ui.dp(this@ReaderActivity, 4f), Ui.dp(this@ReaderActivity, 3f)) }
			val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) }
			shell.addView(scroll, Ui.lp(Ui.MATCH, Ui.dp(this, 44f)))
			val edit = RichEdit(this).apply {
				setText(NotebookTextPage.fromHtml(model.html), TextView.BufferType.SPANNABLE)
				setTextColor(Art.INK); textSize = model.size.toFloat(); typeface = Typeface.create(model.family, Typeface.NORMAL)
				gravity = Gravity.TOP or Gravity.START; setBackgroundColor(Color.WHITE)
				setPadding(Ui.dp(this@ReaderActivity, 28f), Ui.dp(this@ReaderActivity, 22f), Ui.dp(this@ReaderActivity, 28f), Ui.dp(this@ReaderActivity, 28f))
				inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
				setLineSpacing(0f, model.lineMultiplier)
			}
			shell.addView(ScrollView(this).apply { addView(edit, Ui.lp(Ui.MATCH, Ui.WRAP)) }, Ui.lp(Ui.MATCH, 0, 1f))
			val undoStack = ArrayList<android.text.SpannedString>()
			val redoStack = ArrayList<android.text.SpannedString>()
			var restoring = false
			var modelFamily = model.family
			var modelSize = model.size
			var modelAlign = model.alignment
			var lineMult = model.lineMultiplier
			var paraGap = model.paragraphGap
			var saveText = Runnable { }
			var closing = false
			fun remember() { undoStack.add(android.text.SpannedString(edit.text)); if (undoStack.size > 60) undoStack.removeAt(0); redoStack.clear() }
			fun changed() { if (restoring) return; main.removeCallbacks(saveText); main.postDelayed(saveText, 850) }
			fun applySpan(span: Any) {
				val a = edit.selectionStart.coerceAtLeast(0); val b = edit.selectionEnd.coerceAtLeast(0)
				if (b <= a) { toast("Select text first"); return }
				remember(); edit.text.setSpan(span, a, b, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); changed()
			}
			fun button(label: String, action: (View) -> Unit) {
				bar.addView(Ui.text(this, label, 13f, Ui.INK, Ui.SANS_MEDIUM).apply {
					gravity = Gravity.CENTER; setPadding(Ui.dp(context, 10f), Ui.dp(context, 8f), Ui.dp(context, 10f), Ui.dp(context, 8f))
					background = Ui.ripple(Ui.round(Ui.PANEL, Ui.dpf(context, 7f)), Ui.dpf(context, 7f)); setOnClickListener { action(it) }
				}, Ui.lp(Ui.WRAP, Ui.MATCH))
			}
			fun menu(anchor: View, title: String, options: List<Pair<String, () -> Unit>>) {
				val pop = PopupMenu(this, anchor); options.forEachIndexed { i, o -> pop.menu.add(0, i, i, o.first) }; pop.setOnMenuItemClickListener { options.getOrNull(it.itemId)?.second?.invoke(); true }; pop.show()
			}
			button("B") { applySpan(android.text.style.StyleSpan(Typeface.BOLD)) }
			button("I") { applySpan(android.text.style.StyleSpan(Typeface.ITALIC)) }
			button("U") { applySpan(android.text.style.UnderlineSpan()) }
			button("S") { applySpan(android.text.style.StrikethroughSpan()) }
			button("Font") { v -> menu(v, "Font", listOf(
				Pair("Sans serif") { modelFamily = "sans-serif"; applySpan(android.text.style.TypefaceSpan("sans-serif")) },
				Pair("Serif") { modelFamily = "serif"; applySpan(android.text.style.TypefaceSpan("serif")) },
				Pair("Monospace") { modelFamily = "monospace"; applySpan(android.text.style.TypefaceSpan("monospace")) })) }
			button("Size") { v -> menu(v, "Font size", listOf(12, 14, 16, 18, 20, 24, 28, 32, 36).map { n -> Pair("$n pt") { modelSize = n; applySpan(android.text.style.AbsoluteSizeSpan(n, true)) } }) }
			button("Color") { v -> menu(v, "Text colour", listOf(Art.INK, Color.RED, Color.BLUE, 0xFF2E9E5B.toInt(), 0xFF7C3AED.toInt()).mapIndexed { i, c -> Pair(listOf("Black", "Red", "Blue", "Green", "Purple")[i]) { applySpan(android.text.style.ForegroundColorSpan(c)) } }) }
			button("Highlight") { v -> menu(v, "Highlight", listOf(0xFFFFEB3B.toInt(), 0xFFB9F6CA.toInt(), 0xFFBBDEFB.toInt(), 0xFFFFCDD2.toInt()).mapIndexed { i, c -> Pair(listOf("Yellow", "Green", "Blue", "Pink")[i]) { applySpan(android.text.style.BackgroundColorSpan(c)) } }) }
			button("Align") { v -> menu(v, "Paragraph alignment", listOf(
				Pair("Left") { modelAlign = 0; alignParagraph(edit, Layout.Alignment.ALIGN_NORMAL); applyJustification(edit, false); changed() },
				Pair("Center") { modelAlign = 1; alignParagraph(edit, Layout.Alignment.ALIGN_CENTER); applyJustification(edit, false); changed() },
				Pair("Right") { modelAlign = 2; alignParagraph(edit, Layout.Alignment.ALIGN_OPPOSITE); applyJustification(edit, false); changed() },
				Pair("Justified") { modelAlign = 3; alignParagraph(edit, Layout.Alignment.ALIGN_NORMAL); applyJustification(edit, true); changed() })) }
			button("Para gap") { v -> menu(v, "Paragraph spacing", listOf(0f, 3f, 5f, 8f, 12f, 16f).map { n -> Pair("${n.toInt()} pt") { paraGap = n; changed() } }) }
			button("• List") { insertListPrefix(edit, "• "); changed() }
			button("1. List") { insertListPrefix(edit, "1. "); changed() }
			button("Spacing") { v ->
				menu(v, "Line spacing",
					listOf(1.0f, 1.15f, 1.3f, 1.5f, 1.75f, 2f).map { n ->
						Pair("${n}×") {
							lineMult = n
							edit.setLineSpacing(0f, n)
							changed()
						}
					})
			}
			applyJustification(edit, modelAlign == 3)
			edit.addTextChangedListener(object : android.text.TextWatcher {
				var before: android.text.SpannedString? = null
				override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { if (!restoring) before = android.text.SpannedString(s ?: "") }
				override fun onTextChanged(s: CharSequence?, start: Int, beforeCount: Int, count: Int) {}
				override fun afterTextChanged(s: android.text.Editable?) { if (!restoring) { before?.let { undoStack.add(it); if (undoStack.size > 60) undoStack.removeAt(0) }; redoStack.clear(); changed() } }
			})
			fun restore(stackFrom: ArrayList<android.text.SpannedString>, stackTo: ArrayList<android.text.SpannedString>) {
				if (stackFrom.isEmpty()) return
				stackTo.add(android.text.SpannedString(edit.text)); val next = stackFrom.removeAt(stackFrom.lastIndex)
				restoring = true; edit.setText(next, TextView.BufferType.SPANNABLE); edit.setSelection(edit.text.length); restoring = false; changed()
			}
			undo.setOnClickListener { restore(undoStack, redoStack) }
			redo.setOnClickListener { restore(redoStack, undoStack) }
			saveText = Runnable {
				model.html = NotebookTextPage.toHtml(android.text.SpannedString(edit.text))
				model.family = modelFamily; model.size = modelSize; model.alignment = modelAlign; model.lineMultiplier = lineMult; model.paragraphGap = paraGap
				val bitmap = NotebookTextPage.render(this, model)
				val bytes = java.io.ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }
				bitmap.recycle()
				engine.setNotebookTextPage(page, model.json(), bytes) { ok ->
					if (ok && noteDoc === d) { notePages.refreshAll(); markDirty(d) }
					else if (!ok) toast("Notebook text could not be saved")
				}
			}
			close.setOnClickListener {
				if (!closing) { closing = true; main.removeCallbacks(saveText); saveText.run() }
				dialog.dismiss()
			}
			dialog.setOnDismissListener {
				main.removeCallbacks(saveText)
				if (!closing) { closing = true; saveText.run() }
			}
			dialog.setContentView(shell)
			dialog.window?.setLayout(Ui.MATCH, Ui.MATCH)
			dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
			dialog.show()
			dialog.window?.setLayout(Ui.MATCH, Ui.MATCH)
			edit.post {
				val layout = edit.layout
				if (layout != null && edit.text.isNotEmpty()) {
					val line = ((pageY - 36f) / maxOf(18f, modelSize * 1.35f)).toInt().coerceIn(0, layout.lineCount - 1)
					val x = ((pageX - 36f) / (Notebooks.W - 72f) * edit.width).coerceIn(0f, edit.width.toFloat())
					edit.setSelection(layout.getOffsetForHorizontal(line, x))
				}
				edit.requestFocus()
			}
		}
	}

	private fun applyJustification(edit: EditText, justified: Boolean) {
		if (android.os.Build.VERSION.SDK_INT >= 26) {
			edit.justificationMode = if (justified) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE
		}
	}

	private fun alignParagraph(edit: EditText, alignment: Layout.Alignment) {
		val text = edit.text ?: return
		val a = edit.selectionStart.coerceAtLeast(0); val b = edit.selectionEnd.coerceAtLeast(a)
		val start = text.toString().lastIndexOf('\n', (a - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
		val end0 = text.toString().indexOf('\n', b.coerceAtMost(text.length))
		val end = if (end0 < 0) text.length else end0 + 1
		text.setSpan(android.text.style.AlignmentSpan.Standard(alignment), start, maxOf(start + 1, end), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
	}

	private fun insertListPrefix(edit: EditText, prefix: String) {
		val at = edit.selectionStart.coerceAtLeast(0)
		val start = edit.text.toString().lastIndexOf('\n', (at - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
		edit.text.insert(start, prefix)
		edit.setSelection((at + prefix.length).coerceAtMost(edit.text.length))
	}

	private fun showNotebookPane() {
		noteCollapsed = false
		if (isPhone() && Store.phoneLayout(this) == 1) switchSide = 1
		if (noteBox.visibility != View.VISIBLE && noteBox.visibility != View.INVISIBLE) {
			noteBox.visibility = View.VISIBLE
			noteBox.alpha = 0f
			noteBox.translationX = if (noteFloat) noteBox.translationX else Ui.dpf(this, 40f)
			noteBox.animate().alpha(1f).translationX(if (noteFloat && !floatX.isNaN()) floatX else 0f).setDuration(180).start()
		} else {
			noteBox.visibility = View.VISIBLE
			noteBox.alpha = 1f
		}
		markNotebookFocus()
		root.post { placeNotebookPane() }
		showBars(true)
	}

	/** Saves and closes the open notebook file (the pane stays), then runs [then]. */
	private fun shutNotebook(then: () -> Unit) {
		// Text notebook cleanup
		val textEd = noteBox.findViewWithTag<EditText>("textNbEditor")
		if (textEd != null && noteNb?.kind == Docx.KIND_TEXT) {
			saveTextNotebook(noteNb!!, textEd)
			textEd.visibility = View.GONE
		}
		notePages.visibility = View.VISIBLE

		val d = noteDoc
		if (d == null) {
			noteNb = null
			then()
			return
		}
		if (notesActive) focusPane(false)
		val nb = noteNb
		if (nb != null && d.opened) { nb.page = notePages.page; Store.putNotebook(this, nb) }
		notePages.clearAll()
		noteDoc = null
		noteNb = null
		val e = d.engine
		main.removeCallbacks(d.autosave)
		if (e == null) { then(); return }
		d.engine = null
		if (e.dirty) e.save(true) { err -> if (err != null) e.log("notebook save failed: $err"); e.close(); then() }
		else { e.close(); then() }
	}

	private fun closeNotebook() {
		if (notesActive) focusPane(false)
		hideSelBar()
		shutNotebook { }
		noteBox.visibility = View.GONE
		placeNotebookPane()
	}

	/* ----- the notebook's menu ----- */

	private fun notebookMenu(anchor: View) {
		val nb = noteNb ?: return
		val m = PopupMenu(this, anchor)
		if (nb.kind != Docx.KIND_TEXT) {
			m.menu.add(0, 1, 0, "Add a page after this one")
			m.menu.add(0, 2, 1, "Delete this page")
		}
		m.menu.add(0, 12, 2, "Scribble…")
		m.menu.add(0, 3, 3, "Save to tablet: PDF")
		m.menu.add(0, 4, 4, "Save to tablet: pictures (PNG)")
		m.menu.add(0, 5, 5, "Save to tablet: text (Markdown)")
		m.menu.add(0, 6, 6, "Share PDF")
		m.menu.add(0, 7, 7, "Share text")
		if (!isPhone()) {
			m.menu.add(0, 8, 8, if (noteFloat) "Dock beside the book" else "Float over the book")
			if (noteFloat) m.menu.add(0, 11, 9, "Reset size")
		} else if (Store.phoneLayout(this) == 1) {
			m.menu.add(0, 13, 8, if (switchSide == 0) "Show notebook" else "Show book")
		}
		m.menu.add(0, 9, 10, "Rename…")
		m.menu.add(0, 10, 11, "Use another notebook for this book…")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> addNotebookPage()
				2 -> deleteNotebookPage()
				3 -> notebookReady { createFile(REQ_NB_PDF, "application/pdf", nb.name + ".pdf") }
				4 -> notebookReady { try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_NB_PNG) } catch (_: Throwable) { toast("This device can't pick folders") } }
				5 -> notebookReady { createFile(REQ_NB_TEXT, "text/markdown", nb.name + ".md") }
				6 -> notebookReady { sharePdf(nb) }
				7 -> notebookReady { notebookText(nb) { t -> Images.shareText(this, t, nb.name) } }
				8 -> { noteFloat = !noteFloat; placeNotebookPane() }
				9 -> askText("Rename notebook", "Name", nb.name) { s ->
					nb.name = s; Store.putNotebook(this, nb); noteTitle.text = s
					noteDoc?.book?.name = "$s.pdf"; if (notesActive) titleView.text = s
				}
				10 -> bookDoc()?.book?.let { b -> chooseNotebook(b, null) }
				11 -> {
					Store.clearFloatingNb(this)
					floatX = Float.NaN; floatY = Float.NaN
					placeNotebookPane(); toast("Size reset")
				}
				12 -> openScribble()
				13 -> {
					switchSide = if (switchSide == 0) 1 else 0
					placeNotebookPane()
					if (switchSide == 1) focusPane(true) else focusPane(false)
				}
			}
			true
		}
		m.show()
	}

	/** Full-screen scribble; Done inserts the drawing into the notebook. */
	private fun openScribble() {
		val c = this
		val holder = FrameLayout(c).apply { setBackgroundColor(0xEE000000.toInt()); isClickable = true }
		val canvas = ScribbleView(c).apply { setBackgroundColor(Color.WHITE) }
		val bar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setBackgroundColor(Ui.DARK_BAR)
			setPadding(Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f))
		}
		fun tbtn(label: String, click: () -> Unit) = Ui.text(c, label, 12.5f, Color.WHITE, Ui.SANS_MEDIUM).apply {
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f))
			background = Ui.ripple(null, Ui.dpf(c, 8f))
			setOnClickListener { click() }
		}
		bar.addView(tbtn("Pen") { canvas.tool = ScribbleView.Tool.PEN })
		bar.addView(tbtn("High") { canvas.tool = ScribbleView.Tool.HIGHLIGHTER })
		bar.addView(tbtn("Eraser") { canvas.tool = ScribbleView.Tool.ERASER })
		for (col in Store.colours(c)) {
			bar.addView(View(c).apply {
				background = Ui.round(col, Ui.dpf(c, 11f), 1, Color.WHITE)
				layoutParams = LinearLayout.LayoutParams(Ui.dp(c, 26f), Ui.dp(c, 26f)).apply {
					leftMargin = Ui.dp(c, 4f); gravity = Gravity.CENTER_VERTICAL
				}
				setOnClickListener { canvas.colour = col }
			})
		}
		bar.addView(tbtn("Thin") { canvas.thickness = 0 })
		bar.addView(tbtn("Med") { canvas.thickness = 1 })
		bar.addView(tbtn("Thick") { canvas.thickness = 2 })
		bar.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
		bar.addView(tbtn("Undo") { canvas.undo() })
		bar.addView(tbtn("Clear") { canvas.clear() })
		bar.addView(tbtn("Done") {
			val bm = canvas.exportBitmap()
			root.removeView(holder)
			val nb = noteNb
			if (nb != null && nb.kind == Docx.KIND_TEXT) {
				toast("Scribble captured")
			} else if (noteDoc?.opened == true) {
				sendToNotebook("", bm, bookDoc()?.book?.page ?: 0, null, null)
			}
		})
		bar.addView(tbtn("Cancel") { root.removeView(holder) })
		holder.addView(canvas, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
		holder.addView(bar, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM))
		root.addView(holder, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
	}

	/** Saves the notebook file, then runs [then]. */
	private fun notebookReady(then: () -> Unit) {
		val d = noteDoc ?: return
		saveDoc(d) { err -> if (err != null) toast("Could not save the notebook: $err") else then() }
	}

	private fun createFile(req: Int, type: String, name: String) {
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type).putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, req) } catch (_: Throwable) { toast("No file picker on this device") }
	}

	private fun notebookText(nb: Store.Notebook, done: (String) -> Unit) {
		Thread {
			val t = try { Notebooks.text(applicationContext, nb.id, nb.name) } catch (e: Throwable) { null }
			main.post { if (t == null) toast("Could not read the notebook") else done(t) }
		}.start()
	}

	private fun sharePdf(nb: Store.Notebook) {
		try {
			val f = java.io.File(ShareProvider.dir(this), nb.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "Notebook" } + ".pdf")
			Notebooks.file(this, nb.id).copyTo(f, true)
			val u = ShareProvider.uriFor(this, f)
			val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			startActivity(Intent.createChooser(i, "Share notebook"))
		} catch (t: Throwable) { toast("Could not share: " + (t.message ?: t)) }
	}

	/** What the file pickers for saving the notebook returned. */
	private fun notebookSaved(req: Int, u: Uri) {
		val nb = noteNb ?: return
		val app = applicationContext
		toast("Saving…")
		Thread {
			var err: String? = null
			try {
				when (req) {
					REQ_NB_PDF -> contentResolver.openOutputStream(u, "wt")?.use { Notebooks.copyTo(app, nb.id, it) } ?: throw java.io.IOException("can't write there")
					REQ_NB_TEXT -> contentResolver.openOutputStream(u, "wt")?.use { it.write(Notebooks.text(app, nb.id, nb.name).toByteArray()) } ?: throw java.io.IOException("can't write there")
					REQ_NB_PNG -> {
						val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(u, android.provider.DocumentsContract.getTreeDocumentId(u))
						val base = nb.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
						Notebooks.renderPages(app, nb.id, 1240) { i, bm ->
							val f = android.provider.DocumentsContract.createDocument(contentResolver, dir, "image/png", base + "-p" + (i + 1) + ".png") ?: throw java.io.IOException("can't write there")
							contentResolver.openOutputStream(f)?.use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
						}
					}
				}
			} catch (t: Throwable) { err = t.message ?: t.toString() }
			main.post { toast(if (err == null) "Saved ✓" else "Could not save: $err") }
		}.start()
	}

	/* ----- pages ----- */

	private fun addNotebookPage() = changeNotebookPages(after = notePages.page)

	private fun deleteNotebookPage() {
		val d = noteDoc ?: return
		if ((d.engine?.pageCount ?: 0) <= 1) { toast("A notebook keeps at least one page"); return }
		val p = notePages.page
		AlertDialog.Builder(this, R.style.MarginDialog).setTitle("Delete page " + (p + 1) + "?")
			.setMessage("Everything on this page goes too.")
			.setPositiveButton("Delete") { _, _ -> changeNotebookPages(delete = p) }
			.setNegativeButton("Cancel", null).show()
	}

	/** Adds or deletes a page: the notebook is saved, changed and opened again. */
	private fun changeNotebookPages(after: Int = -1, delete: Int = -1, then: (() -> Unit)? = null) {
		val nb = noteNb ?: return
		val go = if (delete >= 0) maxOf(0, delete - 1) else after + 1
		shutNotebook {
			Thread {
				val err = try {
					Notebooks.changePages(applicationContext, nb.id, Store.paper(this), after, delete)
					// Clear or shift corner marks that pointed at the deleted / later pages
					if (delete >= 0) {
						val book = bookDoc()?.book
						if (book != null) {
							val marks = Store.marks(applicationContext, book.name)
							val cleaned = marks.mapNotNull { m ->
								when {
									m.nb != nb.id -> m
									m.nbPage == delete -> null
									m.nbPage > delete -> Store.Mark(m.page, m.rect, m.nb, m.nbPage - 1, m.nbY)
									else -> m
								}
							}
							// rewrite marks for this book
							val a = org.json.JSONArray()
							for (x in cleaned.takeLast(2000)) {
								a.put(org.json.JSONObject()
									.put("p", x.page)
									.put("l", x.rect.left.toDouble()).put("t", x.rect.top.toDouble())
									.put("r", x.rect.right.toDouble()).put("b", x.rect.bottom.toDouble())
									.put("nb", x.nb).put("np", x.nbPage).put("ny", x.nbY.toDouble()))
							}
							getSharedPreferences("margin", 0).edit().putString("marks:" + book.name, a.toString()).apply()
						}
					}
					null
				} catch (t: Throwable) { t.message ?: t.toString() }
				main.post {
					if (err != null) toast("Could not change the pages: $err")
					else loadMarks()
					showNotebook(nb, then, go)
				}
			}.start()
		}
	}

	/* ----- taking things into the notebook ----- */

	/** A place in the notebook for a new piece [h] points tall: under what is on the page on screen. */
	private fun nextPlace(h: Float, done: (Triple<Int, Float, Float>) -> Unit) {
		val e = noteDoc?.engine ?: return
		val p = notePages.page.coerceIn(0, e.pageCount - 1)
		e.annots(p) { list ->
			if (noteDoc?.engine !== e) return@annots
			val bottom = list.filter { !it.hidden && it.type != PDFAnnotation.TYPE_POPUP }.maxOfOrNull { it.rect.bottom } ?: 0f
			val y = maxOf(56f, bottom + 12f)
			// No room: on a new page.
			done(if (y + h > Notebooks.H - 40f && bottom > 0f) Triple(-1, 48f, 56f) else Triple(p, 48f, y))
		}
	}

	/**
	 * Puts a piece from the book into the notebook: [text] (an excerpt) or [pic] (a picture), with a
	 * link back to page [page] (place [rect]) of the book. [at]: where it was dropped (screen), or null.
	 */
	private fun sendToNotebook(text: String, pic: Bitmap?, page: Int, rect: RectF?, at: Pair<Float, Float>? = null) {
		val src = bookDoc() ?: return
		val b = src.book ?: return
		if (!notesOpen() || (noteDoc?.opened != true && noteNb?.kind != Docx.KIND_TEXT)) {
			openNotebook { sendToNotebook(text, pic, page, rect, null) }; return
		}
		// Collapsed Split: add without expanding, then toast
		val wasCollapsed = noteCollapsed
		val d = noteDoc
		val e = d?.engine
		val nb = noteNb ?: return
		if (nb.kind == Docx.KIND_TEXT) {
			// Append plain text into the Text notebook
			val textEd = noteBox.findViewWithTag<EditText>("textNbEditor")
			if (textEd != null && text.isNotBlank()) {
				val cur = textEd.text?.toString() ?: ""
				val add = (if (cur.isBlank()) "" else "\n\n") + text + "\n↩ Book · p." + (page + 1)
				textEd.setText(cur + add)
				textEd.setSelection(textEd.text.length)
				saveTextNotebook(nb, textEd)
			}
			if (wasCollapsed) toast("Added · Open") else toast("Added to notebook")
			return
		}
		if (d == null || e == null || !d.opened) return
		val link = NoteLink('p', key = b.key, name = b.name, page = page, y = rect?.top ?: 0f, label = placeLabel(src, page), uri = b.uri)
		val label = "↩ " + Files.prettyName(b.name).take(22) + " · p." + (page + 1)
		val ex = PdfEngine.Extras(link, true, null, emptyList(), emptyList(), null)
		val w = 470f
		val est = if (pic != null) minOf(300f, w) * pic.height / maxOf(1, pic.width) + 8f else 18f + text.length / 70f * 14f
		val dropped = at?.let { notePages.pointAtScreen(it.first, it.second) }?.let { (p, x, y) -> Triple(p, x.coerceIn(20f, Notebooks.W - 120f), y.coerceIn(20f, Notebooks.H - 40f)) }
		if (dropped == null) {
			nextPlace(est) { pl ->
				if (pl.first < 0) changeNotebookPages(after = e.pageCount - 1) { sendToNotebook(text, pic, page, rect, null) }
				else {
					putInNotebook(d, e, nb, b, text, pic, page, rect, pl, label, ex, w)
					if (wasCollapsed) toast("Added · Open")
				}
			}
			return
		}
		putInNotebook(d, e, nb, b, text, pic, page, rect, dropped, label, ex, w)
	}

	private fun putInNotebook(d: Doc, e: PdfEngine, nb: Store.Notebook, b: Book, text: String, pic: Bitmap?, page: Int, rect: RectF?,
		place: Triple<Int, Float, Float>, label: String, ex: PdfEngine.Extras, w: Float) {
		val (np, x, y) = place
		fun done(list: List<PdfEngine.Annot>?, id: Int) {
			edited(d, np, list, "Added to the notebook", { nid -> if (nid != 0) notePages.goToPage(np, ((y - 40f) / Notebooks.H).coerceIn(0f, 0.9f)) }, id)
			if (list != null && rect != null) {
				Store.addMark(this, b.name, Store.Mark(page, rect, nb.id, np, y))
				loadMarks()
			}
		}
		if (pic != null) {
			val long = if (pic.width >= pic.height) minOf(300f, Notebooks.W - x - 30f) else minOf(260f, Notebooks.H - y - 40f)
			e.addPicture(np, x, y, Art.jpeg(pic), pic.width, pic.height, long, label, ex) { list, id -> done(list, id) }
		} else {
			val o = Obj(Obj.TEXTBOX, RectF(x, y, minOf(Notebooks.W - 30f, x + w), y + 20f), color = NOTE_COLOUR, design = Art.EXCERPT, label = label)
			o.style = TextStyle(Art.INK, false, false, 11)
			o.text = text.trim()
			e.addObj(np, o, emptyList(), ex) { list, id -> done(list, id) }
		}
	}

	/** The corner marks on the book's pages: places taken into a notebook. */
	private fun loadMarks() {
		val b = bookDoc()?.book
		if (b == null) { mainPages.marks = emptyList(); return }
		val ms = Store.marks(this, b.name)
		mainPages.marks = ms.map { Pair(it.page, it.rect) }
		mainPages.onMarkTap = { i ->
			val m = Store.marks(this, b.name).getOrNull(i)
			val nb = m?.let { x -> Store.notebooks(this).firstOrNull { it.id == x.nb } }
			val exists = nb != null && (
				if (nb.kind == Docx.KIND_TEXT) Docx.exists(this, nb.id)
				else Notebooks.file(this, nb.id).exists()
			)
			if (m != null && nb != null && exists) {
				if (nb.kind == Docx.KIND_TEXT) {
					showNotebook(nb, null, m.nbPage)
				} else {
					showNotebook(nb, { notePages.goToPage(m.nbPage, ((m.nbY - 40f) / Notebooks.H).coerceIn(0f, 0.9f)) }, m.nbPage)
				}
			} else {
				toast("No notebook is linked to this mark")
			}
		}
	}

	/* ----- dragging a piece to the notebook ----- */

	private var dragCard: View? = null

	/**
	 * A bar button that can be tapped (the piece goes under what is in the notebook) or dragged
	 * onto the notebook (it goes where the finger lets go). [preview] makes the card shown while dragging.
	 */
	private fun dragButton(res: Int, preview: () -> View?, drop: (Pair<Float, Float>?) -> Unit): View {
		val v = ImageView(this).apply {
			setImageResource(res)
			scaleType = ImageView.ScaleType.CENTER
			background = Ui.ripple(null, Ui.dpf(context, 20f))
			layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		}
		var x0 = 0f; var y0 = 0f; var dragging = false
		val slop = Ui.dpf(this, 10f)
		v.setOnTouchListener { _, ev ->
			val loc = IntArray(2); root.getLocationOnScreen(loc)
			val x = ev.rawX - loc[0]; val y = ev.rawY - loc[1]
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { x0 = x; y0 = y; dragging = false; v.isPressed = true }
				android.view.MotionEvent.ACTION_MOVE -> {
					if (!dragging && Math.hypot((x - x0).toDouble(), (y - y0).toDouble()) > slop) {
						val card = preview()
						if (card != null) {
							dragging = true
							dragCard = card
							card.alpha = 0.95f
							root.addView(card, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
							selBar.visibility = View.INVISIBLE
						}
					}
					if (dragging) {
						val card = dragCard ?: return@setOnTouchListener true
						card.translationX = x - Ui.dpf(this, 24f); card.translationY = y - Ui.dpf(this, 20f)
						dropHint(overNotebook(x, y))
					}
				}
				android.view.MotionEvent.ACTION_UP -> {
					v.isPressed = false
					if (dragging) {
						dragCard?.let { root.removeView(it) }; dragCard = null
						dropHint(false)
						if (notesOpen() && overNotebook(x, y)) drop(Pair(x, y))
						else { selBar.visibility = View.VISIBLE; toast(if (notesOpen()) "Let go over the notebook" else "Tap to send it to the notebook") }
					} else drop(null)
				}
				android.view.MotionEvent.ACTION_CANCEL -> { v.isPressed = false; dragCard?.let { root.removeView(it) }; dragCard = null; dropHint(false); selBar.visibility = View.VISIBLE }
			}
			true
		}
		return v
	}

	private fun overNotebook(x: Float, y: Float): Boolean {
		if (!notesOpen()) return false
		val r = RectF(notePages.screenDx, notePages.screenDy, notePages.screenDx + notePages.width, notePages.screenDy + notePages.height)
		return r.contains(x, y)
	}

	private fun dropHint(on: Boolean) {
		if (!::noteBox.isInitialized) return
		if (android.os.Build.VERSION.SDK_INT >= 23) noteBox.foreground = if (on) Ui.round(Color.TRANSPARENT, 0f, Ui.dp(this, 3f), Ui.ACCENT) else null
	}

	/** The card that follows the finger: the first words (or a small picture) with a bar down its side. */
	private fun pieceCard(text: String, pic: Bitmap?): View {
		val c = this
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			background = Ui.round(Color.WHITE, Ui.dpf(c, 8f), Ui.dp(c, 1f), Ui.LINE)
			elevation = Ui.dpf(c, 8f)
			setPadding(0, 0, Ui.dp(c, 10f), 0)
		}
		card.addView(View(c).apply { setBackgroundColor(NOTE_COLOUR) }, LinearLayout.LayoutParams(Ui.dp(c, 4f), Ui.MATCH).apply { rightMargin = Ui.dp(c, 8f) })
		if (pic != null) {
			val s = Ui.dpf(c, 120f) / maxOf(pic.width, pic.height)
			card.addView(ImageView(c).apply { setImageBitmap(pic) }, LinearLayout.LayoutParams((pic.width * s).toInt(), (pic.height * s).toInt()).apply { setMargins(0, Ui.dp(c, 6f), 0, Ui.dp(c, 6f)) })
		} else {
			card.addView(Ui.text(c, text.trim().take(140), 13f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 240f); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 8f)) })
		}
		return card
	}

	/** Sends the selected text to the notebook. */
	private fun selectionToNotebook(at: Pair<Float, Float>?) {
		val sel = pages.selection ?: return
		val text = pages.selectionText()
		val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
		for (q in pages.selectionQuads()) for (k in 0 until 4) r.union(q[k * 2], q[k * 2 + 1])
		pages.clearSelection()
		if (text.isBlank()) return
		sendToNotebook(text, null, sel.page, if (r.left <= r.right) r else null, at)
	}

	/** Sends the selected highlight's words to the notebook. */
	private fun highlightToNotebook(at: Pair<Float, Float>?) {
		val (p, an) = pages.selectedAnnot ?: return
		val text = pages.annotText().ifBlank { an.contents }
		pages.clearSelection()
		if (text.isBlank()) { toast("No words under this highlight"); return }
		sendToNotebook(text, null, p, RectF(an.rect), at)
	}

	/* ---------- leaving ---------- */

	private fun versionName(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Throwable) { "" }

	private fun goLibrary() {
		startActivity(Intent(this, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
		finish()
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed() {
		val ov = overlay
		if (ov != null) { root.removeView(ov); overlay = null; return }
		if (editor.visibility == View.VISIBLE) { closeEditor(inline != null); return }
		if (emptyPress != null) { emptyPress = null; hideSelBar(); return }
		if (pages.selection != null || pages.selectedAnnot != null) { pages.clearSelection(); return }
		if (tool != Tool.NONE) { setTool(Tool.NONE); return }
		if (panel.visibility == View.VISIBLE) { closePanel(); return }
		if (notesOpen()) { closeNotebook(); return }
		goLibrary()
	}

	override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
		if (editor.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
		when (keyCode) {
			KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> { pages.pageBy(1); return true }
			KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { pages.pageBy(-1); return true }
			KeyEvent.KEYCODE_Z -> if (event?.isCtrlPressed == true) { undo(event.isShiftPressed); return true }
			KeyEvent.KEYCODE_TAB -> if (event?.isCtrlPressed == true && docs.size > 1) {
				val i = docs.indexOf(cur)
				val n = if (event.isShiftPressed) (i - 1 + docs.size) % docs.size else (i + 1) % docs.size
				activate(docs[n]); return true
			}
		}
		return super.onKeyDown(keyCode, event)
	}

	override fun onPause() {
		super.onPause()
		noteDoc?.let { nd -> if (nd.engine?.dirty == true) saveDoc(nd); noteNb?.let { nb -> if (nd.opened) { nb.page = notePages.page; Store.putNotebook(this, nb) } } }
		val d = bookDoc()
		if (d != null && d.opened) d.book?.page = mainPages.page
		for (x in docs) {
			x.book?.let { b -> if (x.totalNotes >= 0) b.notes = x.totalNotes; Store.put(this, b) }
			if (x.engine?.dirty == true) saveDoc(x)
		}
		saveTabs()
	}

	override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
		super.onConfigurationChanged(newConfig)
		// Turned the tablet: the panel's width and whether it sits beside the pages change.
		val was = panel.visibility == View.VISIBLE
		closePanel()
		hideSelBar()
		if (was) root.post { openPanel(panelTab) }
		root.post { placeNotebookPane() }
	}

	override fun onTrimMemory(level: Int) {
		super.onTrimMemory(level)
		if (level >= TRIM_MEMORY_RUNNING_LOW) {
			pages.trim()
			for (d in docs) { d.pageThumbs.evictAll(); if (d !== cur) { d.parked?.let { recycle(it) }; d.parked = null } }
		}
	}

	override fun onDestroy() {
		main.removeCallbacksAndMessages(null)
		noteDoc?.engine?.let { e -> if (e.dirty) e.save(true) { }; e.close() }
		noteDoc?.engine = null
		notePages.release()
		mainPages.release()
		for (d in docs) {
			d.token?.stopped = true
			d.notesToken?.stopped = true
			d.engine?.let { e -> if (e.dirty) e.save(true) { }; e.close() }
			d.engine = null
			d.parked?.let { recycle(it) }
		}
		super.onDestroy()
	}

	private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
