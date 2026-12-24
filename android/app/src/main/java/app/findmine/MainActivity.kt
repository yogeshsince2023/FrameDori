package app.findmine

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.*
import java.text.NumberFormat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val num = NumberFormat.getInstance()
    private fun n(v: Int) = num.format(v)
    private fun key() = BuildConfig.DRIVE_KEY.ifBlank { prefs.getString("key", "") ?: "" }
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    @Volatile private var savingBatch = false

    private fun mediaAccess(): PhotoLogic.MediaAccessState = PhotoLogic.resolveMediaAccess(
        sdkInt = Build.VERSION.SDK_INT,
        imagesGranted = Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED,
        videoGranted = Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED,
        userSelectedGranted = Build.VERSION.SDK_INT >= 34 && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED,
        legacyStorageGranted = Build.VERSION.SDK_INT < 33 && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    )

    private fun hasImagePermission(): Boolean = mediaAccess().canReadAnyImages

    private fun hasVideoPermission(): Boolean = mediaAccess().canReadAnyVideos

    /** Full access, not "selected photos only" (Android 14): only then may a missing item mean it was deleted. */
    private fun fullAccess(perm: String): Boolean =
        if (Build.VERSION.SDK_INT >= 33) checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun hasFullMediaAccess(): Boolean = mediaAccess().hasFullMediaAccess

    private fun openAppSettings() {
        runCatching {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        }.onFailure { toast("Open Android Settings → Apps → Find My Photos → Permissions") }
    }

    private fun probeInaccessibleMedia(st: Store, src: Source) {
        if (!src.isLocal) {
            inaccessibleIds.clear()
            return
        }
        val list = st.all()
        Thread {
            val blocked = HashSet<String>()
            val access = mediaAccess()
            for (h in list) {
                if (!h.id.startsWith("content://")) continue
                val isVid = PhotoLogic.isVideoFile(h.name, h.id, itemMeta[h.id]?.mediaType)
                // Treat Android 14+ user-selected permission as partial only: if full access for that type is missing,
                // hide items unless they are actually readable (when partialSelected is true).
                val hasFullType = if (isVid) access.fullVideos else access.fullImages
                val hasPartial = access.partialSelected
                if (!hasFullType && !hasPartial) {
                    blocked.add(h.id)
                    continue
                }
                if (isVid && !access.fullVideos) {
                    // When READ_MEDIA_VIDEO is revoked while USER_SELECTED lingers, hide cached videos unless
                    // user explicitly granted them (and keep the Limited media access banner visible).
                    blocked.add(h.id)
                    continue
                }
                // Under Android 14+ Selected Photos Access, verify each URI is actually readable.
                val readable = runCatching {
                    contentResolver.query(Uri.parse(h.id), arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true
                }.getOrDefault(false)
                if (!readable) blocked.add(h.id)
            }
            val changed = blocked != inaccessibleIds
            inaccessibleIds.clear()
            inaccessibleIds.addAll(blocked)
            if (changed) {
                runOnUiThread {
                    if (store === st && currentTab == Tab.LIBRARY) showTab(Tab.LIBRARY)
                }
            }
        }.start()
    }

    private fun confirmClearCachedData() {
        val st = store ?: return
        val (d, box) = sheet()
        box.addView(label("Clear cached media data?", 20f, C.text, true))
        box.addView(label("This removes cached thumbnails, face fingerprints, tags, moments, collections and history for ${active?.title ?: "this source"}. Your original files on the phone are not deleted.", 14f, C.text2), lp(8, 0))
        val row = LinearLayout(this)
        row.addView(button("Cancel", null, Look.OUTLINE) { d.dismiss() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(button("Clear cache", null, Look.PRIMARY) {
            d.dismiss()
            Thread {
                st.clearCachedMediaData()
                cache.evictAll()
                runOnUiThread {
                    photos = emptyList(); itemMeta = emptyMap(); people = null
                    results = emptyList(); selectedIds.clear(); selectionMode = false
                    inaccessibleIds.clear()
                    toast("Cached media data cleared")
                    showTab(Tab.LIBRARY)
                }
            }.start()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(row, lp(16, 0))
        showSheet(d, box)
    }

    override fun onResume() {
        super.onResume()
        val st = store
        val src = active
        if (st != null && src != null && src.isLocal) probeInaccessibleMedia(st, src)
    }

    private fun requestVideoPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            val req = if (Build.VERSION.SDK_INT >= 34) {
                arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            } else {
                arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            }
            requestPermissions(req, 9)
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 9)
        }
    }

    private lateinit var body: FrameLayout
    private lateinit var navIcons: List<ImageView>
    private lateinit var navLabels: List<TextView>
    private lateinit var navBars: List<View>

    private var sources = mutableListOf<Source>()
    private var activeId: String? = null
    private val active get() = sources.firstOrNull { it.id == activeId }
    private var store: Store? = null
    private var photos: List<Hit> = emptyList()
    private var itemMeta: Map<String, ItemMeta> = emptyMap()
    private var galleryState = GalleryFilterState()
    private var videoState = VideoFilterState()
    private var tagState = TagFilterState()
    private var dateLabel: String? = null
    private var tagMap: Map<String, List<MediaTag>> = emptyMap()
    private var momentMap: Map<String, List<Moment>> = emptyMap()
    private var expressionDone: Set<String> = emptySet()
    private var tagsDirty = true
    private var tagsStore: Store? = null
    private var smileOn = false
    private var smileSensitivity = SmileLogic.Sensitivity.BALANCED
    private var planTargetMs = 30_000L
    private var planDests = setOf("9:16", "16:9")
    private var gridCols = 3
    private var includeScreenshots = false
    private val inaccessibleIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val selectedIds = LinkedHashSet<String>()
    private var selectionMode = false
    private var selectionSummaryView: TextView? = null
    private var people: List<Person>? = null
    private var peopleFaces = -1
    private val refs = ArrayList<FloatArray>()
    private val refCrops = ArrayList<ByteArray>()
    private var results: List<Hit> = emptyList()
    private var searched = false
    private var strict = 1
    private var filter: Shape? = null   // the shape chosen in the filter bar; one choice for Library, People and Find me
    private var custom: Shape? = null
    @Volatile private var names: List<Pair<String, FloatArray>> = emptyList()   // names given to people, see Store.names
    private val STRONG = 0.55f
    private var currentTab = Tab.LIBRARY
    private var detail: Dialog? = null
    private var photoViewer: PhotoViewer? = null
    private var scanStart = 0L
    private var lastNote = 0L
    private var selfieUri: Uri? = null
    private val cache = LruCache<String, Bitmap>(500)

    private val personAvatarId = View.generateViewId()
    private val personNameId = View.generateViewId()
    private val personCountId = View.generateViewId()
    private var statusView: TextView? = null
    private var libCountView: TextView? = null
    private var libListView: ListView? = null
    private var personRefreshCb: (() -> Unit)? = null

    @Volatile private var scanning = false
    @Volatile private var cancel = false
    @Volatile private var scanDone = 0
    @Volatile private var scanTotal = 0
    @Volatile private var scanNote = ""
    @Volatile private var scanningVideoFaces = false
    @Volatile private var cancelVideoFaces = false
    @Volatile private var videoFaceDone = 0
    @Volatile private var videoFaceTotal = 0
    private var videoFaceStatus: TextView? = null
    private var scanView: ScanView? = null
    private var scanTitle: TextView? = null
    private var scanSub: TextView? = null
    private var scanAction: TextView? = null
    private var libAdapter: GridRows<Hit>? = null

    // ---- shell ---------------------------------------------------------------------------------------------

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = C.bg; window.navigationBarColor = C.surface
        window.setBackgroundDrawable(ColorDrawable(C.bg))
        sources = Sources.load(this)
        if (sources.isEmpty()) prefs.getString("link", null)?.let { l -> Drive.folderId(l)?.let { sources.add(Source(it, "Drive folder", l)); Sources.save(this, sources) } }
        activeId = prefs.getString("active", null)?.takeIf { id -> sources.any { it.id == id } } ?: sources.firstOrNull()?.id
        gridCols = prefs.getInt("grid_cols", 3).coerceIn(2, 4)
        includeScreenshots = prefs.getBoolean("include_screenshots", false)
        smileOn = prefs.getBoolean("smile_on", false)
        smileSensitivity = SmileLogic.Sensitivity.entries.firstOrNull { it.name == prefs.getString("smile_sens", "") } ?: SmileLogic.Sensitivity.BALANCED
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(C.bg) }
        body = FrameLayout(this)
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(navBar(), LinearLayout.LayoutParams(MATCH_PARENT, dp(64)))
        val host = FrameLayout(this).apply { addView(root) }
        setContentView(host)
        openStore()
        showTab(Tab.LIBRARY)
        if (!prefs.getBoolean("onboarded", false)) onboarding(host)
        state?.getString("viewer_id")?.let { vid ->
            val vsrc = state.getString("viewer_src")
            val vids = state.getStringArrayList("viewer_ids") ?: arrayListOf(vid)
            val vrev = state.getBoolean("viewer_rev", false)
            if (vsrc == activeId) {
                val map = (photos + results).associateBy { it.id }
                val restored = vids.mapNotNull { map[it] }
                if (restored.any { it.id == vid }) openViewer(restored, vid, vrev)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        photoViewer?.takeIf { it.isShowing() }?.let { pv ->
            outState.putString("viewer_src", activeId)
            outState.putString("viewer_id", pv.currentId)
            outState.putBoolean("viewer_rev", false)
        }
    }

    private fun navBar(): View {
        val tabs = Tab.entries
        val bar = LinearLayout(this).apply { setBackgroundColor(C.surface); gravity = Gravity.CENTER_VERTICAL }
        val icons = ArrayList<ImageView>(); val labels = ArrayList<TextView>(); val bars = ArrayList<View>()
        tabs.forEach { tEnum ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                contentDescription = tEnum.label; isClickable = true; setOnClickListener { showTab(tEnum) }
            }
            val mark = View(this).apply { background = shape(C.accent, 2); alpha = 0f }
            val img = icon(tEnum.icon, C.muted, 20); val t = label(tEnum.label, 11f, C.muted, true).apply { maxLines = 1 }
            cell.addView(mark, LinearLayout.LayoutParams(dp(20), dp(3)).apply { bottomMargin = dp(5) })
            cell.addView(img); cell.addView(t, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(3) })
            bar.addView(cell, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            icons.add(img); labels.add(t); bars.add(mark)
        }
        navIcons = icons; navLabels = labels; navBars = bars
        return bar
    }

    private fun showTab(i: Int) {
        val tabs = Tab.entries
        showTab(tabs[i.coerceIn(0, tabs.lastIndex)])
    }

    private fun showTab(t: Tab) {
        currentTab = t
        val tabs = Tab.entries
        tabs.forEachIndexed { k, tabItem ->
            val on = tabItem == t
            navIcons[k].setColorFilter(if (on) C.accent else C.muted); navLabels[k].setTextColor(if (on) C.text else C.muted)
            navBars[k].animate().alpha(if (on) 1f else 0f).setDuration(200).start()
        }
        scanView = null; scanTitle = null; scanSub = null; scanAction = null
        libAdapter = null; libCountView = null; libListView = null; statusView = null; selectionSummaryView = null; videoFaceStatus = null
        val v = when (t) {
            Tab.LIBRARY -> libraryScreen()
            Tab.PEOPLE -> peopleScreen()
            Tab.FIND -> findScreen()
            Tab.COLLECTIONS -> collectionsScreen()
            Tab.SOURCES -> sourcesScreen()
        }
        body.removeAllViews(); body.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        v.alpha = 0f; v.translationY = dp(12).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(EASE).start()
    }

    @Deprecated("framework back API")
    override fun onBackPressed() {
        when {
            photoViewer?.isShowing() == true -> photoViewer?.dismiss()
            detail?.isShowing == true -> detail?.dismiss()
            selectionMode -> { selectedIds.clear(); selectionMode = false; if (currentTab == Tab.LIBRARY) showTab(Tab.LIBRARY) }
            else -> super.onBackPressed()
        }
    }

    // ---- building blocks -----------------------------------------------------------------------------------

    private fun header(title: String, sub: String?): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(12))
        addView(label(title, 28f, C.text, true))
        if (sub != null) addView(label(sub, 14f, C.text2), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    private fun card(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16))
        background = shape(C.surface, 16, C.line)
        views.forEach { addView(it) }
    }

    private fun lp(top: Int = 0, side: Int = 20) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top); leftMargin = dp(side); rightMargin = dp(side) }

    private fun listScreen(): ListView = ListView(this).apply {
        divider = null; dividerHeight = 0; setSelector(ColorDrawable(Color.TRANSPARENT)); isVerticalScrollBarEnabled = false
        clipToPadding = false; setPadding(0, 0, 0, dp(16)); overScrollMode = View.OVER_SCROLL_NEVER
    }

    private fun <T> noRows() = GridRows<T>(emptyList(), 3, { View(this) }) { _, _, _ -> }

    /** Rows of `cols` equal cells in a ListView, so thousands of photos stay light. */
    private inner class GridRows<T>(var items: List<T>, val cols: Int, val make: () -> View, val bind: (View, T, Int) -> Unit) : BaseAdapter() {
        override fun getCount() = (items.size + cols - 1) / cols
        override fun getItem(i: Int) = i
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val row = (old as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                setPadding(dp(16), 0, dp(16), 0)
                for (k in 0 until cols) addView(make(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            for (k in 0 until cols) {
                val idx = i * cols + k; val v = row.getChildAt(k)
                if (idx < items.size) { v.visibility = View.VISIBLE; bind(v, items[idx], idx) } else v.visibility = View.INVISIBLE
            }
            return row
        }
    }

    private fun thumbOf(id: String): Bitmap? {
        cache.get(id)?.let { return it }
        val bytes = store?.thumb(id) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { cache.put(id, it) }
    }

    private fun photoCell(): View = Square(this)
    private fun bindPhoto(
        v: View, h: Hit, index: Int,
        review: Boolean = false,
        collection: () -> List<Hit> = { listOf(h) },
        onClosed: (String?) -> Unit = {}
    ) {
        val s = v as Square
        s.setImageBitmap(thumbOf(h.id)); s.contentDescription = h.name
        s.setOnClickListener { openViewer(collection(), h.id, review, onClosed) }; s.pressable()
        s.alpha = 0f; s.animate().alpha(1f).setStartDelay(minOf(index % 12, 8) * 12L).setDuration(220).start()
    }

    private fun revealInList(list: ListView?, items: List<Hit>, cols: Int, targetId: String?) {
        val lv = list ?: return
        val id = targetId ?: return
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return
        val row = (idx / cols) + lv.headerViewsCount
        val first = lv.firstVisiblePosition
        val last = lv.lastVisiblePosition
        if (row < first || row > last) lv.post { lv.setSelection(row) }
    }

    // ---- shape filter --------------------------------------------------------------------------------------

    /** The photos that fit the chosen shape, or all of them when none is chosen. Photos with no stored shape are left out. */
    private fun shown(list: List<Hit>): List<Hit> {
        val f = filter ?: return list
        val r = store?.ratios() ?: return list
        return list.filter { r[it.id]?.let(f::fits) == true }
    }

    /** Full Library view: excludes inaccessible URIs under restricted access, applies media type + video + shape + gallery filters + sort. */
    private fun libraryItems(): List<Hit> {
        ensureTags()
        val ratios = store?.ratios() ?: emptyMap()
        // A word that is in a video's imported transcript counts like a word in its name.
        val spoken = TranscriptSearch.words(galleryState.query).let { w -> if (w.isEmpty()) emptySet() else store?.filesWithTranscriptWords(w).orEmpty() }
        val noQuery = galleryState.copy(query = "")
        val filtered = photos.filter { h ->
            h.id !in inaccessibleIds &&
                VideoLogic.matches(itemMeta[h.id], videoState) &&
                GalleryLogic.matches(h, itemMeta[h.id], if (h.id in spoken) noQuery else galleryState, filter, ratios[h.id]) &&
                (tagState.isEmpty() || TagLogic.matches(tagMap[h.id].orEmpty(), h.id in expressionDone, tagState))
        }
        return GalleryLogic.sort(filtered, itemMeta, galleryState.sort)
    }

    private fun chip(text: String, on: Boolean, tap: () -> Unit) = label(text, 14f, if (on) C.onAccent else C.text2, true).apply {
        gravity = Gravity.CENTER; minHeight = dp(40); setPadding(dp(14), 0, dp(14), 0)
        background = shape(if (on) C.accent else C.raised, 20)
        isClickable = true; isSelected = on; contentDescription = text; setOnClickListener { tap() }; pressable()
    }

    /** Two rows of chips: where the photos are going (Instagram, ...) and plain shapes (9:16, ... or your own). */
    private fun filterBar(onChange: () -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun paint() {
            box.removeAllViews()
            fun pick(s: Shape?) { filter = s; paint(); onChange() }
            fun row(chips: List<View>) = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
                addView(LinearLayout(context).apply {
                    setPadding(dp(20), 0, dp(12), 0)
                    chips.forEach { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(8) }) }
                })
            }
            box.addView(row(listOf(chip("All shapes", filter == null) { pick(null) }) + Shapes.platforms.map { s -> chip(s.name, filter === s) { pick(s) } }))
            val c = custom
            box.addView(row(Shapes.sizes.map { s -> chip(s.name, filter === s) { pick(s) } } +
                chip(if (c == null) "Custom…" else "Custom ${c.name}", c != null && filter === c) { customDialog { paint(); onChange() } }),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        paint()
        return box
    }

    private fun customDialog(done: () -> Unit) {
        val (d, box) = sheet()
        box.addView(label("Custom shape", 20f, C.text, true))
        box.addView(label("The width and height of the picture, like 4 and 5, or 1080 and 1920.", 14f, C.text2), lp(6, 0))
        fun field(hint: String) = EditText(this).apply {
            this.hint = hint; setHintTextColor(C.muted); setTextColor(C.text); textSize = 18f; setSingleLine(); gravity = Gravity.CENTER
            background = shape(C.bg, 12, C.line); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val w = field("Width"); val h = field("Height")
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(w, LinearLayout.LayoutParams(0, dp(52), 1f))
        row.addView(label(":", 20f, C.text2, true).apply { setPadding(dp(12), 0, dp(12), 0) })
        row.addView(h, LinearLayout.LayoutParams(0, dp(52), 1f))
        box.addView(row, lp(16, 0))
        val bad = label("Enter two numbers above zero", 13f, C.bad).apply { visibility = View.GONE }
        box.addView(bad, lp(8, 0))
        box.addView(button("Apply", null, Look.PRIMARY) {
            val s = Shapes.custom(w.text.toString(), h.text.toString())
            if (s == null) { bad.visibility = View.VISIBLE; return@button }
            custom = s; filter = s; d.dismiss(); done()
        }, lp(16, 0))
        showSheet(d, box)
    }

    // ---- library -------------------------------------------------------------------------------------------

    private fun libraryScreen(): View {
        val list = listScreen().also { libListView = it }
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val src = active
        head.addView(header("Library", src?.title ?: "Find yourself in any photo folder"))
        if (src == null) {
            head.addView(emptyState()); list.addHeaderView(head, null, false); list.adapter = noRows<Hit>(); return list
        }
        head.addView(scanCard(src), lp())
        val view = libraryItems()
        val pruned = GalleryLogic.pruneSelection(selectedIds, view.map { it.id }.toSet())
        if (pruned.size != selectedIds.size) { selectedIds.clear(); selectedIds.addAll(pruned) }
        if (selectedIds.isEmpty()) selectionMode = false

        if (photos.isNotEmpty() || src.isLocal) {
            head.addView(mediaTypeBar(), lp(10))
            if (src.isLocal && hasFullMediaAccess() && inaccessibleIds.isNotEmpty()) {
                // access is full, so these files are gone from the phone (deleted or moved), not hidden by a permission
                val n = inaccessibleIds.size
                head.addView(card(label("Items no longer on this phone", 15f, C.text, true),
                    label("$n indexed item${if (n == 1) "" else "s"} can no longer be opened: deleted or moved since the last scan. Scan again to remove ${if (n == 1) "it" else "them"} from the library.", 12f, C.text2)), lp(10))
            } else if (src.isLocal && (!hasFullMediaAccess() || inaccessibleIds.isNotEmpty())) {
                val access = mediaAccess()
                val hiddenCount = inaccessibleIds.size
                val title = when {
                    !access.canReadAnyImages && !access.canReadAnyVideos -> "Media access is off"
                    !access.fullVideos && access.partialSelected -> "Limited media access (selected only)"
                    !access.fullVideos -> "Limited media access (video off)"
                    !access.fullImages -> "Limited media access (photos off)"
                    else -> "Limited media access"
                }
                val desc = if (hiddenCount > 0) "$hiddenCount previously indexed item${if (hiddenCount == 1) "" else "s"} hidden while access is restricted. Records and names are preserved."
                           else "Allow access to view and filter all photos and videos on this phone. Previously indexed records are preserved."
                val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
                btnRow.addView(button("Manage media access", "folder", Look.PRIMARY) {
                    if (!access.fullVideos && access.fullImages) requestVideoPermission() else openAppSettings()
                }.apply { minimumHeight = dp(40); setPadding(dp(12), 0, dp(12), 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.3f).apply { rightMargin = dp(6) })
                btnRow.addView(button("Clear cache", null, Look.OUTLINE) { confirmClearCachedData() }.apply { minimumHeight = dp(40); setPadding(dp(10), 0, dp(10), 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.9f))
                head.addView(card(label(title, 15f, C.text, true), label(desc, 12f, C.text2), btnRow), lp(10))
            }
            if (photos.isNotEmpty()) {
                head.addView(libraryToolbar(), lp(10))
                if (selectionMode) head.addView(selectionBar(view), lp(10))
                head.addView(filterBar { showTab(Tab.LIBRARY) }, lp(12, 0))
                libCountView = label(libraryCountText(view.size), 13f, C.muted).apply { setPadding(dp(20), dp(14), 0, dp(8)) }
                head.addView(libCountView)
            }
        }
        lateinit var a: GridRows<Hit>
        a = GridRows(view, gridCols, ::selectablePhotoCell) { v, h, i ->
            bindSelectablePhoto(v, h, i, { a.items }) { lastId ->
                revealInList(libListView, a.items, gridCols, lastId)
            }
        }
        libAdapter = a
        list.addHeaderView(head, null, false); list.adapter = a
        return list
    }

    private fun mediaTypeBar(): View = Segmented(
        this,
        MediaTypeFilter.entries.map { it.label },
        MediaTypeFilter.entries.indexOf(videoState.mediaType).coerceAtLeast(0)
    ) { idx ->
        videoState = videoState.copy(mediaType = MediaTypeFilter.entries[idx])
        showTab(Tab.LIBRARY)
    }

    private fun selectablePhotoCell(): View = FrameLayout(this).apply {
        addView(Square(context), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(label("", 10f, Color.WHITE, true).apply {
            background = shape(0xB3000000.toInt(), 6)
            setPadding(dp(5), dp(2), dp(5), dp(2))
            visibility = View.GONE
        }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(6), dp(6)) })
        addView(FrameLayout(context).apply {
            background = shape(C.accent, 10)
            visibility = View.GONE
            addView(icon("check", C.onAccent, 14), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        addView(View(context).apply { background = shape(Color.TRANSPARENT, 10, C.accent); visibility = View.GONE }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun bindSelectablePhoto(v: View, h: Hit, index: Int, collection: () -> List<Hit>, onClosed: (String?) -> Unit) {
        val frame = v as FrameLayout
        val img = frame.getChildAt(0) as Square
        val durBadge = frame.getChildAt(1) as TextView
        val badge = frame.getChildAt(2)
        val border = frame.getChildAt(3)
        val meta = itemMeta[h.id]
        val isVid = VideoLogic.isVideo(meta)
        val picked = selectionMode && h.id in selectedIds
        img.setImageBitmap(thumbOf(h.id))
        img.contentDescription = if (picked) "${h.name}, selected" else h.name
        if (isVid) {
            durBadge.text = VideoLogic.formatDuration(meta?.durationMs).ifBlank { "VIDEO" }
            durBadge.visibility = View.VISIBLE
        } else durBadge.visibility = View.GONE
        badge.visibility = if (picked) View.VISIBLE else View.GONE
        border.visibility = if (picked) View.VISIBLE else View.GONE
        frame.alpha = if (selectionMode && !picked) 0.72f else 1f
        frame.setOnClickListener {
            if (selectionMode) {
                if (h.id in selectedIds) selectedIds.remove(h.id) else selectedIds.add(h.id)
                if (selectedIds.isEmpty()) selectionMode = false
                showTab(Tab.LIBRARY)
            } else {
                // Unified mixed-media swipe navigation across photos and videos in the filtered order.
                openViewer(collection(), h.id, review = false, onClosed = onClosed)
            }
        }
        frame.setOnLongClickListener {
            frame.buzz()
            selectionMode = true
            if (h.id in selectedIds) selectedIds.remove(h.id) else selectedIds.add(h.id)
            showTab(Tab.LIBRARY)
            true
        }
        frame.pressable()
    }

    private fun libraryToolbar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        val searchBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = shape(C.surface, 12, C.line); setPadding(dp(12), 0, dp(8), 0)
            addView(icon("search", C.muted, 18))
            val field = EditText(context).apply {
                hint = "Search name or transcript…"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 14f; setSingleLine()
                setText(galleryState.query); setSelection(text.length); background = null
                setPadding(dp(8), 0, dp(4), 0)
                setOnEditorActionListener { tv, _, _ ->
                    galleryState = galleryState.copy(query = tv.text.toString()); showTab(Tab.LIBRARY); true
                }
            }
            addView(field, LinearLayout.LayoutParams(0, dp(42), 1f))
            if (galleryState.query.isNotBlank()) {
                addView(FrameLayout(context).apply {
                    contentDescription = "Clear search"; isClickable = true
                    addView(icon("close", C.muted, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                    setOnClickListener { galleryState = galleryState.copy(query = ""); showTab(Tab.LIBRARY) }
                }, LinearLayout.LayoutParams(dp(34), dp(34)))
            }
        }
        addView(searchBox, LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(8) })
        val fCount = galleryState.activeCount(filter != null) + videoState.sheetActiveCount() + tagState.activeCount()
        val filterLabel = if (fCount > 0) "Filters ($fCount)" else "Filters"
        addView(button(filterLabel, "filter", Look.QUIET) { showFiltersSheet() }.apply { minimumHeight = dp(44); setPadding(dp(12), 0, dp(12), 0) })
    }

    private fun selectionBar(visible: List<Hit>): View = card(
        label(GalleryLogic.selectionSummary(selectedIds, itemMeta), 14f, C.text, true).also { selectionSummaryView = it },
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0)
            fun mini(text: String, tap: () -> Unit) = label(text, 12f, C.accent, true).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8)); background = shape(C.raised, 8)
                isClickable = true; setOnClickListener { tap() }
            }
            addView(mini("All") { selectedIds.clear(); selectedIds.addAll(visible.map { it.id }); showTab(Tab.LIBRARY) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            addView(mini("Invert") { val next = GalleryLogic.invertSelection(selectedIds, visible.map { it.id }); selectedIds.clear(); selectedIds.addAll(next); if (selectedIds.isEmpty()) selectionMode = false; showTab(Tab.LIBRARY) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            addView(mini("Clear") { selectedIds.clear(); selectionMode = false; showTab(Tab.LIBRARY) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            addView(mini("Tag") { showTagSheet(visible.filter { it.id in selectedIds }.map { it.id }) { showTab(Tab.LIBRARY) } }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            addView(mini("Plan") { showPlanSheet(visible.filter { it.id in selectedIds }) })
        },
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0)
            val chosen = visible.filter { it.id in selectedIds }
            addView(button("Save", "download", Look.PRIMARY) {
                if (savingBatch) { toast("An export is already running"); return@button }
                saveAll(chosen) { msg -> toast(msg) }
                selectedIds.clear(); selectionMode = false; showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
            addView(button("Share", "share", Look.QUIET) { shareBatch(chosen) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
            addView(button("+ List", "plus", Look.OUTLINE) { addToCollectionDialog(chosen.map { it.id }) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
    )

    private fun shareBatch(list: List<Hit>) {
        if (list.isEmpty()) return
        val localItems = list.filter { it.id.startsWith("content://") }
        val localUris = ArrayList<Uri>(localItems.map { Uri.parse(it.id) })
        if (localUris.isEmpty()) {
            toast("Batch share supports local media directly; open Drive items individually to share.")
            return
        }
        val mime = PhotoLogic.shareMimeForBatch(localItems) { h ->
            PhotoLogic.isVideoFile(h.name, h.id, itemMeta[h.id]?.mediaType)
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mime
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, localUris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share ${localUris.size} items")) }
            .onFailure { toast("No app available to share these items") }
    }

    private fun showFiltersSheet() {
        val (d, box) = sheet()
        box.addView(label("Sort & Filters", 20f, C.text, true))
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Sort order
        col.addView(label("Sort by", 13f, C.muted, true).apply { setPadding(0, dp(12), 0, dp(6)) })
        SortOrder.entries.forEach { order ->
            val on = galleryState.sort == order
            col.addView(label((if (on) "●  " else "○  ") + order.label, 14f, if (on) C.accent else C.text, on).apply {
                setPadding(dp(8), dp(8), dp(8), dp(8)); isClickable = true
                setOnClickListener { galleryState = galleryState.copy(sort = order); d.dismiss(); showTab(Tab.LIBRARY) }
            })
        }

        // Grid density
        col.addView(label("Grid columns", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        col.addView(Segmented(this, listOf("2", "3", "4"), (gridCols - 2).coerceIn(0, 2)) { idx ->
            gridCols = idx + 2; prefs.edit().putInt("grid_cols", gridCols).apply(); d.dismiss(); showTab(Tab.LIBRARY)
        })

        // Orientation
        col.addView(label("Orientation", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val oriRow = LinearLayout(this)
        OrientationFilter.entries.forEach { o ->
            oriRow.addView(chip(o.label, galleryState.orientation == o) {
                galleryState = galleryState.copy(orientation = o); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(oriRow) })

        // Format
        col.addView(label("Format", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val fmtRow = LinearLayout(this)
        FormatFilter.entries.forEach { f ->
            fmtRow.addView(chip(f.label, galleryState.format == f) {
                galleryState = galleryState.copy(format = f); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(fmtRow) })

        // Folder
        val folders = itemMeta.values.mapNotNull { it.folder }.distinct().sorted()
        if (folders.isNotEmpty()) {
            col.addView(label("Folder", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
            val fldRow = LinearLayout(this)
            fldRow.addView(chip("All", galleryState.folder == null) {
                galleryState = galleryState.copy(folder = null); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            folders.forEach { fld ->
                fldRow.addView(chip(fld, galleryState.folder == fld) {
                    galleryState = galleryState.copy(folder = fld); d.dismiss(); showTab(Tab.LIBRARY)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            }
            col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(fldRow) })
        }

        // Video filters (duration, resolution, audio)
        col.addView(label("Video duration", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val durRow = LinearLayout(this)
        DurationPreset.entries.forEach { dpOpt ->
            durRow.addView(chip(dpOpt.label, videoState.duration == dpOpt) {
                videoState = videoState.copy(duration = dpOpt); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(durRow) })

        col.addView(label("Video resolution", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val resRow = LinearLayout(this)
        ResolutionPreset.entries.forEach { rOpt ->
            resRow.addView(chip(rOpt.label, videoState.resolution == rOpt) {
                videoState = videoState.copy(resolution = rOpt); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(resRow) })

        col.addView(label("Video audio", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val audRow = LinearLayout(this)
        AudioFilter.entries.forEach { aOpt ->
            audRow.addView(chip(aOpt.label, videoState.audio == aOpt) {
                videoState = videoState.copy(audio = aOpt); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(audRow) })

        col.addView(label("Video FPS", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
        val fpsRow = LinearLayout(this)
        val fpsOptions: List<Pair<String, Float?>> = listOf(
            "Any FPS" to null, "24+" to 24f, "30+" to 30f, "50+" to 50f, "60+" to 60f, "120" to 120f
        )
        fpsOptions.forEach { (lbl, value) ->
            fpsRow.addView(chip(lbl, videoState.minFps == value) {
                videoState = videoState.copy(minFps = value); d.dismiss(); showTab(Tab.LIBRARY)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(fpsRow) })

        addDateSection(col, d)
        addTagFilterSection(col, d)
        addExpressionSection(col, d)

        // Screenshot toggle (default OFF)
        val ssRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(16), 0, dp(6))
            addView(label("Include screenshots on next scan", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply {
                isChecked = includeScreenshots
                setOnCheckedChangeListener { _, checked ->
                    includeScreenshots = checked
                    prefs.edit().putBoolean("include_screenshots", checked).apply()
                }
            })
        }
        col.addView(ssRow)

        // Saved presets
        val savedPresets = store?.presets().orEmpty()
        if (savedPresets.isNotEmpty()) {
            col.addView(label("Saved presets", 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) })
            savedPresets.forEach { (pName, pJson) ->
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
                row.addView(label(pName, 14f, C.text, true).apply {
                    setPadding(0, dp(6), dp(8), dp(6)); isClickable = true
                    setOnClickListener { applyPresetJson(pJson); d.dismiss(); showTab(Tab.LIBRARY) }
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                row.addView(label("Delete", 12f, C.bad, true).apply {
                    setPadding(dp(8), dp(6), dp(4), dp(6)); isClickable = true
                    setOnClickListener { store?.deletePreset(pName); d.dismiss(); showFiltersSheet() }
                })
                col.addView(row)
            }
        }

        scroll.addView(col)
        box.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.58f).toInt()))
        val btnRow = LinearLayout(this).apply { setPadding(0, dp(12), 0, 0) }
        btnRow.addView(button("Reset", null, Look.OUTLINE) {
            filter = null; galleryState = GalleryFilterState(); videoState = VideoFilterState(); tagState = TagFilterState(); dateLabel = null; d.dismiss(); showTab(Tab.LIBRARY)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        btnRow.addView(button("Save preset", null, Look.PRIMARY) {
            d.dismiss(); savePresetDialog()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(btnRow)
        showSheet(d, box)
    }

    // ---- Tags, moments, trips and shot plans (0.9.0) ----------------------------------------------------------

    /** Reloads tags, moments and the expression-analysis state when they changed (or the source changed). */
    private fun ensureTags() {
        val st = store
        if (st == null) { tagMap = emptyMap(); momentMap = emptyMap(); expressionDone = emptySet(); return }
        if (!tagsDirty && tagsStore === st) return
        tagMap = st.allTags(); momentMap = st.allMoments(); expressionDone = st.analysedIds("expression")
        tagsStore = st; tagsDirty = false
    }

    private fun scrollRow(views: List<View>): View = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        addView(LinearLayout(context).apply {
            views.forEach { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) }) }
        })
    }

    private fun textField(hint: String) = EditText(this).apply {
        this.hint = hint; setHintTextColor(C.muted); setTextColor(C.text); textSize = 16f; setSingleLine()
        setPadding(dp(14), 0, dp(14), 0); background = shape(C.bg, 12, C.line)
    }

    private fun sectionTitle(text: String) = label(text, 13f, C.muted, true).apply { setPadding(0, dp(14), 0, dp(6)) }

    private fun dayText(ms: Long?): String = ms?.let { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(it)) } ?: ""

    /** Date windows, trips and a custom range for the Library filter. */
    private fun addDateSection(col: LinearLayout, d: Dialog) {
        col.addView(sectionTitle("Date"))
        val chips = ArrayList<View>()
        val anyOn = galleryState.fromMs == null && galleryState.toMs == null
        DateLogic.Window.entries.forEach { w ->
            val on = if (w == DateLogic.Window.ANY) anyOn else dateLabel == w.label
            chips.add(chip(w.label, on) {
                val from = w.days?.let { System.currentTimeMillis() - it * 86_400_000L }
                galleryState = galleryState.copy(fromMs = from, toMs = null); dateLabel = if (from == null) null else w.label
                d.dismiss(); showTab(Tab.LIBRARY)
            })
        }
        chips.add(chip(if (!anyOn && DateLogic.Window.entries.none { it.label == dateLabel }) (dateLabel ?: "Custom range") else "Pick dates…", !anyOn && DateLogic.Window.entries.none { it.label == dateLabel }) { d.dismiss(); showDateRangeDialog() })
        store?.trips()?.forEach { t ->
            chips.add(chip(t.title, dateLabel == t.title && !anyOn) {
                galleryState = galleryState.copy(fromMs = t.startMs, toMs = t.endMs); dateLabel = t.title
                d.dismiss(); showTab(Tab.LIBRARY)
            })
        }
        col.addView(scrollRow(chips))
    }

    private fun showDateRangeDialog() {
        val (d, box) = sheet()
        box.addView(label("Pick dates", 20f, C.text, true))
        box.addView(label("Use year-month-day, for example 2026-06-01. Leave one empty for no limit. Days are counted in UTC.", 13f, C.text2), lp(4, 0))
        val from = textField("From (yyyy-mm-dd)").apply { setText(dayText(galleryState.fromMs)) }
        val to = textField("To (yyyy-mm-dd)").apply { setText(dayText(galleryState.toMs)) }
        box.addView(from, lp(12, 0).apply { height = dp(52) })
        box.addView(to, lp(8, 0).apply { height = dp(52) })
        box.addView(button("Apply", null, Look.PRIMARY) {
            val f = from.text.toString().trim(); val t = to.text.toString().trim()
            val fromMs = if (f.isEmpty()) null else DateLogic.parseDay(f, false)
            val toMs = if (t.isEmpty()) null else DateLogic.parseDay(t, true)
            if ((f.isNotEmpty() && fromMs == null) || (t.isNotEmpty() && toMs == null)) { toast("Use the form 2026-06-01"); return@button }
            if (fromMs != null && toMs != null && fromMs > toMs) { toast("The start date is after the end date"); return@button }
            galleryState = galleryState.copy(fromMs = fromMs, toMs = toMs)
            dateLabel = if (fromMs == null && toMs == null) null else "${f.ifEmpty { "…" }} to ${t.ifEmpty { "…" }}"
            d.dismiss(); showTab(Tab.LIBRARY)
        }, lp(14, 0))
        showSheet(d, box)
    }

    /** Themes, moods, expressions and custom tags that exist now, as multi-select chips (OR inside a group, AND across groups). */
    private fun addTagFilterSection(col: LinearLayout, d: Dialog) {
        ensureTags()
        col.addView(sectionTitle("Tags (themes, moods, expressions)"))
        val all = tagMap.values.flatten()
        val any = TagKind.entries.any { TagLogic.namesInUse(all, it).isNotEmpty() }
        if (!any) col.addView(label("No tags yet. Long-press items, tap Tag, and add your own. Tags stay on this phone.", 13f, C.text2))
        fun reopen() { d.dismiss(); showTab(Tab.LIBRARY); showFiltersSheet() }
        TagKind.entries.forEach { kind ->
            val names = TagLogic.namesInUse(all, kind)
            if (names.isEmpty()) return@forEach
            col.addView(label(kind.label, 12f, C.muted).apply { setPadding(0, dp(8), 0, dp(4)) })
            col.addView(scrollRow(names.map { nm -> chip(nm, tagState.group(kind).any { TagLogic.key(it) == TagLogic.key(nm) }) { tagState = tagState.toggled(kind, nm); reopen() } }))
        }
        col.addView(label("Needs", 12f, C.muted).apply { setPadding(0, dp(8), 0, dp(4)) })
        col.addView(scrollRow(listOf(
            chip("Untagged", tagState.untaggedOnly) { tagState = tagState.copy(untaggedOnly = !tagState.untaggedOnly); reopen() },
            chip("Not analysed", tagState.notAnalysed) { tagState = tagState.copy(notAnalysed = !tagState.notAnalysed); reopen() }
        )))
        if (!tagState.isEmpty()) col.addView(label("Only confirmed tags count. Suggestions never change results until you accept them.", 12f, C.muted).apply { setPadding(0, dp(6), 0, 0) })
        if (store != null) col.addView(button("Plan shots from these results", "collections", Look.QUIET) {
            d.dismiss(); showPlanSheet(libraryItems())
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
    }

    /** PROTOTYPE controls: smile suggestions, the detailed scan and the review queue. Local phone libraries only. */
    private fun addExpressionSection(col: LinearLayout, d: Dialog) {
        val st = store ?: return
        if (active?.isLocal != true) return
        col.addView(sectionTitle("Smiles and detailed moments (prototype)"))
        col.addView(label("Looks at mouth shape on faces found in your videos and only suggests. A suggestion does nothing until you accept it. Accuracy is not validated, and faces turned away are skipped.", 12f, C.text2))
        val sw = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(4)) }
        sw.addView(label("Suggest smiles when scanning videos", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        sw.addView(Switch(this).apply {
            isChecked = smileOn
            setOnCheckedChangeListener { _, on -> smileOn = on; prefs.edit().putBoolean("smile_on", on).apply() }
        })
        col.addView(sw)
        val sens = SmileLogic.Sensitivity.entries
        col.addView(Segmented(this, sens.map { it.label }, sens.indexOf(smileSensitivity)) { i ->
            smileSensitivity = sens[i]; prefs.edit().putString("smile_sens", smileSensitivity.name).apply()
        })
        if (scanningVideoFaces) {
            col.addView(button("Stop video scan", "refresh", Look.OUTLINE) { cancelVideoFaces = true; d.dismiss(); toast("Stopping after this video. Run it again to continue") }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        } else {
            val todo = st.videosWithoutMoments().filter { it.first !in inaccessibleIds }
            val frames = todo.sumOf { (VideoLogic.intervalTimestampsUs(it.third).size).toLong() }
            col.addView(button(if (todo.isEmpty()) "Detailed moments: nothing left to scan" else "Detailed scan: ${n(todo.size)} videos, about ${n(frames.toInt())} frames", "refresh", Look.QUIET) {
                if (todo.isEmpty()) toast("Every local video already has a detailed analysis") else { d.dismiss(); toast("Detailed scan started. It reads a frame every 2 seconds and can be stopped and resumed"); startVideoFaceScan(detailed = true) }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        val pending = st.suggestionCount()
        col.addView(button(if (pending == 0) "No suggestions to review" else "Review $pending suggestions", "photos", Look.QUIET) {
            if (pending == 0) toast("Nothing to review yet") else { d.dismiss(); showSuggestionsSheet() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        col.addView(button("Clear expression analysis", "trash", Look.OUTLINE) {
            if (scanningVideoFaces) { toast("Stop the video scan first"); return@button }
            Thread { st.clearExpressionAnalysis(); runOnUiThread { tagsDirty = true; toast("Suggestions and expression analysis cleared. Your own tags stay"); d.dismiss(); showTab(Tab.LIBRARY) } }.start()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    /** Add or remove whole-clip tags on [ids]. Built-in names first, then names already in use, then a free-text field. */
    private fun showTagSheet(ids: List<String>, done: () -> Unit) {
        val st = store ?: return
        if (ids.isEmpty()) { toast("Select something first"); return }
        val (d, box) = sheet()
        box.addView(label(if (ids.size == 1) "Tags" else "Tag ${n(ids.size)} items", 20f, C.text, true))
        box.addView(label("Saved only on this phone. Your original files are never changed.", 13f, C.text2), lp(4, 0))
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)
        box.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.5f).toInt()))
        var changed = false
        fun render() {
            col.removeAllViews()
            val per = ids.map { st.tagsOf(it).filter { t -> t.wholeClip && t.state == TagState.CONFIRMED } }
            fun count(kind: TagKind, name: String) = per.count { l -> l.any { it.kind == kind && TagLogic.key(it.name) == TagLogic.key(name) } }
            fun flip(kind: TagKind, name: String) {
                val everyone = count(kind, name) == ids.size
                ids.forEach { id -> if (everyone) st.removeTag(id, kind, st.tagsOf(id).firstOrNull { it.wholeClip && it.kind == kind && TagLogic.key(it.name) == TagLogic.key(name) }?.name ?: name) else st.addTag(id, kind, name) }
                changed = true; tagsDirty = true; render()
            }
            TagKind.entries.forEach { kind ->
                val inUse = TagLogic.namesInUse(tagMap.values.flatten(), kind)
                val names = (TagCatalog.builtins(kind) + inUse).distinctBy { TagLogic.key(it) }
                if (names.isEmpty()) return@forEach
                col.addView(sectionTitle(kind.label))
                val chips = names.map { nm ->
                    val c = count(kind, nm)
                    chip(if (c in 1 until ids.size) "$nm ($c)" else nm, c == ids.size) { flip(kind, nm) }
                }
                chips.chunked(3).forEach { row -> col.addView(scrollRow(row), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }) }
            }
        }
        render()
        val field = textField("Add your own tag, e.g. Grandma's house")
        box.addView(field, lp(10, 0).apply { height = dp(52) })
        fun addTyped() {
            val nm = TagLogic.clean(field.text.toString()) ?: return
            val kind = TagLogic.kindFor(nm)
            ids.forEach { st.addTag(it, kind, nm) }
            field.setText(""); changed = true; tagsDirty = true; ensureTags(); render()
        }
        val row = LinearLayout(this).apply { setPadding(0, dp(10), 0, 0) }
        row.addView(button("Add tag", "plus", Look.QUIET) { addTyped() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(button("Done", null, Look.PRIMARY) { d.dismiss(); tagsDirty = true; ensureTags(); if (changed) done() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(row)
        d.setOnDismissListener { if (changed) { tagsDirty = true; ensureTags() } }
        showSheet(d, box)
    }

    /** Review queue for model suggestions: play the range, accept or reject. */
    private fun showSuggestionsSheet() {
        val st = store ?: return
        val (d, box) = sheet()
        val list = st.suggestions().filter { it.file !in inaccessibleIds }
        box.addView(label("Review suggestions (prototype)", 20f, C.text, true))
        box.addView(label("A smile suggestion comes from mouth shape only and can be wrong. Accept to make it a real tag; reject so it is not suggested again.", 13f, C.text2), lp(4, 0))
        if (list.isEmpty()) {
            box.addView(label("Nothing waiting.", 14f, C.text2), lp(12, 0))
            box.addView(button("Close", null, Look.PRIMARY) { d.dismiss() }, lp(12, 0))
            showSheet(d, box); return
        }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)
        box.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.5f).toInt()))
        list.take(60).forEach { t ->
            val hit = photos.firstOrNull { it.id == t.file }
            val line = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            val nm = itemMeta[t.file]?.name ?: hit?.name ?: "Video"
            line.addView(label("$nm  ${VideoEditLogic.formatTimeMs(t.startMs)} – ${VideoEditLogic.formatTimeMs(t.endMs)}  ${t.name}", 14f, C.text))
            val acts = LinearLayout(this).apply { setPadding(0, dp(4), 0, 0) }
            fun act(text: String, color: Int, tap: () -> Unit) = label(text, 13f, color, true).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8)); background = shape(C.raised, 8); isClickable = true; setOnClickListener { tap() }
            }
            if (hit != null) acts.addView(act("Play", C.accent) { VideoPlayerDialog(this@MainActivity, hit, itemMeta[hit.id], null, t.startMs, t.endMs).show() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            acts.addView(act("Accept", C.accent) { st.setTagState(t.file, t.kind, t.name, t.startMs, t.endMs, TagState.CONFIRMED); tagsDirty = true; line.visibility = View.GONE }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            acts.addView(act("Reject", C.bad) { st.setTagState(t.file, t.kind, t.name, t.startMs, t.endMs, TagState.REJECTED); tagsDirty = true; line.visibility = View.GONE })
            line.addView(acts)
            col.addView(line)
        }
        if (list.size > 60) col.addView(label("${n(list.size - 60)} more after these.", 12f, C.muted))
        box.addView(button("Done", null, Look.PRIMARY) { d.dismiss(); ensureTags(); showTab(Tab.LIBRARY) }, lp(12, 0))
        showSheet(d, box)
    }

    /** Save a start/end range chosen in the video editor as a named moment. */
    private fun showMomentSheet(h: Hit, startMs: Long, endMs: Long) {
        val st = store ?: return
        val (d, box) = sheet()
        box.addView(label("Save moment", 20f, C.text, true))
        box.addView(label("${VideoEditLogic.formatTimeMs(startMs)} – ${VideoEditLogic.formatTimeMs(endMs)} of ${itemMeta[h.id]?.name ?: h.name}", 13f, C.text2), lp(4, 0))
        val field = textField("Label (optional), e.g. Summit reaction")
        box.addView(field, lp(12, 0).apply { height = dp(52) })
        box.addView(button("Save moment", null, Look.PRIMARY) {
            val id = st.addMoment(h.id, startMs, endMs, field.text.toString().trim().take(80))
            tagsDirty = true; d.dismiss(); toast(if (id > 0) "Moment saved. It is listed in the video's details" else "Could not save the moment")
        }, lp(14, 0))
        showSheet(d, box)
    }

    // ---- Transcripts (0.10.0) -----------------------------------------------------------------------------------

    private var transcriptFor: Hit? = null   // the video an open file picker is importing subtitles for

    /** Lines of a video's imported subtitles: search them, play one, or save one as a moment. */
    private fun showTranscriptSheet(h: Hit) {
        val st = store ?: return
        val cues = st.transcriptOf(h.id)
        val (d, box) = sheet()
        box.addView(label("Transcript", 20f, C.text, true))
        box.addView(label(itemMeta[h.id]?.name ?: h.name, 13f, C.text2), lp(4, 0))
        fun importButton(text: String, look: Look) = button(text, null, look) {
            transcriptFor = h; d.dismiss()
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 3)
        }
        if (cues.isEmpty()) {
            box.addView(label("No transcript yet. The phone does not listen to videos: import subtitles made on the PC or by another tool, a .srt or .vtt file timed to this video. The file is read here and nothing is uploaded.", 13f, C.text2), lp(8, 0))
            box.addView(importButton("Import .srt or .vtt", Look.PRIMARY), lp(14, 0))
            box.addView(button("Close", null, Look.QUIET) { d.dismiss() }, lp(8, 0))
            showSheet(d, box); return
        }
        val shownMax = 80
        box.addView(label("${n(cues.size)} lines. Search the words, then play a line or save it as a moment.", 13f, C.text2), lp(4, 0))
        val field = textField("Search the transcript")
        box.addView(field, lp(10, 0).apply { height = dp(52) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.4f).toInt()).apply { topMargin = dp(8) })
        val dur = itemMeta[h.id]?.durationMs
        fun act(text: String, tap: () -> Unit) = label(text, 13f, C.accent, true).apply { setPadding(0, dp(8), dp(18), dp(8)); isClickable = true; setOnClickListener { tap() } }
        fun draw() {
            list.removeAllViews()
            val w = TranscriptSearch.words(field.text.toString())
            val shown = if (w.isEmpty()) cues else cues.filter { TranscriptSearch.matches(it.text, w) }
            if (shown.isEmpty()) list.addView(label("No line has those words.", 14f, C.text2))
            shown.take(shownMax).forEach { c ->
                val (from, to) = SubtitleParser.momentRange(c, dur)
                list.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(2))
                    addView(label(VideoEditLogic.formatTimeMs(c.startMs) + " – " + VideoEditLogic.formatTimeMs(c.endMs), 12f, C.muted, true))
                    addView(label(c.text, 14f, C.text), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) })
                    addView(LinearLayout(context).apply {
                        addView(act("Play") { VideoPlayerDialog(this@MainActivity, h, itemMeta[h.id], null, from, to).show() })
                        addView(act("Save as moment") {
                            val id = st.addMoment(h.id, from, to, c.text.take(80), "transcript")
                            if (id > 0) tagsDirty = true
                            toast(if (id > 0) "Saved as a moment. It is listed in the video's details" else "Could not save the moment")
                        })
                    })
                })
            }
            if (shown.size > shownMax) list.addView(label("Showing the first $shownMax of ${n(shown.size)} lines. Type more words to narrow it.", 12f, C.muted).apply { setPadding(0, dp(8), 0, 0) })
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { draw() }
        })
        draw()
        val row = LinearLayout(this).apply { setPadding(0, dp(10), 0, 0) }
        row.addView(button("Close", null, Look.OUTLINE) { d.dismiss() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(importButton("Replace", Look.QUIET), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(row)
        box.addView(label("Remove transcript", 13f, C.bad, true).apply {
            gravity = Gravity.CENTER; setPadding(dp(8), dp(12), dp(8), dp(4)); isClickable = true
            setOnClickListener { st.deleteTranscript(h.id); d.dismiss(); toast("Transcript removed from this phone's index. The subtitle file itself was not touched") }
        })
        showSheet(d, box)
    }

    /** Reads a subtitle file the user picked (at most 5 MB), stores its lines for the video, and reopens the sheet. */
    private fun importTranscript(h: Hit, uri: Uri) {
        val st = store ?: return
        toast("Reading the subtitles…")
        Thread {
            val res = runCatching {
                val bytes = contentResolver.openInputStream(uri)?.use { ins ->
                    val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024); var total = 0
                    while (true) {
                        val got = ins.read(buf); if (got <= 0) break
                        total += got
                        if (total > SubtitleParser.MAX_BYTES) throw java.io.IOException("That file is over ${SubtitleParser.MAX_BYTES / 1_000_000} MB, too big for subtitles")
                        out.write(buf, 0, got)
                    }
                    out.toByteArray()
                } ?: throw java.io.IOException("Could not open the file")
                SubtitleParser.parse(SubtitleParser.decode(bytes))
            }
            val p = res.getOrNull()
            when {
                p == null -> toast(res.exceptionOrNull()?.message ?: "Could not read the file")
                p.cues.isEmpty() -> toast("No subtitle lines found. Pick a .srt or .vtt file" + if (p.skipped > 0) " (${p.skipped} blocks could not be read)" else "")
                else -> {
                    st.replaceTranscript(h.id, p.cues)
                    val dur = itemMeta[h.id]?.durationMs
                    toast("Imported ${n(p.cues.size)} lines" +
                        (if (p.skipped > 0) ", ${p.skipped} blocks skipped as unreadable" else "") +
                        (if (p.truncated) ", only the first ${n(SubtitleParser.MAX_CUES)} lines were kept" else "") +
                        (if (dur != null && dur > 0 && p.cues.maxOf { it.endMs } > dur + 5000) ". Warning: the lines run past the end of this video, so the file may belong to another video" else ""))
                    runOnUiThread { showTranscriptSheet(h) }
                }
            }
        }.start()
    }

    private fun addTripsBlock(col: LinearLayout, st: Store) {
        col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(22), dp(20), dp(8))
            addView(label("Trips", 13f, C.muted, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(label("New trip", 13f, C.accent, true).apply { setPadding(dp(8), dp(6), dp(8), dp(6)); isClickable = true; setOnClickListener { showTripDialog(st) } })
        })
        val trips = st.trips()
        if (trips.isEmpty()) col.addView(label("A trip is a date range. Tap one to show only what was captured in it.", 14f, C.text2).apply { setPadding(dp(20), 0, dp(20), dp(12)) })
        trips.forEach { t ->
            val inside = photos.count { it.id !in inaccessibleIds && DateLogic.matches(itemMeta[it.id]?.dateMs, t.startMs, t.endMs) }
            col.addView(card(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(t.title, 16f, C.text, true))
                    addView(label("${dayText(t.startMs).ifEmpty { "…" }} to ${dayText(t.endMs).ifEmpty { "…" }} · ${n(inside)} items" + if (t.notes.isNotBlank()) " · ${t.notes}" else "", 13f, C.text2), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(FrameLayout(context).apply {
                    contentDescription = "Delete trip ${t.title}"; isClickable = true
                    addView(icon("trash", C.muted, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
                    setOnClickListener { st.deleteTrip(t.id); showTab(Tab.COLLECTIONS) }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            }).apply {
                isClickable = true; pressable()
                setOnClickListener { galleryState = galleryState.copy(fromMs = t.startMs, toMs = t.endMs); dateLabel = t.title; showTab(Tab.LIBRARY) }
            }, lp())
        }
    }

    private fun showTripDialog(st: Store) {
        val (d, box) = sheet()
        box.addView(label("New trip", 20f, C.text, true))
        box.addView(label("A trip is only a date range and a name on this phone. Nothing is moved.", 13f, C.text2), lp(4, 0))
        val title = textField("Name, e.g. Manali, June 2026")
        val from = textField("First day (yyyy-mm-dd)")
        val to = textField("Last day (yyyy-mm-dd)")
        val notes = textField("Notes (optional)")
        listOf(title, from, to, notes).forEachIndexed { i, v -> box.addView(v, lp(if (i == 0) 12 else 8, 0).apply { height = dp(52) }) }
        box.addView(button("Save trip", null, Look.PRIMARY) {
            val f = from.text.toString().trim(); val t = to.text.toString().trim()
            val fromMs = if (f.isEmpty()) null else DateLogic.parseDay(f, false)
            val toMs = if (t.isEmpty()) null else DateLogic.parseDay(t, true)
            when {
                title.text.isBlank() -> toast("Give the trip a name")
                f.isEmpty() && t.isEmpty() -> toast("Add at least one date")
                (f.isNotEmpty() && fromMs == null) || (t.isNotEmpty() && toMs == null) -> toast("Use the form 2026-06-01")
                fromMs != null && toMs != null && fromMs > toMs -> toast("The first day is after the last day")
                else -> { st.addTrip(title.text.toString(), fromMs, toMs, notes.text.toString()); d.dismiss(); showTab(Tab.COLLECTIONS) }
            }
        }, lp(14, 0))
        showSheet(d, box)
    }

    // ---- Shot plans ---------------------------------------------------------------------------------------------

    private fun shotInputs(hits: List<Hit>): List<ShotInput> {
        val st = store ?: return emptyList()
        ensureTags()
        val favs = st.favoriteIds()
        return hits.mapNotNull { h ->
            val m = itemMeta[h.id] ?: return@mapNotNull null
            if (m.mediaType != "video" || h.id in inaccessibleIds) return@mapNotNull null
            ShotInput(h.id, m.name, m.ratio, m.durationMs, m.dateMs, m.width, m.height, m.hasAudio, h.id in favs, tagMap[h.id].orEmpty(), momentMap[h.id].orEmpty())
        }
    }

    private fun showPlanSheet(hits: List<Hit>) {
        val inputs = shotInputs(hits)
        if (inputs.isEmpty()) { toast("No videos here to plan. Select videos, or filter to videos first"); return }
        val (d, box) = sheet()
        box.addView(label("Plan shots", 20f, C.text, true))
        box.addView(label("${n(inputs.size)} videos. A suggested order from tags, favourites, moments and shape. The plan is a list: nothing is edited and nothing leaves this phone until you export it or make a video, and a made video is always a new copy.", 13f, C.text2), lp(4, 0))
        box.addView(sectionTitle("Destinations"))
        val destRow = LinearLayout(this)
        val preview = label("", 12f, C.text)
        val previewScroll = ScrollView(this).apply { addView(preview) }
        var plans: List<ShotPlan> = emptyList()
        fun refresh() {
            plans = Destinations.all.filter { it.name in planDests }.map { ShotPlanner.build(inputs, it, planTargetMs) }
            preview.text = if (plans.isEmpty()) "Pick at least one destination." else PlanExport.text(plans)
        }
        fun drawDests() {
            destRow.removeAllViews()
            Destinations.all.forEach { dest ->
                destRow.addView(chip(dest.label, dest.name in planDests) {
                    planDests = if (dest.name in planDests) planDests - dest.name else planDests + dest.name
                    drawDests(); refresh()
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
            }
        }
        drawDests()
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(destRow) })
        box.addView(sectionTitle("Target length"))
        val lengths = listOf(15, 30, 60, 90)
        box.addView(Segmented(this, lengths.map { "$it s" }, lengths.indexOf((planTargetMs / 1000L).toInt()).coerceAtLeast(0)) { i -> planTargetMs = lengths[i] * 1000L; refresh() })
        box.addView(previewScroll, LinearLayout.LayoutParams(MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.3f).toInt()).apply { topMargin = dp(12) })
        refresh()
        box.addView(button("Make video from this plan", null, Look.QUIET) {
            if (plans.isEmpty()) { toast("Pick a destination"); return@button }
            d.dismiss(); makePlanVideos(plans)
        }, lp(12, 0))
        val row = LinearLayout(this).apply { setPadding(0, dp(12), 0, 0) }
        row.addView(button("Close", null, Look.OUTLINE) { d.dismiss() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(button("Export files", "download", Look.PRIMARY) {
            if (plans.isEmpty()) { toast("Pick a destination"); return@button }
            d.dismiss(); exportPlans(inputs)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(row)
        showSheet(d, box)
    }

    /** Re-checks access, rebuilds the plans from what is still readable, and writes CSV + JSON to Downloads/Find My Photos. */
    private fun exportPlans(inputs: List<ShotInput>) {
        val destinations = Destinations.all.filter { it.name in planDests }
        val target = planTargetMs
        Thread {
            val readable = inputs.filter { canRead(it.id) }
            val skipped = inputs.size - readable.size
            val plans = destinations.map { ShotPlanner.build(readable, it, target) }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
            fun write(name: String, mime: String, text: String): Boolean {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Find My Photos")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                return runCatching { contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null }.getOrDefault(false)
            }
            val title = active?.title ?: ""
            val ok = readable.isNotEmpty() &&
                write("shot-plan-$stamp.csv", "text/csv", PlanExport.csv(plans)) &&
                write("shot-plan-$stamp.json", "application/json", PlanExport.json(plans, "Shot plan $title".trim())) &&
                write("shot-plan-$stamp-board.csv", "text/csv", PlanExport.boardCsv(plans, title)) &&
                write("shot-plan-$stamp-checklist.txt", "text/plain", PlanExport.checklist(plans))
            toast(when {
                readable.isEmpty() -> "None of those videos are readable right now, so nothing was exported"
                !ok -> "Could not write the files to Downloads"
                skipped > 0 -> "Exported to Downloads/Find My Photos ($skipped videos skipped: no access)"
                else -> "Exported to Downloads/Find My Photos: shot-plan-$stamp (plan CSV, JSON, board CSV and checklist)"
            })
        }.start()
    }

    private fun canRead(id: String) =
        runCatching { contentResolver.query(Uri.parse(id), arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true }.getOrDefault(false)

    /**
     * Puts each plan's shots together into a new video in Movies/Find My Photos, one per destination.
     * Drive items and clips that are no longer readable are left out and counted. The sources are only read.
     */
    private fun makePlanVideos(plans: List<ShotPlan>) {
        val jobs = plans.map { it to ComposeLogic.partsOf(it) }.filter { it.second.isNotEmpty() }
        if (jobs.isEmpty()) { toast("None of these shots are videos on this phone, so there is nothing to put together"); return }
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        val (d, box) = sheet()
        d.setCancelable(false)
        val status = label("Starting…", 14f, C.text2)
        box.addView(label("Making video", 20f, C.text, true))
        box.addView(status, lp(8, 0))
        box.addView(button("Cancel", null, Look.OUTLINE) { cancel.set(true); status.text = "Cancelling…" }, lp(14, 0))
        showSheet(d, box)
        Thread {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
            val saved = ArrayList<String>()
            var skipped = 0
            var problem: String? = null
            for ((i, job) in jobs.withIndex()) {
                if (cancel.get()) break
                val (plan, all) = job
                val shape = ComposeShape.byName(plan.destination.name) ?: continue
                val parts = all.filter { canRead(it.uri) }
                skipped += plan.rows.size - parts.size
                if (parts.isEmpty()) { problem = "None of the videos for ${plan.destination.label} are readable right now"; continue }
                val temp = java.io.File(cacheDir, "tmp_plan_${System.currentTimeMillis()}.mp4")
                try {
                    val made = VideoCompose.render(this, parts, shape, VideoCompose.Fit.CROP, temp, { cancel.get() }) { pct ->
                        runOnUiThread { status.text = "${plan.destination.label}: $pct% (${i + 1} of ${jobs.size})" }
                    }
                    val name = ComposeLogic.planVideoName(plan.destination.name, stamp)
                    VideoCompose.saveToMovies(this, temp, name) { cancel.get() }
                    saved += "$name (${made.width}x${made.height})"
                } catch (e: Exception) {
                    if (!cancel.get()) problem = "${plan.destination.label}: ${e.message ?: "this phone's video encoder refused the job"}"
                } finally {
                    temp.delete()
                }
            }
            runOnUiThread { d.dismiss() }
            toast(buildString {
                if (saved.isNotEmpty()) append("Saved to Movies/Find My Photos: ").append(saved.joinToString(", "))
                else append(if (cancel.get()) "Cancelled" else "No video was made")
                if (skipped > 0) append(" · $skipped shots skipped (not on this phone or no access)")
                problem?.let { append(" · ").append(it) }
            })
        }.start()
    }

    private fun savePresetDialog() {
        val (d, box) = sheet()
        box.addView(label("Save filter preset", 20f, C.text, true))
        val field = EditText(this).apply {
            hint = "e.g. Instagram Portrait"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 16f; setSingleLine()
            setPadding(dp(14), 0, dp(14), 0); background = shape(C.bg, 12, C.line)
        }
        box.addView(field, lp(14, 0).apply { height = dp(52) })
        box.addView(button("Save", null, Look.PRIMARY) {
            val nm = field.text.toString().trim()
            if (nm.isBlank()) return@button
            val json = org.json.JSONObject()
                .put("q", galleryState.query)
                .put("ori", galleryState.orientation.name)
                .put("fmt", galleryState.format.name)
                .put("sort", galleryState.sort.name)
                .put("folder", galleryState.folder ?: "")
                .put("shape", filter?.name ?: "")
                .put("customW", custom?.takeIf { filter === it }?.ratios?.firstOrNull()?.toDouble() ?: 0.0)
                .put("mediaType", videoState.mediaType.name)
                .put("duration", videoState.duration.name)
                .put("resolution", videoState.resolution.name)
                .put("audio", videoState.audio.name)
                .put("minFps", videoState.minFps?.toDouble() ?: -1.0)
                .put("tThemes", org.json.JSONArray(tagState.themes.toList()))
                .put("tMoods", org.json.JSONArray(tagState.moods.toList()))
                .put("tExpr", org.json.JSONArray(tagState.expressions.toList()))
                .put("tCustom", org.json.JSONArray(tagState.custom.toList()))
                .put("untagged", tagState.untaggedOnly)
                .put("notAnalysed", tagState.notAnalysed)
                .put("fromMs", galleryState.fromMs ?: -1L)
                .put("toMs", galleryState.toMs ?: -1L)
                .toString()
            store?.savePreset(nm, json)
            d.dismiss(); toast("Saved preset \"$nm\"")
        }, lp(14, 0))
        showSheet(d, box)
    }

    private fun applyPresetJson(raw: String) {
        runCatching {
            val o = org.json.JSONObject(raw)
            galleryState = GalleryFilterState(
                query = o.optString("q", ""),
                orientation = OrientationFilter.entries.firstOrNull { it.name == o.optString("ori") } ?: OrientationFilter.ALL,
                format = FormatFilter.entries.firstOrNull { it.name == o.optString("fmt") } ?: FormatFilter.ALL,
                sort = SortOrder.entries.firstOrNull { it.name == o.optString("sort") } ?: SortOrder.NEWEST,
                folder = o.optString("folder", "").ifBlank { null },
                fromMs = o.optLong("fromMs", -1L).takeIf { it >= 0L },
                toMs = o.optLong("toMs", -1L).takeIf { it >= 0L }
            )
            dateLabel = if (galleryState.fromMs != null || galleryState.toMs != null) "Saved range" else null
            fun names(k: String): Set<String> = o.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { TagLogic.clean(a.optString(it)) }.toSet() } ?: emptySet()
            tagState = TagFilterState(names("tThemes"), names("tMoods"), names("tExpr"), names("tCustom"), o.optBoolean("untagged", false), o.optBoolean("notAnalysed", false))
            videoState = VideoFilterState(
                mediaType = MediaTypeFilter.entries.firstOrNull { it.name == o.optString("mediaType") } ?: MediaTypeFilter.ALL,
                duration = DurationPreset.entries.firstOrNull { it.name == o.optString("duration") } ?: DurationPreset.ANY,
                resolution = ResolutionPreset.entries.firstOrNull { it.name == o.optString("resolution") } ?: ResolutionPreset.ANY,
                audio = AudioFilter.entries.firstOrNull { it.name == o.optString("audio") } ?: AudioFilter.ANY,
                minFps = o.optDouble("minFps", -1.0).takeIf { it > 0.0 }?.toFloat()
            )
            val sName = o.optString("shape", "")
            val customRatio = o.optDouble("customW", 0.0).toFloat()
            filter = when {
                sName.isBlank() -> null
                (Shapes.platforms + Shapes.sizes).any { it.name == sName } -> (Shapes.platforms + Shapes.sizes).first { it.name == sName }
                customRatio > 0f -> Shape(sName, listOf(customRatio)).also { custom = it }
                else -> custom?.takeIf { it.name == sName }
            }
        }
    }

    // ---- collections ---------------------------------------------------------------------------------------

    private fun collectionsScreen(): View {
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(24)) }
        col.addView(header("Collections", active?.let { "Virtual lists in ${it.title}. Originals are never moved." } ?: "Pick a source first"))
        val st = store
        if (st == null) {
            col.addView(emptyBlock("No source selected", "Add a phone library or Drive link to use Favourites and Collections.", "Go to Sources", "folder") { showTab(Tab.SOURCES) })
            scroll.addView(col); return scroll
        }
        val favs = st.favorites()
        col.addView(card(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(context).apply { background = shape(C.raised, 12); addView(icon("heart_fill", C.accent, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)) }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("Favourites", 16f, C.text, true))
                addView(label("${n(favs.size)} items", 13f, C.text2), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(icon("chevron", C.muted, 18))
        }).apply {
            isClickable = true; pressable()
            setOnClickListener { openCollectionDialog("Favourites", favs) }
        }, lp())

        addTripsBlock(col, st)
        col.addView(label("Named collections", 13f, C.muted, true).apply { setPadding(dp(20), dp(22), dp(20), dp(8)) })
        val cols = st.collections()
        if (cols.isEmpty()) col.addView(label("No collections yet. Create one or long-press photos in Library.", 14f, C.text2).apply { setPadding(dp(20), 0, dp(20), dp(12)) })
        cols.forEach { c ->
            col.addView(card(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(c.name, 16f, C.text, true))
                    addView(label("${n(c.count)} items", 13f, C.text2), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(FrameLayout(context).apply {
                    contentDescription = "Delete ${c.name}"; isClickable = true
                    addView(icon("trash", C.muted, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
                    setOnClickListener { st.deleteCollection(c.id); showTab(Tab.COLLECTIONS) }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            }).apply {
                isClickable = true; pressable()
                setOnClickListener { openCollectionDialog(c.name, st.collectionItems(c.id)) }
            }, lp(8))
        }
        col.addView(button("New collection", "plus", Look.PRIMARY) { createCollectionDialog() }, lp(14))

        // Recent views & recent exports with explicit clear controls
        val recentViews = st.recentActivity("view", 24)
        val recentExports = st.recentActivity("export", 24)
        if (recentViews.isNotEmpty()) {
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(22), dp(20), dp(8))
                addView(label("Recently viewed (${recentViews.size})", 13f, C.muted, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(label("Clear", 12f, C.accent, true).apply { setPadding(dp(8), dp(4), dp(4), dp(4)); isClickable = true; setOnClickListener { st.clearActivity("view"); showTab(Tab.COLLECTIONS) } })
            })
            col.addView(card(label("Tap to browse recently viewed photos", 14f, C.text)).apply {
                isClickable = true; pressable(); setOnClickListener { openCollectionDialog("Recently viewed", recentViews) }
            }, lp(0))
        }
        if (recentExports.isNotEmpty()) {
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(8))
                addView(label("Recently exported (${recentExports.size})", 13f, C.muted, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(label("Clear", 12f, C.accent, true).apply { setPadding(dp(8), dp(4), dp(4), dp(4)); isClickable = true; setOnClickListener { st.clearActivity("export"); showTab(Tab.COLLECTIONS) } })
            })
            col.addView(card(label("Tap to browse recently saved copies", 14f, C.text)).apply {
                isClickable = true; pressable(); setOnClickListener { openCollectionDialog("Recently exported", recentExports) }
            }, lp(0))
        }

        scroll.addView(col)
        return scroll
    }

    private fun createCollectionDialog(initialAdd: List<String> = emptyList()) {
        val (d, box) = sheet()
        box.addView(label("New collection", 20f, C.text, true))
        val field = EditText(this).apply {
            hint = "Collection name"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 16f; setSingleLine()
            setPadding(dp(14), 0, dp(14), 0); background = shape(C.bg, 12, C.line)
        }
        box.addView(field, lp(14, 0).apply { height = dp(52) })
        box.addView(button("Create", null, Look.PRIMARY) {
            val nm = field.text.toString().trim()
            if (nm.isBlank()) return@button
            val cid = store?.createCollection(nm)
            if (cid == null) { toast("A collection with that name already exists"); return@button }
            if (initialAdd.isNotEmpty()) store?.addToCollection(cid, initialAdd)
            d.dismiss(); showTab(currentTab)
        }, lp(14, 0))
        showSheet(d, box)
    }

    private fun addToCollectionDialog(fileIds: List<String>) {
        val st = store ?: return
        val cols = st.collections()
        val (d, box) = sheet()
        box.addView(label("Add ${fileIds.size} to collection", 20f, C.text, true))
        cols.forEach { c ->
            box.addView(button("${c.name} (${c.count})", "collections", Look.QUIET) {
                st.addToCollection(c.id, fileIds); d.dismiss(); selectedIds.clear(); selectionMode = false; toast("Added to ${c.name}"); showTab(Tab.LIBRARY)
            }, lp(8, 0))
        }
        box.addView(button("Create new collection…", "plus", Look.PRIMARY) { d.dismiss(); createCollectionDialog(fileIds) }, lp(12, 0))
        showSheet(d, box)
    }

    private fun openCollectionDialog(title: String, items: List<Hit>) {
        val d = fullDialog()
        val list = listScreen()
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        top.addView(backRow(title, d))
        top.addView(label("${n(items.size)} items", 13f, C.muted).apply { setPadding(dp(20), 0, 0, dp(10)) })
        if (items.isNotEmpty()) {
            top.addView(button("Save ${n(items.size)} to my phone", "download", Look.QUIET) { saveAll(items) { toast(it) } }, lp(0).apply { bottomMargin = dp(10) })
        }
        val grid = GridRows(items, 3, ::photoCell) { v, h, i ->
            bindPhoto(v, h, i, review = false, collection = { items }) { lastId ->
                revealInList(list, items, 3, lastId)
            }
        }
        list.addHeaderView(top, null, false)
        list.adapter = grid
        d.setOnDismissListener { if (detail === d) detail = null; if (currentTab == Tab.COLLECTIONS) showTab(Tab.COLLECTIONS) }
        d.setContentView(list); d.show()
    }

    /** The total is the number of items of the chosen media type, so "2 of 2 videos fit 9:16", not "of 14". */
    private fun libraryCountText(shownCount: Int): String {
        val total = when (videoState.mediaType) {
            MediaTypeFilter.ALL -> photos.size
            MediaTypeFilter.VIDEOS -> photos.count { VideoLogic.isVideo(itemMeta[it.id]) }
            MediaTypeFilter.PHOTOS -> photos.count { !VideoLogic.isVideo(itemMeta[it.id]) }
        }
        return PhotoLogic.mediaCountText(shownCount, total, videoState.mediaType, filter?.name)
    }

    private fun mediaSummary(photoAndVideoCount: Int, faces: Int, videos: Int): String =
        PhotoLogic.scanSummary(photoAndVideoCount - videos, videos, faces, ::n)

    private fun emptyState(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(32), dp(24), dp(24))
        addView(EmptyArt(context), LinearLayout.LayoutParams(dp(240), dp(180)))
        addView(label("Find yourself in any photo folder", 20f, C.text, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        addView(label("Paste a Google Drive link or scan this phone. Faces are matched on your device and your photos are not uploaded.", 14f, C.text2).apply { gravity = Gravity.CENTER; setLineSpacing(dp(3).toFloat(), 1f) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        addView(button("Add a Drive link", "link") { addLinkDialog() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(24) })
        addView(button("Scan this phone", "phone", Look.OUTLINE) { useLocal() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        reveal()
    }

    private fun scanCard(src: Source): View {
        val (cnt, faces) = store?.counts() ?: (0 to 0)
        // Compact single-row card once media is indexed and not actively scanning (more space for the grid).
        if (!scanning && cnt > 0) {
            val sub = label(mediaSummary(cnt, faces, store?.videoCount() ?: 0), 13f, C.text2).also { scanSub = it }
            val scanBtn = button("Scan", "refresh", Look.QUIET) { toggleScan(src) }.apply {
                minimumHeight = dp(38); setPadding(dp(12), 0, dp(12), 0)
            }
            scanAction = scanBtn.getChildAt(scanBtn.childCount - 1) as TextView
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(sub)
            }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                addView(scanBtn)
            }
            return card(row).apply { setPadding(dp(14), dp(10), dp(10), dp(10)) }
        }
        val sv = ScanView(this).also { scanView = it; it.idle = !scanning }
        val title = label("", 17f, C.text, true).also { scanTitle = it }
        val sub = label("", 13f, C.text2).also { scanSub = it }
        val act = button("", null, Look.QUIET) { toggleScan(src) }
        scanAction = (act.getChildAt(act.childCount - 1) as TextView)
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            addView(title); addView(sub, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(12) }); addView(act)
        }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; addView(sv, LinearLayout.LayoutParams(dp(112), dp(112))); addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }) }
        paintScan()
        return card(row).apply { setPadding(dp(12), dp(12), dp(16), dp(12)) }
    }

    private fun paintScan() {
        val (cnt, faces) = store?.counts() ?: (0 to 0)
        if (scanning) {
            scanTitle?.text = "Looking through media"; scanSub?.text = if (scanTotal == 0) scanNote else "${n(scanDone)} of ${n(scanTotal)}" + eta(); scanAction?.text = "Pause"
            scanView?.setProgress(if (scanTotal == 0) 0f else scanDone / scanTotal.toFloat())
        } else {
            scanTitle?.text = if (cnt == 0) "Let's take a look" else "All set. Go find yourself"
            scanSub?.text = if (cnt == 0) "One scan, then searching is instant" else mediaSummary(cnt, faces, store?.videoCount() ?: 0)
            scanAction?.text = if (cnt == 0) "Start scan" else "Scan for new media"
            scanView?.setProgress(if (cnt == 0) 0f else 1f)
        }
        scanView?.idle = !scanning
    }

    private fun eta(): String {
        if (scanDone < 8) return ""
        val left = (System.currentTimeMillis() - scanStart) / scanDone * (scanTotal - scanDone) / 60000
        return if (left < 1) ", under a minute left" else ", about $left min left"
    }

    /** Friendly empty screen: a picture, one line, one button. */
    private fun emptyBlock(title: String, line: String, cta: String, ic: String, go: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(24), dp(24), dp(24))
        addView(EmptyArt(context), LinearLayout.LayoutParams(dp(200), dp(150)))
        addView(label(title, 18f, C.text, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        addView(label(line, 14f, C.text2).apply { gravity = Gravity.CENTER; setLineSpacing(dp(3).toFloat(), 1f) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        addView(button(cta, ic, Look.OUTLINE) { go() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(20) })
        reveal()
    }

    // ---- people --------------------------------------------------------------------------------------------

    private fun peopleScreen(): View {
        val list = listScreen()
        val st = store
        val (cnt, faces) = st?.counts() ?: (0 to 0)
        list.addHeaderView(header("People", if (cnt == 0) "Scan a source to group the faces in it" else "Sorted on your phone. Tap one to find their photos."), null, false)
        if (st == null || cnt == 0) {
            list.addFooterView(emptyBlock("No faces yet", "Scan a folder and I'll sort the faces into people for you.", "Go to Library", "photos") { showTab(0) }, null, false)
            list.adapter = noRows<Person>(); return list
        }
        val loading = label("Grouping faces", 14f, C.muted).apply { setPadding(dp(20), dp(8), 0, dp(8)) }
        list.addHeaderView(loading, null, false)
        list.adapter = noRows<Person>()
        Thread {
            val found = if (people != null && peopleFaces == faces) people!! else st.people().also { people = it; peopleFaces = faces }
            names = st.names()
            runOnUiThread {
                if (currentTab != Tab.PEOPLE) return@runOnUiThread
                loading.text = if (found.isEmpty()) "No one shows up in two or more photos yet" else "${found.size} faces I keep seeing"
                list.adapter = GridRows(found, 3, { personCell() }) { v, p, i -> bindPerson(v, p, i) }
            }
        }.start()
        return list
    }

    private fun personCell(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(8), 0, dp(8))
        addView(Square(context).apply { id = personAvatarId; setBackgroundColor(C.surface); circle() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(8), 0, dp(8), 0) })
        addView(label("", 14f, C.text, true).also { it.id = personNameId }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        addView(label("", 12f, C.muted).also { it.id = personCountId }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
    }

    private fun bindPerson(v: View, p: Person, index: Int) {
        val img = v.findViewById<Square>(personAvatarId)
        val bytes = store?.crop(p.coverRow)
        if (bytes != null) img.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) else img.setImageBitmap(p.files.firstOrNull()?.let { thumbOf(it) })
        val title = personTitle(p, index + 1)
        v.findViewById<TextView>(personNameId).text = title
        v.findViewById<TextView>(personCountId).text = "${n(p.files.size)} photos"
        v.setOnClickListener { openPerson(p, index + 1) }; v.pressable(); v.contentDescription = "$title, ${p.files.size} photos"
        v.alpha = 0f; v.animate().alpha(1f).setStartDelay(minOf(index, 9) * 20L).setDuration(260).start()
    }

    /** The name the user gave this person, else "Person 3". */
    private fun personTitle(p: Person, number: Int): String =
        names.filter { dot(it.second, p.centroid) >= 0.6f }.maxByOrNull { dot(it.second, p.centroid) }?.first ?: "Person $number"

    private fun renameDialog(p: Person, current: String, done: (String) -> Unit) {
        val (d, box) = sheet()
        box.addView(label("Name this person", 20f, C.text, true))
        val field = EditText(this).apply {
            setText(current); hint = "A name"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 16f; setSingleLine()
            setPadding(dp(14), 0, dp(14), 0); background = shape(C.bg, 12, C.line); inputType = InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSelection(text.length)
        }
        box.addView(field, lp(16, 0).apply { height = dp(52) })
        box.addView(label("Leave it empty to go back to the number.", 13f, C.muted), lp(8, 0))
        box.addView(button("Save", null, Look.PRIMARY) {
            val name = field.text.toString().trim()
            Thread { store?.rename(p.centroid, name); names = store?.names() ?: emptyList(); runOnUiThread { d.dismiss(); done(name) } }.start()
        }, lp(16, 0))
        showSheet(d, box)
    }

    private fun openPerson(p: Person, number: Int) {
        val nameMap = photos.associate { it.id to it.name }
        val hits = p.files.map { Hit(it, nameMap[it] ?: it, 0f) }
        val d = fullDialog()
        val list = listScreen()
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(8)) }
        lateinit var grid: GridRows<Hit>
        grid = GridRows(hits, 3, ::photoCell) { v, h, i ->
            bindPhoto(v, h, i, review = false, collection = { grid.items }) { lastId ->
                revealInList(list, grid.items, 3, lastId)
            }
        }
        val count = label("", 14f, C.text2).apply { setPadding(dp(20), dp(16), 0, dp(8)) }
        val say = label("", 13f, C.text2).apply { setPadding(dp(20), dp(8), dp(20), 0); visibility = View.GONE }
        val save = button("", "download", Look.QUIET) { saveAll(shown(hits)) { t -> runOnUiThread { say.text = t; say.visibility = View.VISIBLE } } }
        val saveText = save.getChildAt(save.childCount - 1) as TextView
        fun refresh() {   // person and shape together: the grid, the count and the Save button all follow the filter
            val v = shown(hits)
            grid.items = v; grid.notifyDataSetChanged()
            count.text = if (filter == null) "${n(hits.size)} photos" else "${n(v.size)} of ${n(hits.size)} photos fit ${filter?.name}"
            saveText.text = "Save ${n(v.size)} to my phone"; save.contentDescription = saveText.text; save.visibility = if (v.isEmpty()) View.GONE else View.VISIBLE
            say.visibility = View.GONE
            photoViewer?.takeIf { it.isShowing() }?.updateItems(v)
        }
        personRefreshCb = ::refresh
        val back = backRow(personTitle(p, number), d)
        val titleView = back.getChildAt(back.childCount - 1) as TextView
        top.addView(back)
        top.addView(label(if (titleView.text.startsWith("Person ")) "Add a name" else "Rename", 14f, C.accent, true).apply {
            setPadding(dp(20), 0, dp(20), dp(12)); minHeight = dp(44); gravity = Gravity.CENTER_VERTICAL; isClickable = true
            setOnClickListener {
                val current = if (titleView.text.startsWith("Person ")) "" else titleView.text.toString()
                renameDialog(p, current) { name -> titleView.text = name.ifBlank { "Person $number" }; text = if (name.isBlank()) "Add a name" else "Rename" }
            }
        })
        d.setOnDismissListener {
            personRefreshCb = null
            if (detail === d) detail = null
            if (currentTab == Tab.PEOPLE) showTab(Tab.PEOPLE)   // the People grid shows the new name
        }
        top.addView(button("This is me", "check") {
            refs.clear(); refCrops.clear(); refs.add(p.centroid); store?.crop(p.coverRow)?.let { refCrops.add(it) }
            d.dismiss(); showTab(2); runMatch()
        }, lp(0))
        top.addView(label("Only photos shaped like", 13f, C.muted).apply { setPadding(dp(20), dp(20), 0, dp(8)) })
        top.addView(filterBar { refresh() })
        top.addView(count)
        top.addView(save, lp(0)); top.addView(say)
        refresh()
        list.addHeaderView(top, null, false)
        list.adapter = grid
        d.setContentView(list); d.show()
    }

    private fun fullDialog() = Dialog(this, android.R.style.Theme_Material_NoActionBar).apply {
        window?.setBackgroundDrawable(ColorDrawable(C.bg)); window?.statusBarColor = C.bg; detail = this
        window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    }

    private fun backRow(title: String, d: Dialog) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(12), dp(20), dp(8))
        addView(FrameLayout(context).apply { addView(icon("back", C.text, 24), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)); contentDescription = "Back"; isClickable = true; setOnClickListener { d.dismiss() } }, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(label(title, 22f, C.text, true))
    }

    // ---- find me -------------------------------------------------------------------------------------------

    private fun findScreen(): View {
        val list = listScreen()
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        head.addView(header("Find me", active?.let { "Looking in ${it.title}" } ?: "Pick a source first"))
        val faces = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (refCrops.isEmpty() && refs.isEmpty()) {
            faces.addView(label("A selfie works best. Or pick a few clear photos of you. More photos means better matches.", 14f, C.text2).apply { setLineSpacing(dp(3).toFloat(), 1f) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        } else {
            refCrops.forEach { b -> faces.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(BitmapFactory.decodeByteArray(b, 0, b.size)); circle() }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(8) }) }
            faces.addView(label(if (refs.size == 1) "Looking for this face" else "Looking for ${refs.size} faces", 14f, C.text2).apply { setPadding(dp(4), 0, 0, 0) })
            faces.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            faces.addView(label("Start over", 13f, C.accent, true).apply { setPadding(dp(12), dp(12), 0, dp(12)); setOnClickListener { refs.clear(); refCrops.clear(); results = emptyList(); searched = false; showTab(2) } })
        }
        head.addView(card(faces), lp())
        val acts = LinearLayout(this)
        acts.addView(button("Selfie", "camera") { takeSelfie() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        acts.addView(button("Choose photos", "photos", Look.OUTLINE) { pickPhotos() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        head.addView(acts, lp(12))
        head.addView(label("How picky should I be?", 13f, C.muted).apply { setPadding(dp(20), dp(20), 0, dp(8)) })
        head.addView(Segmented(this, listOf("Strict", "Balanced", "Loose"), strict) { strict = it; if (refs.isNotEmpty()) runMatch() }, lp())
        head.addView(label("Only photos & videos shaped like", 13f, C.muted).apply { setPadding(dp(20), dp(20), 0, dp(8)) })
        head.addView(filterBar { showTab(2) })
        val unScannedVideos = if (active?.isLocal == true) store?.videosWithoutFaces().orEmpty() else emptyList()
        if (scanningVideoFaces || unScannedVideos.isNotEmpty()) {
            val vTitle = if (scanningVideoFaces) "Scanning videos for faces…" else "Include videos in Find me"
            val vSub = if (scanningVideoFaces) "${n(videoFaceDone)} of ${n(videoFaceTotal)} videos checked (sampling up to 6 frames each)"
                       else "${n(unScannedVideos.size)} videos haven't been scanned for faces yet. Samples up to 6 keyframes per video to save battery."
            val vStatus = label(vSub, 12f, C.text2).also { videoFaceStatus = it }
            val vBtn = button(if (scanningVideoFaces) "Stop video scan" else "Scan videos for faces", "refresh", Look.QUIET) {
                if (scanningVideoFaces) cancelVideoFaces = true else startVideoFaceScan()
            }
            head.addView(card(label(vTitle, 14f, C.text, true), vStatus, vBtn), lp(14))
        }
        statusView = label(statusLine(), 14f, C.text2).apply { setPadding(dp(20), dp(20), dp(20), dp(8)) }
        head.addView(statusView)
        val view = shown(results)
        val strong = view.filter { it.score >= STRONG }; val maybe = view.filter { it.score < STRONG }
        if (strong.isNotEmpty()) head.addView(button("Save ${n(strong.size)} to my phone", "download", Look.QUIET) { saveAll(strong) }, lp(0).also { it.bottomMargin = dp(8) })
        if (refs.isEmpty()) head.addView(emptyBlock("Nobody here yet", "Take a quick selfie and I'll search ${active?.title ?: "your photos"} for you.", "Take a selfie", "camera") { takeSelfie() })
        else if (searched && results.isEmpty()) head.addView(emptyBlock("No luck this time", "Try Loose, or add another photo of you from a different angle.", "Choose photos", "photos") { pickPhotos() })
        list.addHeaderView(head, null, false)
        list.adapter = GridRows(strong, 3, ::photoCell) { v, h, i ->
            bindPhoto(v, h, i, review = true, collection = { strong }) { lastId ->
                revealInList(list, strong, 3, lastId)
            }
        }
        if (maybe.isNotEmpty()) list.addFooterView(maybeBlock(maybe), null, false)
        return list
    }

    /** "Maybe you": weaker matches, shown apart so the strong ones stay clean. Capped at 60. */
    private fun maybeBlock(maybe: List<Hit>): View {
        val visible = maybe.take(60)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), 0) }
        box.addView(label("Maybe you, ${n(maybe.size)}", 15f, C.text, true).apply { setPadding(dp(4), 0, 0, 0) })
        box.addView(label("Open one and tell me if it's you. I learn from it.", 13f, C.muted).apply { setPadding(dp(4), dp(2), 0, dp(8)) })
        visible.chunked(3).forEach { rowItems ->
            val row = LinearLayout(this)
            for (k in 0 until 3) {
                val h = rowItems.getOrNull(k)
                val cell = Square(this)
                row.addView(cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
                if (h == null) cell.visibility = View.INVISIBLE else bindPhoto(cell, h, k, review = true, collection = { visible })
            }
            box.addView(row)
        }
        return box
    }

    private fun statusLine() = when {
        active == null -> "Add a Drive link or scan this phone, then come back"
        refs.isEmpty() -> ""
        results.isEmpty() && searched -> "Nothing in ${n(store?.counts()?.first ?: 0)} items" + (if (scanning || scanningVideoFaces) ". The scan is still going" else "")
        results.isEmpty() -> "Looking"
        else -> shown(results).let { v ->
            val strong = v.filter { it.score >= STRONG }
            val vidCount = strong.count { PhotoLogic.isVideoFile(it.name, it.id, itemMeta[it.id]?.mediaType) }
            val picCount = strong.size - vidCount
            val breakdown = if (vidCount > 0) " (${n(picCount)} photos, ${n(vidCount)} videos)" else ""
            if (v.isEmpty()) "None of your ${n(results.size)} matches fit ${filter?.name}. Try another shape"
            else "Found you in ${n(strong.size)} ${if (vidCount > 0) "items" else "photos"}$breakdown" + (filter?.let { " that fit ${it.name}" } ?: "") + (if (v.any { it.score < STRONG }) ", plus some maybes" else "")
        }
    }

    private val smileModel = "yunet-landmarks-mouth-ratio-v1"

    /** Quick scan (a few keyframes) or the optional detailed-moments scan (a frame every 2 s). Stop keeps what is done; running it again resumes. */
    private fun startVideoFaceScan(detailed: Boolean = false) {
        if (scanningVideoFaces) return
        val st = store ?: return
        val src = active ?: return
        if (!src.isLocal) return
        val todo = (if (detailed) st.videosWithoutMoments() else st.videosWithoutFaces()).filter { it.first !in inaccessibleIds }
        if (todo.isEmpty()) { toast(if (detailed) "All videos already have a detailed analysis" else "All videos have already been checked"); return }
        scanningVideoFaces = true
        cancelVideoFaces = false
        videoFaceDone = 0
        videoFaceTotal = todo.size
        startForegroundService(Intent(this, ScanService::class.java).putExtra("done", 0).putExtra("total", todo.size))
        if (currentTab == Tab.FIND) showTab(Tab.FIND)
        Thread {
            var facesAdded = 0
            try {
                val engine = Engine.get(applicationContext)
                for ((vidId, _, durMs) in todo) {
                    if (cancelVideoFaces) break
                    val scan = localVideoScan(this, vidId, durMs, engine, if (detailed) 90 else 6, if (detailed) 2_000L else null) { cancelVideoFaces }
                    if (cancelVideoFaces) break   // a half-read clip is thrown away so the next run does it in full
                    if (scan.faces.isNotEmpty()) { st.replaceFaces(vidId, scan.faces); facesAdded += scan.faces.size }
                    if (scan.framesRead > 0) {
                        st.markAnalysed(vidId, "faces", if (scan.faces.isEmpty()) "noface" else "done")   // "no face" is a result, not a reason to scan again
                        if (detailed || smileOn) {
                            st.replaceObservations(vidId, scan.observations, smileModel)
                            if (smileOn) suggestSmiles(st, vidId, scan.observations, durMs, if (detailed) VideoLogic.sampleGapMs(durMs, 2_000L, 90) else ((durMs ?: 6_000L) / 5L))
                            st.markAnalysed(vidId, "expression", if (scan.observations.isEmpty()) "noface" else "done")
                        }
                        if (detailed) st.markAnalysed(vidId, "moments", "done")
                    }
                    videoFaceDone++
                    val doneNow = videoFaceDone
                    if (doneNow % 2 == 0 || doneNow == todo.size) {
                        startForegroundService(Intent(this, ScanService::class.java).putExtra("done", doneNow).putExtra("total", todo.size))
                        runOnUiThread {
                            videoFaceStatus?.text = "${n(doneNow)} of ${n(todo.size)} videos checked ($facesAdded faces found)"
                        }
                    }
                }
            } finally {
                scanningVideoFaces = false
                runOnUiThread {
                    stopService(Intent(this, ScanService::class.java))
                    people = null; tagsDirty = true
                    toast(if (cancelVideoFaces) "Video scan stopped. Run it again to continue ($facesAdded faces found)" else "Video scan done: $facesAdded faces found across ${todo.size} videos")
                    if (currentTab == Tab.FIND) showTab(Tab.FIND)
                    if (refs.isNotEmpty()) runMatch()
                }
            }
        }.start()
    }

    /** PROTOTYPE: turns wider-mouth moments into reviewable suggestions. Never changes results until the user accepts. */
    private fun suggestSmiles(st: Store, id: String, obs: List<FaceObservation>, durMs: Long?, gapMs: Long) {
        st.clearSuggestionsFor(id)
        val blocked = st.smileRangesBlocked(id)
        val rev = st.revisionOf(id)
        SmileLogic.smileRanges(obs, smileSensitivity, durMs, gapMs).forEach { r ->
            if (blocked.none { it.first <= r.last && r.first <= it.last })
                st.addTag(id, TagKind.EXPRESSION, "Smiling", r.first, r.last, TagState.SUGGESTED, "model", smileModel, rev)
        }
    }

    private fun takeSelfie() {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "findmine_selfie_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Find My Photos")
        }
        selfieUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        startActivityForResult(Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, selfieUri)
            .putExtra("android.intent.extras.CAMERA_FACING", 1).putExtra("android.intent.extra.USE_FRONT_CAMERA", true), 1)
    }

    private fun pickPhotos() {
        startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 2)
    }

    @Deprecated("framework result API; keeps the app free of extra libraries")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == 3) {   // a subtitle file for the transcript sheet
            val h = transcriptFor; transcriptFor = null
            val u = data?.data
            if (result == RESULT_OK && h != null && u != null) importTranscript(h, u)
            return
        }
        val uris = ArrayList<Uri>()
        if (request == 1) selfieUri?.let { if (result == RESULT_OK) uris.add(it) else contentResolver.delete(it, null, null) }
        if (request == 2 && result == RESULT_OK && data != null) {
            data.clipData?.let { for (i in 0 until it.itemCount) uris.add(it.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        showTab(2); setStatus("Looking at your face")
        Thread {
            val engine = Engine.get(applicationContext)
            val groups = ArrayList<List<Face>>()   // photos with several faces: the user picks theirs
            for (u in uris) {
                val bmp = runCatching { contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it) } }.getOrNull()
                val fs = bmp?.let { shrink(it) }?.let { engine.faces(it) } ?: emptyList()
                if (fs.size == 1) { refs.add(fs[0].feature); fs[0].crop?.let { refCrops.add(it) } } else if (fs.size > 1) groups.add(fs)
            }
            if (request == 1) selfieUri?.let { contentResolver.delete(it, null, null) }   // the selfie is not kept
            runOnUiThread { pickFaces(groups, 0) }
        }.start()
    }

    /** A photo with several faces: show them and let the user tap their own. */
    private fun pickFaces(groups: List<List<Face>>, i: Int) {
        if (i >= groups.size) {
            if (refs.isEmpty()) { setStatus("I couldn't find a face there. Try a clear, front-facing photo in good light."); toast("No face found") }
            else { findScreenBuzz(); if (currentTab == Tab.FIND) showTab(Tab.FIND); runMatch() }
            return
        }
        val (d, box) = sheet()
        box.addView(label("Which one is you?", 20f, C.text, true))
        box.addView(label("There's more than one face in this photo. Tap yours.", 14f, C.text2), lp(6, 0))
        val row = LinearLayout(this)
        groups[i].take(5).forEach { f ->
            val bytes = f.crop
            row.addView(Square(this).apply {
                circle(); pressable()
                bytes?.let { setImageBitmap(BitmapFactory.decodeByteArray(it, 0, it.size)) }
                setOnClickListener { refs.add(f.feature); bytes?.let { refCrops.add(it) }; d.dismiss(); pickFaces(groups, i + 1) }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        box.addView(row, lp(16, 0))
        box.addView(button("Skip this photo", null, Look.QUIET) { d.dismiss(); pickFaces(groups, i + 1) }, lp(16, 0))
        d.setOnCancelListener { pickFaces(groups, i + 1) }
        showSheet(d, box)
    }

    private fun findScreenBuzz() { body.buzz() }

    private fun shrink(b: Bitmap): Bitmap {
        val long = maxOf(b.width, b.height)
        return if (long > Drive.SIZE) Bitmap.createScaledBitmap(b, b.width * Drive.SIZE / long, b.height * Drive.SIZE / long, true) else b
    }

    private fun setStatus(t: String) = runOnUiThread { statusView?.text = t }

    private fun runMatch() {
        if (store == null) openStore()
        val st = store ?: run { setStatus("Add a source first, so I know where to look"); return }
        val floor = floatArrayOf(0.55f, 0.46f, 0.42f)[strict]
        val rejected = prefs.getStringSet("rej_$activeId", emptySet()) ?: emptySet()
        val mine = ArrayList(refs)
        Thread {
            val found = st.match(mine, floor).filter { it.id !in rejected }
            runOnUiThread { val first = results.isEmpty() && found.isNotEmpty(); results = found; searched = true; if (currentTab == Tab.FIND) showTab(Tab.FIND); if (first) body.buzz() }
        }.start()
    }

    /** Copies originals to Pictures/Find My Photos (photos) or Movies/Find My Photos (videos), streaming safely without filling RAM. */
    private fun saveAll(list: List<Hit>, say: (String) -> Unit = { setStatus(it) }) {
        if (list.isEmpty()) return
        if (savingBatch) { toast("An export is already running"); return }
        savingBatch = true
        val key = key()
        val metaSnap = HashMap(itemMeta)
        runOnUiThread { say("Saving ${n(list.size)} item${if (list.size == 1) "" else "s"}…") }
        Thread {
            try {
                var saved = 0; var skipped = 0; var renamed = 0; var failed = 0
                class Have(val name: String, val size: Long, val uri: Uri)

                fun loadHave(mediaUri: Uri, relPath: String): ArrayList<Have> {
                    val out = ArrayList<Have>()
                    contentResolver.query(
                        mediaUri,
                        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                        "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                        arrayOf("$relPath%"), null
                    )?.use { c ->
                        while (c.moveToNext()) out.add(Have(c.getString(1) ?: "", c.getLong(2), ContentUris.withAppendedId(mediaUri, c.getLong(0))))
                    }
                    return out
                }

                fun streamSha(uri: Uri): List<Byte>? = runCatching {
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    contentResolver.openInputStream(uri)?.use { ins ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            md.update(buf, 0, r)
                        }
                    } ?: return@runCatching null
                    md.digest().toList()
                }.getOrNull()

                fun streamSize(uri: Uri): Long? = runCatching {
                    contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                    }
                }.getOrNull()

                val havePhotos = loadHave(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/Find My Photos")
                val haveVideos = loadHave(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/Find My Photos")
                var lastUiUpdate = 0L

                for (h in list) {
                    if (h.id in inaccessibleIds) { skipped++; continue }
                    try {
                        val isVideo = PhotoLogic.isVideoFile(h.name, h.id, metaSnap[h.id]?.mediaType)
                        val relPath = PhotoLogic.exportRelativePath(isVideo)
                        val targetMedia = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        val have = if (isVideo) haveVideos else havePhotos
                        val mime = metaSnap[h.id]?.mime?.takeIf { it.isNotBlank() } ?: PhotoLogic.mimeForName(h.name)

                        if (h.id.startsWith("content://")) {
                            val srcUri = Uri.parse(h.id)
                            val srcSize = streamSize(srcUri) ?: metaSnap[h.id]?.sizeBytes
                            val like = PhotoLogic.sameNamePattern(h.name)
                            val candidates = if (srcSize != null) have.filter { like.matches(it.name) && it.size == srcSize } else emptyList()
                            var srcDigest: List<Byte>? = null
                            if (candidates.any { e ->
                                    srcDigest = srcDigest ?: streamSha(srcUri)
                                    srcDigest != null && streamSha(e.uri) == srcDigest
                                }) {
                                skipped++
                            } else {
                                val name = PhotoLogic.nextAvailableName(h.name, have.map { it.name }.toSet())
                                val values = ContentValues().apply {
                                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                                }
                                val dstUri = contentResolver.insert(targetMedia, values) ?: throw java.io.IOException("No storage space")
                                var written = 0L
                                try {
                                    contentResolver.openInputStream(srcUri)!!.use { ins ->
                                        contentResolver.openOutputStream(dstUri)!!.use { out ->
                                            val buf = ByteArray(64 * 1024)
                                            while (true) {
                                                val r = ins.read(buf)
                                                if (r <= 0) break
                                                out.write(buf, 0, r)
                                                written += r
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    runCatching { contentResolver.delete(dstUri, null, null) }
                                    throw e
                                }
                                saved++; if (name != h.name) renamed++
                                store?.recordActivity(h.id, "export")
                                have.add(Have(name, written, dstUri))
                            }
                        } else {
                            // Drive original (photos/videos)
                            val data = Drive.original(h.id, key)
                            val like = PhotoLogic.sameNamePattern(h.name)
                            val same = have.filter { like.matches(it.name) && it.size == data.size.toLong() }
                            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(data).toList()
                            if (same.any { e -> streamSha(e.uri) == sha }) {
                                skipped++
                            } else {
                                val name = PhotoLogic.nextAvailableName(h.name, have.map { it.name }.toSet())
                                val values = ContentValues().apply {
                                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                                }
                                val dstUri = contentResolver.insert(targetMedia, values) ?: throw java.io.IOException("No storage space")
                                try {
                                    contentResolver.openOutputStream(dstUri)!!.use { it.write(data) }
                                } catch (e: Exception) {
                                    runCatching { contentResolver.delete(dstUri, null, null) }
                                    throw e
                                }
                                saved++; if (name != h.name) renamed++
                                store?.recordActivity(h.id, "export")
                                have.add(Have(name, data.size.toLong(), dstUri))
                            }
                        }
                    } catch (e: Exception) { failed++ }
                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdate > 1500L && saved + skipped + failed < list.size) {
                        lastUiUpdate = now
                        val prog = "Saving ${n(saved + skipped + failed)} of ${n(list.size)}"
                        runOnUiThread { setStatus(prog) }
                    }
                }
                val summary = "Saved ${n(saved)}" +
                    (if (skipped > 0) ", $skipped already there" else "") +
                    (if (renamed > 0) ", $renamed renamed" else "") +
                    (if (failed > 0) ", $failed failed" else "")
                runOnUiThread { say(summary); body.buzz() }
            } finally {
                savingBatch = false
            }
        }.start()
    }

    // ---- sources -------------------------------------------------------------------------------------------

    private fun sourcesScreen(): View {
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(24)) }
        col.addView(header("Sources", "Where to look for your photos"))
        col.addView(label("This phone", 13f, C.muted).apply { setPadding(dp(20), dp(8), 0, dp(8)) })
        col.addView(sourceCard(sources.firstOrNull { it.isLocal } ?: Source(LOCAL, "This phone", ""), "phone"), lp())
        col.addView(label("Google Drive links", 13f, C.muted).apply { setPadding(dp(20), dp(24), 0, dp(8)) })
        val drives = sources.filter { !it.isLocal }
        if (drives.isEmpty()) col.addView(label("Folders shared as Anyone with the link work here.", 14f, C.text2).apply { setPadding(dp(20), 0, dp(20), dp(12)) })
        drives.forEachIndexed { i, s -> col.addView(sourceCard(s, "link").also { it.reveal(i) }, lp(if (i == 0) 0 else 10)) }
        col.addView(button("Add a Drive link", "plus", Look.PRIMARY) { addLinkDialog() }, lp(16))
        scroll.addView(col)
        return scroll
    }

    private fun sourceCard(s: Source, ic: String): View {
        val st = Store(this, s.id); val (cnt, faces) = st.counts(); val videos = st.videoCount(); st.close()
        val isActive = s.id == activeId
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(s.title, 16f, C.text, true))
            addView(label(if (cnt == 0) "Not scanned yet" else mediaSummary(cnt, faces, videos), 13f, C.text2), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(context).apply { background = shape(C.raised, 12); addView(icon(ic, C.text, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)) }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) })
            addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (isActive) addView(label("Active", 12f, C.accent, true).apply { setPadding(dp(10), dp(6), dp(10), dp(6)); background = shape(0x26F2A93B, 8) })
            if (!s.isLocal) addView(FrameLayout(context).apply { contentDescription = "Remove ${s.title}"; isClickable = true; addView(icon("trash", C.muted, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)); setOnClickListener { removeSource(s) } }, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        return card(row).apply {
            background = shape(C.surface, 16, if (isActive) 0x66F2A93B else C.line)
            isClickable = true; pressable()
            setOnClickListener { if (s.isLocal) useLocal() else { setActive(s); showTab(0) } }
        }
    }

    private fun setActive(s: Source) {
        activeId = s.id; prefs.edit().putString("active", s.id).apply(); openStore()
        results = emptyList(); searched = false; people = null
    }

    private fun sheet(): Pair<Dialog, LinearLayout> {
        val d = Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE); window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(20)); background = shape(C.surface, 20, C.line) }
        return d to box
    }
    private fun showSheet(d: Dialog, box: LinearLayout) { d.setContentView(box); d.show(); d.window?.setLayout((resources.displayMetrics.widthPixels * 0.9f).toInt(), WRAP_CONTENT) }

    private fun removeSource(s: Source) {
        val (d, box) = sheet()
        box.addView(label("Remove ${s.title}", 18f, C.text, true))
        box.addView(label("This clears what the app learned from this folder. Nothing is deleted from Drive.", 14f, C.text2).apply { setLineSpacing(dp(3).toFloat(), 1f) }, lp(8, 0))
        val row = LinearLayout(this)
        row.addView(button("Cancel", null, Look.OUTLINE) { d.dismiss() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(button("Remove", null, Look.PRIMARY) {
            d.dismiss(); store?.close(); store = null; deleteDatabase("folder_${s.id}.db"); sources.remove(s); Sources.save(this, sources)
            if (activeId == s.id) { activeId = sources.firstOrNull()?.id; prefs.edit().putString("active", activeId).apply() }
            openStore(); showTab(3)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        box.addView(row, lp(20, 0)); showSheet(d, box)
    }

    private fun addLinkDialog() {
        val (d, box) = sheet()
        box.addView(label("Add a Drive link", 20f, C.text, true))
        box.addView(label("The folder must be shared as Anyone with the link.", 14f, C.text2), lp(6, 0))
        val field = EditText(this).apply {
            hint = "drive.google.com/drive/folders/…"; setHintTextColor(C.muted); setTextColor(C.text); textSize = 15f; setSingleLine()
            setPadding(dp(14), 0, dp(14), 0); background = shape(C.bg, 12, C.line); inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(field, lp(16, 0).apply { height = dp(52) })
        val bad = label("", 13f, C.bad).apply { visibility = View.GONE }
        box.addView(bad, lp(8, 0))
        val row = LinearLayout(this)
        row.addView(button("Paste", null, Look.OUTLINE) {
            val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text
            if (clip != null) field.setText(clip)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(button("Add and scan", null, Look.PRIMARY) {
            val id = Drive.folderId(field.text.toString())
            if (id == null) { bad.text = "That is not a Google Drive folder link"; bad.visibility = View.VISIBLE; return@button }
            if (key().isBlank()) { bad.text = "This build has no Drive key"; bad.visibility = View.VISIBLE; return@button }
            if (sources.none { it.id == id }) { sources.add(Source(id, "Drive folder", field.text.toString().trim())); Sources.save(this, sources) }
            d.dismiss(); setActive(sources.first { it.id == id }); showTab(0); startScan(active!!)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.4f).apply { leftMargin = dp(6) })
        box.addView(row, lp(16, 0)); showSheet(d, box)
    }

    private fun useLocal() {
        if (sources.none { it.isLocal }) { sources.add(0, Source(LOCAL, "This phone", "")); Sources.save(this, sources) }
        setActive(sources.first { it.isLocal }); showTab(0)
        if ((store?.counts()?.first ?: 0) == 0) startScan(active!!)
    }

    private fun openStore() {
        store?.close()
        store = active?.let { Store(this, it.id) }
        photos = store?.all() ?: emptyList()
        itemMeta = store?.allMeta() ?: emptyMap()
        selectedIds.clear()
        selectionMode = false
        store?.let { st -> active?.let { refreshDimensions(st, it); probeInaccessibleMedia(st, it) } }
    }

    private val triedDimensions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Photos scanned before 0.4.1/0.8.1 may miss exact ratio or size/date/folder metadata. Refresh once in the background without touching faces or names. */
    private fun refreshDimensions(st: Store, src: Source) {
        if (!triedDimensions.add(src.id)) return
        Thread {
            try {
                val todo = st.unrefreshed()
                val found = HashMap<String, Float>()
                if (todo.isNotEmpty()) {
                    if (src.isLocal) for (id in todo) localRatio(this, id)?.let { found[id] = it }
                    else { val want = todo.toHashSet(); for (f in Drive.list(src.id, key()) {}) if (f.id in want) f.ratio?.let { found[f.id] = it } }
                    if (found.isNotEmpty()) st.setRatios(found)
                }

                // Backfill size, date, dimensions, folder, MIME for existing local media upgraded from v0.4.1.
                var metaUpdated = 0
                if (src.isLocal) {
                    val missing = st.missingMeta()
                    if (missing.isNotEmpty()) {
                        val batch = ArrayList<ItemMeta>()
                        for ((id, nm) in missing) {
                            val r = found[id]
                            val m = if (id.contains("/video/")) localVideoMetaAndThumb(this, id, nm)?.first
                                    else localItemMeta(this, id, nm, r)
                            if (m != null) batch.add(m)
                        }
                        if (batch.isNotEmpty()) {
                            st.updateMeta(batch)
                            metaUpdated = batch.size
                        }
                    }
                }

                if (found.size < todo.size) triedDimensions.remove(src.id)   // some were unreadable (offline, moved): try again next time
                if (found.isNotEmpty() || metaUpdated > 0) {
                    runOnUiThread {
                        if (store !== st || activeId != src.id) return@runOnUiThread
                        refreshPhotos()
                        personRefreshCb?.invoke()
                        if (currentTab == Tab.FIND) showTab(Tab.FIND)
                    }
                }
            } catch (e: Exception) { triedDimensions.remove(src.id) }   // offline or the store was closed
        }.start()
    }

    // ---- scanning ------------------------------------------------------------------------------------------

    private fun toggleScan(src: Source) { if (scanning) cancel = true else startScan(src) }

    private fun startScan(src: Source) {
        if (scanning) return
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notif", false) && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("asked_notif", true).apply()   // lets the scan show progress while the screen is off
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 8); return
        }
        if (src.isLocal) {
            if (!hasImagePermission() && !hasVideoPermission()) {
                if (Build.VERSION.SDK_INT >= 33) {
                    val req = if (Build.VERSION.SDK_INT >= 34) {
                        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    } else {
                        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
                    }
                    requestPermissions(req, 7)
                } else {
                    requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 7)
                }
                return
            }
            // Ask once for video permission on upgrade when image permission was already granted earlier.
            if (Build.VERSION.SDK_INT >= 33 && !hasVideoPermission() && !prefs.getBoolean("asked_video", false)) {
                prefs.edit().putBoolean("asked_video", true).apply()
                requestVideoPermission(); return
            }
        }
        val st = store ?: return
        val key = key()
        cancel = false; scanning = true; scanDone = 0; scanTotal = 0; scanNote = "Listing photos"
        scanStart = System.currentTimeMillis(); lastNote = 0
        startForegroundService(Intent(this, ScanService::class.java))   // keeps the scan running with the screen off
        paintScan()
        Thread {
            var problem: String? = null
            val failed = AtomicInteger()
            try {
                val files = if (src.isLocal) {
                    val canImg = hasImagePermission()
                    val canVid = hasVideoPermission()
                    val imgs = if (canImg) localImages(this, includeScreenshots) else emptyList()
                    val vids = if (canVid) localVideos(this, includeScreenshots) else emptyList()
                    // Forget deleted items only with full access: under partial access the rest are hidden, not deleted.
                    if (fullAccess(Manifest.permission.READ_MEDIA_IMAGES) && imgs.isNotEmpty()) st.pruneByType(imgs.map { it.id }.toSet(), "photo")
                    if (fullAccess(Manifest.permission.READ_MEDIA_VIDEO) && vids.isNotEmpty()) st.pruneByType(vids.map { it.id }.toSet(), "video")
                    imgs + vids
                } else {
                    if (src.title == "Drive folder") runCatching { org.json.JSONObject(String(Drive.get("https://www.googleapis.com/drive/v3/files/${src.id}?fields=name&supportsAllDrives=true&key=$key"))).getString("name") }.getOrNull()
                        ?.let { src.title = it; Sources.save(this, sources) }
                    val listed = Drive.list(src.id, key) { c -> scanNote = "Listing folder: ${n(c)} found"; runOnUiThread { paintScan() } }
                    if (listed.isNotEmpty()) st.prune(listed.map { it.id }.toSet())
                    listed
                }
                val todo = files.filter { !st.has(it.id) }
                scanTotal = todo.size; scanNote = ""
                val pool = Executors.newFixedThreadPool(if (src.isLocal) 2 else 4)   // one shared engine, so extra threads only help downloads
                val engine = Engine.get(applicationContext)
                runOnUiThread { paintScan() }
                for (f in todo) pool.execute {
                    if (!cancel) {
                        try {
                            val isLocalVideo = src.isLocal && f.id.contains("/video/")
                            if (isLocalVideo) {
                                val res = localVideoMetaAndThumb(this, f.id, f.name)
                                if (res != null) {
                                    val (vm, vThumb) = res
                                    st.add(f.id, f.name, vThumb ?: ByteArray(0), emptyList(), vm.ratio ?: 1f, vm.ratio != null)
                                    st.updateMeta(listOf(vm))
                                }
                            } else {
                                val bmp = try { if (src.isLocal) localBitmap(this, f.id) else Drive.image(f, key) }
                                    catch (e: Exception) { Thread.sleep(1500); if (src.isLocal) localBitmap(this, f.id) else Drive.image(f, key) }   // one retry
                                val thumb = smallJpeg(bmp)
                                val exact = if (src.isLocal) localRatio(this, f.id) else f.ratio   // the original's shape, not the scaled copy's
                                st.add(f.id, f.name, thumb, engine.faces(bmp), exact ?: (bmp.width.toFloat() / bmp.height), exact != null)
                                if (src.isLocal) localItemMeta(this, f.id, f.name, exact)?.let { st.updateMeta(listOf(it)) }
                                bmp.recycle()
                                if (scanDone % 4 == 0) { val tb = BitmapFactory.decodeByteArray(thumb, 0, thumb.size); runOnUiThread { scanView?.fly(tb) } }
                            }
                        } catch (e: Exception) { failed.incrementAndGet(); problem = e.message }
                        val done = synchronized(this@MainActivity) { ++scanDone }
                        if (done % 3 == 0 || done == todo.size) runOnUiThread { paintScan() }
                        val now = System.currentTimeMillis()
                        if (now - lastNote > 2000) { lastNote = now; startForegroundService(Intent(this, ScanService::class.java).putExtra("done", done).putExtra("total", todo.size)) }
                        if (done % 40 == 0) refreshPhotos()
                    }
                }
                pool.shutdown(); pool.awaitTermination(7, TimeUnit.DAYS)
            } catch (e: Exception) { problem = e.message ?: e.toString() }
            runOnUiThread {
                scanning = false; stopService(Intent(this, ScanService::class.java))
                people = null; photos = store?.all() ?: emptyList(); itemMeta = store?.allMeta() ?: emptyMap()
                if (currentTab == Tab.LIBRARY) showTab(Tab.LIBRARY)
                val msg = when { failed.get() > 0 -> "${failed.get()} photos could not be read. Scan again to retry"; problem != null -> "Scan problem: $problem"; cancel -> "Scan stopped"; else -> null }
                msg?.let { toast(it) }
                if (!cancel && failed.get() == 0 && problem == null) body.buzz()
                if (refs.isNotEmpty()) runMatch()
            }
        }.start()
    }

    private fun refreshPhotos() {
        val st = store ?: return
        val all = st.all()
        val meta = st.allMeta()
        runOnUiThread {
            if (store !== st) return@runOnUiThread
            photos = all
            itemMeta = meta
            val v = libraryItems()
            libAdapter?.let { it.items = v; it.notifyDataSetChanged() }
            libCountView?.text = libraryCountText(v.size)
            if (currentTab == Tab.LIBRARY) photoViewer?.takeIf { it.isShowing() }?.updateItems(v)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 8) { active?.let { startScan(it) }; return }
        if (code == 9) {
            if (hasVideoPermission()) active?.let { startScan(it) }
            else toast("Video access is off — photos still work normally")
            if (currentTab == Tab.LIBRARY) showTab(Tab.LIBRARY)
            return
        }
        if (code == 7) {
            if (hasImagePermission() || hasVideoPermission()) active?.let { startScan(it) }
            else toast("Allow photo or video access to scan this phone")
        }
    }

    // ---- viewer --------------------------------------------------------------------------------------------

    private fun openViewer(items: List<Hit>, startId: String, review: Boolean = false, onClosed: (String?) -> Unit = {}) {
        photoViewer?.dismiss()
        val srcId = activeId
        val cb = ViewerCallbacks(
            thumbOf = { id -> thumbOf(id) },
            sourceTitle = { active?.title ?: "Library" },
            driveKey = { key() },
            storeProvider = { store },
            namedPeople = { names },
            onReject = { h ->
                val rk = "rej_$srcId"
                prefs.edit().putStringSet(rk, (prefs.getStringSet(rk, emptySet()) ?: emptySet()) + h.id).apply()
                results = results.filter { it.id != h.id }
            },
            onConfirm = { h ->
                store?.faceFor(h.id, refs)?.let { refs.add(it) }
                runMatch()
            },
            onSaveSingle = { h, cancelFlag, onProgress, onDone ->
                saveSingle(h, cancelFlag, onProgress, onDone)
            },
            onClosed = { lastId ->
                photoViewer = null
                if (review && currentTab == Tab.FIND) showTab(Tab.FIND)
                onClosed(lastId)
            },
            isFavorite = { id -> store?.isFavorite(id) == true },
            onToggleFavorite = { id -> store?.toggleFavorite(id) == true },
            onViewed = { id -> Thread { store?.recordActivity(id, "view") }.start() },
            onEdit = { h ->
                val k = key()
                PhotoEditorDialog(this, h, { maxSide ->
                    runCatching {
                        if (h.id.startsWith("content://")) localBitmap(this, h.id, maxSide)
                        else Drive.decode(Drive.original(h.id, k), true)
                    }.getOrNull()
                }, loadAtMost = { maxSide ->
                    runCatching {
                        if (h.id.startsWith("content://")) localBitmap(this, h.id, maxSide, atMost = true)
                        else Drive.decode(Drive.original(h.id, k), true)
                    }.getOrNull()
                }) { store?.recordActivity(h.id, "export") }.show()
            },
            onEditVideo = { h ->
                val dur = itemMeta[h.id]?.durationMs ?: 0L
                VideoEditorDialog(this, h, dur, itemMeta[h.id]?.sizeBytes) { s0, e0 -> showMomentSheet(h, s0, e0) }.show()
            },
            onPlayVideo = { h ->
                VideoPlayerDialog(this, h, itemMeta[h.id]).show()
            },
            videoDurationOf = { id -> itemMeta[id]?.durationMs },
            tagSummary = { id -> TagLogic.summary(store?.tagsOf(id).orEmpty()) },
            onEditTags = { h -> showTagSheet(listOf(h.id)) { tagsDirty = true; if (currentTab == Tab.LIBRARY) showTab(Tab.LIBRARY) } },
            momentsOf = { id -> store?.momentsOf(id).orEmpty() },
            onPlayMoment = { h, from, to -> VideoPlayerDialog(this, h, itemMeta[h.id], null, from, to).show() },
            onDeleteMoment = { mid -> store?.deleteMoment(mid); tagsDirty = true },
            onTranscript = { h -> showTranscriptSheet(h) }
        )
        val pv = PhotoViewer(this, items, startId, review, cb)
        photoViewer = pv
        pv.show()
    }

    /** Duplicate-safe single original save with cancellation support (reuses SHA-256 + size check). */
    private fun saveSingle(
        h: Hit,
        cancelFlag: java.util.concurrent.atomic.AtomicBoolean,
        onProgress: (String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        val key = key()
        Thread {
            try {
                if (!h.id.startsWith("content://")) onProgress("Downloading original…")
                val data = if (h.id.startsWith("content://")) {
                    contentResolver.openInputStream(Uri.parse(h.id))!!.use { it.readBytes() }
                } else {
                    Drive.original(h.id, key)
                }
                if (cancelFlag.get()) { onDone(false, "Cancelled"); return@Thread }
                onProgress("Checking duplicates…")
                class Have(val name: String, val size: Long, val uri: Uri)
                val have = ArrayList<Have>()
                val media = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                contentResolver.query(
                    media,
                    arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE),
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("Pictures/Find My Photos%"), null
                )?.use { c ->
                    while (c.moveToNext()) have.add(Have(c.getString(1) ?: "", c.getLong(2), ContentUris.withAppendedId(media, c.getLong(0))))
                }
                fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).toList()
                val like = PhotoLogic.sameNamePattern(h.name)
                val same = have.filter { like.matches(it.name) && it.size == data.size.toLong() }
                var digest: List<Byte>? = null
                if (same.any { e ->
                        digest = digest ?: sha(data)
                        runCatching { sha(contentResolver.openInputStream(e.uri)!!.use { it.readBytes() }) == digest }.getOrDefault(false)
                    }) {
                    onDone(true, "Already saved in Pictures/Find My Photos")
                    return@Thread
                }
                val name = PhotoLogic.nextAvailableName(h.name, have.map { it.name }.toSet())
                val mime = PhotoLogic.mimeForName(h.name)
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Find My Photos")
                }
                val uri = contentResolver.insert(media, values) ?: throw java.io.IOException("Not enough storage")
                try {
                    contentResolver.openOutputStream(uri)!!.use { it.write(data) }
                } catch (e: Exception) {
                    runCatching { contentResolver.delete(uri, null, null) }
                    throw e
                }
                val renamedNote = if (name != h.name) " as $name" else ""
                store?.recordActivity(h.id, "export")
                onDone(true, "Saved$renamedNote to Pictures/Find My Photos")
            } catch (e: Exception) {
                if (cancelFlag.get()) onDone(false, "Cancelled")
                else onDone(false, e.message ?: "Could not save original")
            }
        }.start()
    }

    // ---- first run -----------------------------------------------------------------------------------------

    private fun onboarding(host: FrameLayout) {
        val pages = listOf(
            Triple("Hi, I'm your photo finder", "Point me at a folder full of photos. I'll find the ones you're in.", "find"),
            Triple("Drive link or this phone", "Paste a Google Drive link, or let me look through this phone. Nothing gets uploaded, ever.", "link"),
            Triple("Say cheese", "Take one selfie and I'll do the rest. Faces are matched on this phone, nowhere else.", "camera"))
        var page = 0
        val veil = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.bg); setPadding(dp(28), dp(48), dp(28), dp(32)); isClickable = true }
        val stage = FrameLayout(this)
        val dots = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val dotViews = pages.map { View(this).also { v -> dots.addView(v, LinearLayout.LayoutParams(dp(8), dp(8)).apply { setMargins(dp(4), 0, dp(4), 0) }) } }
        val next = button("Next", null) { }
        val nextText = next.getChildAt(next.childCount - 1) as TextView
        fun finish() { prefs.edit().putBoolean("onboarded", true).apply(); veil.animate().alpha(0f).translationY(dp(24).toFloat()).setDuration(260).setInterpolator(EASE).withEndAction { host.removeView(veil) }.start() }
        fun show(i: Int, dir: Int) {
            val (t, line, ic) = pages[i]
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                val art = FrameLayout(context).apply { background = shape(C.surface, 60, C.line); addView(icon(ic, C.accent, 56), FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER)) }
                addView(art, LinearLayout.LayoutParams(dp(120), dp(120)).apply { topMargin = dp(40); bottomMargin = dp(40) })
                addView(label(t, 28f, C.text, true).apply { gravity = Gravity.CENTER })
                addView(label(line, 16f, C.text2).apply { gravity = Gravity.CENTER; setLineSpacing(dp(4).toFloat(), 1f) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
                // the icon pops in so the page feels alive
                art.scaleX = 0.6f; art.scaleY = 0.6f; art.animate().scaleX(1f).scaleY(1f).setDuration(420).setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
                alpha = 0f; translationX = dir * dp(40).toFloat(); animate().alpha(1f).translationX(0f).setDuration(300).setInterpolator(EASE).start()
            }
            stage.removeAllViews(); stage.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            dotViews.forEachIndexed { k, d -> d.background = shape(if (k == i) C.accent else C.raised, 4) }
            nextText.text = if (i == pages.lastIndex) "Let's go" else "Next"
        }
        next.setOnClickListener { if (page == pages.lastIndex) finish() else show(++page, 1) }
        veil.addView(label("Skip", 14f, C.text2, true).apply { setPadding(dp(12), dp(12), dp(12), dp(12)); setOnClickListener { finish() } }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.END })
        veil.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        veil.addView(dots, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(24) })
        veil.addView(next, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        host.addView(veil, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        show(0, 0)
    }
}
