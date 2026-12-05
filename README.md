# Margin (native Android) — v1.1

**v1.1** adds Text notebooks (.docx), phone Split/Switch layout, rich text U/S/Highlight, Scribble, and notebook fixes. Built on phases 1–4.


A fast, minimal PDF reader with notes, built on **MuPDF 1.28.5** (`com.artifex.mupdf:fitz`) and on the ideas and
project setup of Artifex's **mupdf-android-viewer** (AGPL-3.0, commit in `third_party/MUPDF-VIEWER-COMMIT`).
Kotlin, classic Android Views, no WebView. App id `com.margin.reader`.

## Build (GitHub, no Android Studio)
Push to GitHub (include the hidden `.github` folder). Actions → *Build Margin APK* builds it; Releases →
*Margin native (latest build)* → `Margin.apk`. Every build uses the same key (`android-signing/debug.keystore`),
so updates install over the old app and keep its data.

## Project reference
See [docs/PROJECT_REFERENCE.md](docs/PROJECT_REFERENCE.md) for the original handoff and ZIP references, active review branch, and latest successful APK build link.

## Reading
- **Library**: Continue reading, Recent / Favourites / Folders, Open PDF, Settings (gear).
- **Tabs** under the top bar; ＋ opens the picker, the Library or a recent PDF. Long-press a tab to close it or the others.
- **Layouts** (More → View): Scroll, Single page, Two pages (swipe or tap the left/right edge), and **Crop margins**.
- Page colour Day / Sepia / Night / Black per PDF. Tap the title ("Page x of n") to go to a page.
- **Panel**: Contents · Notes · Pages · Search. The dock's Contents button opens it and, tapped again, closes it;
  the top search button does the same for Search. On a wide screen (the Fire in landscape) the panel sits beside the pages.

## Notes (all standard PDF annotations, readable in other PDF apps)
- **Select text** (long-press, handles, magnifier) → 4 colours · U (underline) · Note · Callout · Copy · ⋯.
- **Note on a highlight**: tap Note → highlight + note. A small dot marks highlights with notes; tap to read/edit.
- **Sticky note**: dock → Note, then tap the page; or long-press an empty spot → Note.
- **Callout**: a box with text and a pointer. From selected text (the box goes into the wider margin) or long-press → Callout.
  Tap to select; drag to move (the pointer stays), drag the round tip to re-point, drag the right-edge dot to change the width.
  Bar: colours · Aa (size) · Edit · Delete · ⋯ (see-through background, remove/add the pointer).
  Margin draws callouts itself and stores them as a picture stamp; the text is also kept as the stamp's comment.
- **Highlighter** (dock): drag over text to highlight (H) or underline (U) at once.
- **Pen** (dock): one finger draws, two fingers scroll/zoom; Thin/Thick, eraser, undo.
- **Undo / Redo**: the bar that appears after each change, More → Undo, Ctrl+Z.
- **Notes panel**: everything grouped by page with the highlighted text; filter by colour (named in Settings), notes,
  highlights, pen; copy or share as text; **PDF of the pages with notes**.
- Saved into the PDF itself (only the changes are appended). Settings → Saving: automatic for files up to 80 MB.

## Version 1.0 — Study notebooks
- Notebook beside the book (dock bar → Notebook): docked at the side (drag its grip to resize) or floating (⋯ → Float). Tap a side to make it the active one; every tool works in the notebook.
- One notebook per book, or one per subject shared by several books — chosen the first time, changeable later (⋯ → Use another notebook).
- Selected text, a highlight or a Capture → To notebook: tap it (goes under what is there) or drag it onto the notebook (goes where you let go). Each piece keeps a "↩ Book · p.42" label that opens its place; the book shows a small corner mark that opens the notebook there.
- Highlighter: a line down the margin highlights the lines beside it (Settings → Notebooks).
- Notebook menu: add/delete pages, save to the tablet as PDF, pictures (PNG) or text (Markdown), share, rename.
- Settings → Notebooks: paper (plain, lined, dotted, squared), book or subject notebook first.

## Version 0.9 additions
- Library: front-page covers on every tile, ↻ Update library (finds every PDF on the tablet), tabs Recent · All · Favourites · Folders · Subjects.
- Folders groups PDFs by the folder they are in; Subjects sorts them by subject from the name and the title inside the PDF. Long-press → "move to…" to choose by hand; make your own subjects with their words; ideas come from the PDFs in Other.
- "File missing" badge; optional "Find new PDFs when Margin opens" in Settings.
- Callouts: Hidden removed, Full by default, a clearer Compact mark. Long-press selects a callout; tap inside the selected box to write. No card covers a selected callout; its link opens from the bar.
- Picture viewer opens full screen. Saving fixed (a save asked for during another save is no longer lost); More → "Save to this file now".
- Curved callouts keep their shape after editing (the PDF no longer squeezes them into the box and tip).
- Links to another PDF open it even when it is closed (found by place or name, or "Find this PDF").

## Version 0.8 additions
- **Callout lines you can see**: full-colour line, Thin / Normal / Bold, arrowhead S / M / L, ends: arrow, open arrow, dot, none; dashed lines.
- **Curved and elbow lines**: drag the small square on a selected callout's line to bend it; Straight / Curved / Elbow in ⋯.
- **Comic designs**: Speech, Thought (cloud with puffs), Shout (burst), Whisper (dashed), Caption, Paper — plus Minimal and Box.
  Comic font (hand-written look) or Serif for any callout, text box or typewriter text.
- **Labels** on callouts (Definition, Exam, Tip 💡, Remember, Mnemonic, Doubt ?, or your own), and a Notes-panel filter per label.
- **Styles**: Clean, Comic, Exam, Tip in one tap; "+ Save style" keeps your own (long-press to delete). New callouts start with the last line look.
- **Page slider**: marks in the notes' colours, dots where search found something; Settings → Page slider: Horizontal (bottom) or Vertical (right edge).

## Version 0.7 additions
- **Your own stamps**: "+ New stamp" — text, an optional symbol (✓ ★ ! ? ✗ ♥ ⚑ ☐ ➜ ☺), colour, design (box, text only, round),
  with a preview; kept for every PDF (long-press to delete). Stamps are chosen from a sheet with pictures of them.
- **Resizing stamps**: drag the corner of a selected stamp; text and symbol scale; new stamps get the last size.
- **Bigger sticky-note icons**: S / M / L in the note editor, or drag the corner on the page (10–72 pt). Above 20 pt
  Margin draws the icon itself (MuPDF draws note icons at most 20 pt).
- **Damaged PDFs**: when MuPDF had to repair a PDF, Margin writes the repaired file back once, quietly.
  Writing a whole file now cuts it to the new length itself (some storage apps left old bytes at the end).
  Close Margin waits until everything is saved.

## Version 0.6 additions
- **Bottom bar arranged in Settings**: choose which tools are in the bar (and their order); the rest are under More
  (Callout, Text box, Typewriter, Picture, Stamp, File, Capture, Go to page, Search, Undo). Tools that go on the page
  wait for a tap there; a callout can also be made with one drag from the point to where the text goes.
- **Long-press menus arranged in Settings** (on selected text, and on an empty place); ⋯ holds the rest. New: Copy link.
- **Callouts, simpler**: written straight on the page (the box grows with the text), placed in a free spot automatically
  (‹ › moves it to the next free spot), light pointer that turns dark when selected, arrowhead or dot,
  3 designs (Minimal, Box, Bubble), the last look is remembered. Layout sheet: Callouts Full / Compact / Hidden.
  A note can be shown on the page as a callout (and back).
- **Text designer**: text colour palette (black, grey, the four colours, red, blue, green, purple, your own with +),
  size in points (− 11 pt +, list 6–72), bold, italic — on the selected words or the whole text. Saved as PDF rich text.
- **Notes**: highlight notes and sticky notes hold text, pictures, files and a link; sticky-note kinds show their icons,
  and "+ New" makes your own kinds (name, icon, colour).
- **Links**: Copy link (a place in a PDF) and paste it in a note's Link, or a website; the chip opens the place
  (another PDF opens in a tab).
- **Clips**: the last 20 captures, for pictures in any note of any PDF.
- **Contents**: only chapters at first; ▸ opens the parts. **Notes panel** grouped by chapter and page.
- **Library**: reading progress in %, New and Finished marks, Mark as finished.
- **Pen / highlighter on**: tap something to select it, move it, resize pen strokes and shapes with the corner, delete.
- Layout sheet now has the page colour; the View tile and Settings' page-colour default are gone.

## Version 0.5 additions
- **Callouts are real annotations** (FreeText callout, editable in Adobe/Foxit/Xodo) with an arrowhead; Margin draws their look.
  5 designs (Classic, Rounded, Tag, Minimal, Bubble), see-through (default) or solid background. Objects follow the finger while dragged.
- **Text designer** for every note, callout, text box and typewriter text: text colour (4 colours + black), Bold, Italic, S/M/L,
  pictures (last capture, clipboard, gallery, camera). The style is saved as standard PDF rich text too.
- **Pictures**: several inside a note or callout (thumbnails in the note card, full screen on tap, swipe, zoom);
  a **picture on the page** (small thumbnail, drag to move, corner to resize, tap to open full screen, long-press to select,
  "Text box" adds a caption above that moves with it). Capture → Note / Picture.
- **New annotations**: strike-out (S) and squiggly (~), text box, typewriter, shapes (rectangle, oval, line, arrow),
  partial eraser, replies under notes, stamps, paperclip file attachments, sticky-note icons, saved pen styles.
- **Forms**: tap a text field, check box, radio button, combo box or list box to fill it in.
- **Layout button** in the top bar: Scroll / Single page / Two pages / Crop margins for the open PDF.
- Long-press an empty spot: Note · Callout · Text box · Typewriter · Picture · File · Stamp.
- Fixes: H/U/S/~ in the highlighter strip, Close Margin closes the app, gear icon for Settings; Screenshot removed (Capture stays).

## More
View · Capture (choose part of the screen → Copy / Note / Picture / Share / Save) · Go to page · Undo · Layout · Settings ·
Open in a new tab · Save now · Save a copy · PDF of pages with notes · Share · Open log ·
**Close PDF · Close all tabs · Close Margin**.

## Settings
The four colours (swatches or hex), optional names, ready sets (Classic, Soft, Bright, Study, Ink), your own
favourite sets; default page colour and layout; hide bars; keep screen on; automatic saving.

## Licence
AGPL-3.0 (see `COPYING`). Fine for personal use and friends; if the app is given to others, its full source must be given too.
