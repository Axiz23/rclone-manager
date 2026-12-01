package app.rclonemgr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.format.Formatter
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.PopupMenu
import android.widget.PopupWindow
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SearchView
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import java.io.File
import java.io.IOException
import java.text.Collator
import java.util.concurrent.Executors

/** Main screen: file browser for device storage and the server's remotes, with a navigation drawer. */
class FilesActivity : BaseActivity() {
    private class Base(val title: String, val path: String)

    private lateinit var drawer: DrawerLayout
    private lateinit var tb: MaterialToolbar
    private lateinit var crumbs: LinearLayout
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var rv: RecyclerView
    private lateinit var stateBox: View
    private lateinit var stateText: TextView
    private lateinit var grantBtn: Button
    private lateinit var navList: RecyclerView
    private lateinit var adapter: FileAdapter
    private lateinit var navAdapter: NavAdapter

    private var bases: List<Base> = emptyList()
    private var loc = Loc(null, Environment.getExternalStorageDirectory().path)
    private var entries: List<Entry> = emptyList()
    private var shown: List<Entry> = emptyList()
    private var query = ""
    private val selected = LinkedHashSet<String>()
    private var selecting = false          // multi-select mode (long-press a file or folder)
    /** The folder the list on screen belongs to. While another folder loads, `loc` already points there. */
    private var listLoc: Loc? = null
    private var loading = false
    private var permShown = false
    private var loadId = 0
    private val ioList = Executors.newFixedThreadPool(2)
    private val ioOps = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var searchItem: MenuItem? = null
    private var pickMode = false

    private var btnAction: (() -> Unit)? = null
    private var cfgSig = ""
    private var pendingPick: ((Loc) -> Unit)? = null
    private val folderPicker = registerForActivityResult(MediaActions.PickFolder()) { l ->
        if (l != null) pendingPick?.invoke(l)
        pendingPick = null
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_files)
        applyInsets(findViewById(R.id.root), findViewById(R.id.appbar))
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(R.id.navFrame)) { v, i ->
            val s = i.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, s.top, 0, s.bottom)
            WindowInsetsCompat.CONSUMED
        }
        drawer = findViewById(R.id.drawer); tb = findViewById(R.id.toolbar)
        crumbs = findViewById(R.id.crumbs); crumbScroll = findViewById(R.id.crumbScroll)
        swipe = findViewById(R.id.swipe); rv = findViewById(R.id.rv)
        stateBox = findViewById(R.id.stateBox); stateText = findViewById(R.id.stateText); grantBtn = findViewById(R.id.grantBtn)
        navList = findViewById(R.id.navList)
        pickMode = intent.getBooleanExtra("pick", false)
        if (pickMode) setupPickBar()

        adapter = FileAdapter({ listLoc ?: loc }, { selected }, { !pickMode }, { onItemClick(it) }, { onItemLong(it) }, { e, v -> showItemMenu(e, v) })
        rv.adapter = adapter
        rv.setHasFixedSize(true)
        findViewById<FastScrollView>(R.id.fastScroll).attach(rv)
        applyMode()
        swipe.setOnRefreshListener { load() }

        navAdapter = NavAdapter({ loc }) { onNavClick(it) }
        navList.layoutManager = LinearLayoutManager(this)
        navList.adapter = navAdapter
        buildNav()
        Remotes.refresh(this) { if (it != null) buildNav() }

        tb.setNavigationOnClickListener { onNavIcon() }
        tb.setOnMenuItemClickListener { onMenu(it.itemId) }
        setMode(false)
        grantBtn.setOnClickListener { btnAction?.invoke() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { onBack() }
        })
        navigate(loc)
    }

    override fun onStart() {
        super.onStart()
        buildNav()
        val sig = Prefs.serverUrl(this) + "|" + Prefs.token(this).hashCode() + "|" + (Prefs.adapter(this)?.hashCode() ?: 0)
        if (cfgSig.isNotEmpty() && sig != cfgSig) { Remotes.refresh(this) { buildNav() }; load() }   // came back from Settings
        cfgSig = sig
        if (MediaHolder.changed) { MediaHolder.changed = false; load() }
        if (permShown && Environment.isExternalStorageManager()) load()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        (rv.layoutManager as? GridLayoutManager)?.spanCount = spanCount()
    }

    // ------------------------------------------------------------------ navigation

    private fun onNavIcon() { if (selecting) exitSelection() else drawer.openDrawer(GravityCompat.START) }

    private fun onBack() {
        when {
            drawer.isDrawerOpen(GravityCompat.START) -> drawer.closeDrawer(GravityCompat.START)
            selecting -> exitSelection()
            searchItem?.isActionViewExpanded == true -> searchItem?.collapseActionView()
            else -> { val p = parentOf(loc); if (p != null) navigate(p) else finish() }
        }
    }

    private fun parentOf(l: Loc): Loc? {
        if (l.remote != null) return if (l.path.isEmpty()) null else Loc(l.remote, l.path.substringBeforeLast('/', ""))
        if (l.path == "/" || bases.any { it.path == l.path }) return null
        val p = File(l.path).parent ?: return null
        return Loc(null, p)
    }

    private fun titleOf(l: Loc): String {
        if (l.remote != null) return if (l.path.isEmpty()) l.remote else l.path.substringAfterLast('/')
        return bases.firstOrNull { it.path == l.path }?.title ?: File(l.path).name.ifEmpty { "/" }
    }

    private fun navigate(l: Loc) {
        if (l == loc && loading) return   // a fast second tap on the folder that is already opening
        searchItem?.collapseActionView()
        loc = l
        selected.clear()
        if (selecting) { selecting = false; setMode(false) }
        if (l.remote != null) {
            // The old list belongs to another folder: do not leave it clickable while the new one loads (a second tap
            // on it would open the folder inside the folder that is just opening).
            entries = emptyList(); shown = emptyList(); listLoc = null
            adapter.submit(emptyList(), Prefs.grid(this))
        }
        buildCrumbs()
        updatePickBar()
        updateTitle()
        navAdapter.notifyDataSetChanged()
        load(true)
    }

    private fun onNavClick(item: NavItem) {
        drawer.closeDrawer(GravityCompat.START)
        val l = item.loc
        val r = l?.remote
        if (l != null && r != null && Remotes.isLocked(this, r) && !Remotes.isOpen(r)) { askPin(r) { navigate(l) }; return }
        if (l != null) navigate(l) else item.action?.invoke()
    }

    /** PIN dialog for a locked remote; [then] runs after it was unlocked. */
    private fun askPin(remote: String, then: () -> Unit) {
        Dialogs.pin(this, remote) {
            Remotes.markOpen(remote)
            buildNav()
            Remotes.refresh(this) { buildNav() }
            then()
        }
    }

    private fun spaceText(d: File): String =
        "${Formatter.formatShortFileSize(this, d.freeSpace)} free of ${Formatter.formatShortFileSize(this, d.totalSpace)}"

    private fun buildNav() {
        val items = ArrayList<NavItem>()
        val bs = ArrayList<Base>()
        val sm = getSystemService(StorageManager::class.java)
        for (v in sm.storageVolumes) {
            val dir = v.directory ?: continue
            if (v.state != Environment.MEDIA_MOUNTED) continue
            val title = if (v.isPrimary) "Internal storage" else (v.getDescription(this) ?: "Storage")
            bs.add(Base(title, dir.path))
            items.add(NavItem(NavItem.ITEM, if (v.isPrimary) R.drawable.ic_phone else R.drawable.ic_sd, title, spaceText(dir), Loc(null, dir.path)))
        }
        if (bs.isEmpty()) {
            val p = Environment.getExternalStorageDirectory()
            bs.add(Base("Internal storage", p.path))
            items.add(NavItem(NavItem.ITEM, R.drawable.ic_phone, "Internal storage", spaceText(p), Loc(null, p.path)))
        }
        bases = bs

        val root = bs[0].path
        val std = listOf(
            Triple("Camera", "DCIM", R.drawable.ic_image),
            Triple("Downloads", "Download", R.drawable.ic_download),
            Triple("Documents", "Documents", R.drawable.ic_doc),
            Triple("Movies", "Movies", R.drawable.ic_movie),
            Triple("Music", "Music", R.drawable.ic_audio),
            Triple("Pictures", "Pictures", R.drawable.ic_image)
        ).filter { File(root, it.second).isDirectory }
        if (std.isNotEmpty()) {
            items.add(NavItem(NavItem.DIVIDER))
            for ((t, d, ic) in std) items.add(NavItem(NavItem.ITEM, ic, t, null, Loc(null, "$root/$d")))
        }

        items.add(NavItem(NavItem.DIVIDER))
        items.add(NavItem(NavItem.HEADER, title = "Remotes"))
        for (n in Remotes.cached(this)) {
            val icon = when {
                !Remotes.isLocked(this, n) -> R.drawable.ic_cloud
                Remotes.isOpen(n) -> R.drawable.ic_lock_open
                else -> R.drawable.ic_lock
            }
            items.add(NavItem(NavItem.ITEM, icon, n, null, Loc(n, "")))
        }
        if (!pickMode) {
            items.add(NavItem(NavItem.DIVIDER))
            items.add(NavItem(NavItem.ITEM, R.drawable.ic_schedule, "Backup jobs", action = {
                startActivity(Intent(this, JobsActivity::class.java))
            }))
            items.add(NavItem(NavItem.ITEM, R.drawable.ic_settings, "Settings",
                if (Api.configured()) Prefs.serverUrl(this) else "Server not connected",
                action = { startActivity(Intent(this, SettingsActivity::class.java)) }))
        }
        navAdapter.items = items
        navAdapter.notifyDataSetChanged()
    }

    private fun buildCrumbs() {
        crumbs.removeAllViews()
        val segs = ArrayList<Pair<String, Loc>>()
        if (loc.remote != null) {
            segs.add(loc.remote!! to Loc(loc.remote, ""))
            var acc = ""
            for (p in loc.path.split('/').filter { it.isNotEmpty() }) {
                acc = if (acc.isEmpty()) p else "$acc/$p"
                segs.add(p to Loc(loc.remote, acc))
            }
        } else {
            val base = bases.filter { loc.path == it.path || loc.path.startsWith(it.path + "/") }.maxByOrNull { it.path.length }
            val basePath = base?.path ?: "/"
            segs.add((base?.title ?: "/") to Loc(null, basePath))
            var acc = basePath
            for (p in loc.path.removePrefix(basePath).split('/').filter { it.isNotEmpty() }) {
                acc = if (acc == "/") "/$p" else "$acc/$p"
                segs.add(p to Loc(null, acc))
            }
        }
        segs.forEachIndexed { i, (label, l) ->
            val v = layoutInflater.inflate(R.layout.item_crumb, crumbs, false)
            val last = i == segs.size - 1
            val tv = v.findViewById<TextView>(R.id.label)
            tv.text = label
            tv.alpha = if (last) 1f else 0.7f
            v.findViewById<ImageView>(R.id.arrow).visibility = if (last) View.GONE else View.VISIBLE
            tv.setOnClickListener { if (!last) navigate(l) }
            crumbs.addView(v)
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    // ------------------------------------------------------------------ toolbar / menu

    /** Rebuilds the toolbar for the current mode: normal, or multi-select (`selecting`). */
    private fun setMode(@Suppress("UNUSED_PARAMETER") sel: Boolean) {
        tb.menu.clear()
        if (selecting) {
            searchItem = null
            tb.inflateMenu(R.menu.files_select)
            tb.setNavigationIcon(R.drawable.ic_close)
        } else {
            tb.inflateMenu(R.menu.files_main)
            tb.setNavigationIcon(R.drawable.ic_menu)
            setupSearch()
            if (query.isNotEmpty()) {   // a search was active before selecting: show it again
                searchItem?.expandActionView()
                (searchItem?.actionView as? SearchView)?.setQuery(query, false)
            }
        }
        syncMenu()
        updateTitle()
    }

    private fun setupSearch() {
        val item = tb.menu.findItem(R.id.action_search) ?: return
        searchItem = item
        val sv = item.actionView as SearchView
        sv.queryHint = "Search in this folder"
        sv.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?) = true
            override fun onQueryTextChange(q: String?): Boolean { query = q ?: ""; applyFilter(); return true }
        })
        item.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(i: MenuItem) = true
            override fun onMenuItemActionCollapse(i: MenuItem): Boolean { query = ""; applyFilter(); return true }
        })
    }

    private fun syncMenu() {
        tb.menu.findItem(R.id.action_show_hidden)?.isChecked = Prefs.showHidden(this)
        tb.menu.findItem(R.id.action_select_all)?.title =
            if (shown.isNotEmpty() && selected.size == shown.size) "Deselect all" else "Select all"
    }

    private fun updateTitle() {
        if (selecting) {
            tb.title = "${selected.size} selected"
            tb.subtitle = "of ${shown.size}"
            return
        }
        tb.title = titleOf(loc)
        tb.subtitle = if (listLoc == null) null else if (shown.size == 1) "1 item" else "${shown.size} items"
    }

    private fun onMenu(id: Int): Boolean {
        when (id) {
            R.id.action_sort -> showViewSortPopup()
            R.id.action_show_hidden -> { Prefs.setShowHidden(this, !Prefs.showHidden(this)); applyFilter() }
            R.id.action_refresh -> load()
            R.id.action_copy_path -> copyPath()
            R.id.action_new_file -> newItem(false)
            R.id.action_new_folder -> newItem(true)
            R.id.action_select_all -> toggleSelectAll()
            R.id.action_sel_copy -> selectionPaste(false)
            R.id.action_sel_move -> selectionPaste(true)
            R.id.action_sel_delete -> selectionDelete()
            else -> return false
        }
        syncMenu()
        return true
    }

    private fun sortBy(mode: Int) { Prefs.setSortBy(this, mode); applyFilter() }

    /** "View and sort" popup: every row has the same layout and icon size, so everything lines up. */
    private fun showViewSortPopup() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = dp(184)
            setPadding(0, dp(8), 0, dp(8))
        }
        val pw = PopupWindow(box, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        pw.elevation = dp(8).toFloat()
        pw.setBackgroundDrawable(GradientDrawable().apply {
            setColor(MaterialColors.getColor(tb, com.google.android.material.R.attr.colorSurfaceContainer))
            cornerRadius = dp(12).toFloat()
        })
        fun row(label: String, radio: Boolean, checked: Boolean, onClick: () -> Unit) {
            val v = layoutInflater.inflate(R.layout.row_option, box, false)
            v.findViewById<TextView>(R.id.label).text = label
            v.findViewById<ImageView>(R.id.ctl).setImageResource(
                if (radio) (if (checked) R.drawable.ic_radio_on else R.drawable.ic_radio_off)
                else (if (checked) R.drawable.ic_check_on else R.drawable.ic_check_off)
            )
            v.setOnClickListener { pw.dismiss(); onClick() }
            box.addView(v)
        }
        fun divider() {
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dp(4); lp.bottomMargin = dp(4)
            box.addView(MaterialDivider(this), lp)
        }
        val grid = Prefs.grid(this)
        row("List", true, !grid) { Prefs.setGrid(this, false); applyMode() }
        row("Grid", true, grid) { Prefs.setGrid(this, true); applyMode() }
        divider()
        val cur = Prefs.sortBy(this)
        listOf("Name", "Type", "Size", "Last modified").forEachIndexed { i, t ->
            row(t, true, cur == i) { sortBy(i) }
        }
        divider()
        row("Ascending", false, Prefs.sortAsc(this)) { Prefs.setSortAsc(this, !Prefs.sortAsc(this)); applyFilter() }
        row("Folders first", false, Prefs.dirsFirst(this)) { Prefs.setDirsFirst(this, !Prefs.dirsFirst(this)); applyFilter() }
        pw.showAsDropDown(tb, -dp(8), 0, Gravity.END)
    }

    private fun copyPath() {
        val text = if (loc.remote == null) loc.path else "${loc.remote}:${loc.path}"
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("path", text))
        toast("Path copied")
    }

    // ------------------------------------------------------------------ list

    private fun spanCount(): Int =
        (resources.displayMetrics.widthPixels / (140 * resources.displayMetrics.density)).toInt().coerceAtLeast(2)

    private fun applyMode() {
        val g = Prefs.grid(this)
        rv.layoutManager = if (g) GridLayoutManager(this, spanCount()) else LinearLayoutManager(this)
        adapter.submit(adapter.items, g)
    }

    private fun comparator(): Comparator<Entry> {
        val col = Collator.getInstance()
        val byName = Comparator<Entry> { a, b -> col.compare(a.name, b.name) }
        var cmp: Comparator<Entry> = when (Prefs.sortBy(this)) {
            1 -> compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.ext }.then(byName)
            2 -> compareBy<Entry> { it.size }.then(byName)
            3 -> compareBy<Entry> { it.modified }.then(byName)
            else -> byName
        }
        if (!Prefs.sortAsc(this)) cmp = cmp.reversed()
        if (Prefs.dirsFirst(this)) cmp = compareBy<Entry> { !it.isDir }.then(cmp)
        return cmp
    }

    private fun applyFilter() {
        val hidden = Prefs.showHidden(this)
        val q = query.trim().lowercase()
        val l = entries
            .filter { (hidden || !it.name.startsWith(".")) && (q.isEmpty() || it.name.lowercase().contains(q)) && (!pickMode || it.isDir) }
            .sortedWith(comparator())
        shown = l
        selected.retainAll(l.map { it.name }.toSet())
        adapter.submit(l, Prefs.grid(this))
        updateTitle()
        if (selecting) { if (selected.isEmpty()) exitSelection() else syncMenu() }   // the list changed under the selection
        showState(if (l.isEmpty()) (if (q.isEmpty()) "This folder is empty" else "No results") else null)
    }

    private fun showState(text: String?) {
        stateBox.visibility = if (text == null) View.GONE else View.VISIBLE
        stateText.text = text ?: ""
        grantBtn.visibility = View.GONE
    }

    private fun showPermission() {
        permShown = true
        swipe.isRefreshing = false
        entries = emptyList(); shown = emptyList(); listLoc = null; loading = false
        adapter.submit(emptyList(), Prefs.grid(this))
        stateBox.visibility = View.VISIBLE
        stateText.text = "Allow access to all files to browse this device's storage."
        grantBtn.text = "Allow access"
        btnAction = {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }
        grantBtn.visibility = View.VISIBLE
        updateTitle()
    }

    private fun showConnect() {
        swipe.isRefreshing = false
        entries = emptyList(); shown = emptyList(); listLoc = null; loading = false
        adapter.submit(emptyList(), Prefs.grid(this))
        stateBox.visibility = View.VISIBLE
        stateText.text = "Connect to your server to browse remotes."
        grantBtn.text = "Connect"
        btnAction = { startActivity(Intent(this, SettingsActivity::class.java)) }
        grantBtn.visibility = View.VISIBLE
        updateTitle()
    }

    private fun load(reset: Boolean = false) {
        val id = ++loadId
        val l = loc
        if (l.remote == null && !Environment.isExternalStorageManager()) { showPermission(); return }
        if (l.remote != null && !Api.configured()) { showConnect(); return }
        permShown = false
        loading = true
        swipe.isRefreshing = true
        showState(null)
        Thumbs.cancelAll()
        ioList.execute {
            try {
                if (l.remote != null) {   // show the cached listing right away, then refresh it
                    DiskCache.getList(this, l.remote, l.path)?.let { cached ->
                        ui.post { if (id == loadId && entries.isEmpty()) { entries = cached; listLoc = l; applyFilter() } }
                    }
                }
                val list: List<Entry>
                if (l.remote == null) {
                    val d = File(l.path)
                    val fs = d.listFiles() ?: throw IOException(if (d.exists()) "Cannot read this folder" else "Folder not found")
                    list = fs.map { Entry(it.name, if (it.isDirectory) 0L else it.length(), it.isDirectory, it.lastModified()) }
                } else {
                    list = Api.list(l.remote, l.path)
                }
                ui.post {
                    if (id == loadId) {
                        entries = list
                        listLoc = l
                        loading = false
                        swipe.isRefreshing = false
                        applyFilter()
                        if (reset) rv.scrollToPosition(0)
                    }
                }
            } catch (ex: Exception) {
                if (Api.isLocked(ex) && l.remote != null) {   // locked, or the session ran out: ask for the PIN again
                    ui.post {
                        if (id == loadId) {
                            loading = false
                            swipe.isRefreshing = false
                            Remotes.markClosed(l.remote)
                            buildNav()
                            showState("This remote is locked")
                            askPin(l.remote) { load() }
                        }
                    }
                    return@execute
                }
                ui.post {
                    if (id == loadId) {
                        loading = false
                        swipe.isRefreshing = false
                        entries = emptyList()
                        listLoc = l
                        applyFilter()
                        ClientLog.w("Files", "List ${l.remote ?: "device"}:${l.path} failed: ${ex.message}")
                        showState(ex.message ?: "Error")
                    }
                }
            }
        }
    }

    private fun open(e: Entry) {
        val base = listLoc ?: return   // resolve against the folder the list belongs to, not the one that is loading
        val remote = base.remote ?: ""
        when (e.kind) {
            Entry.K_DIR -> navigate(base.child(e.name))
            Entry.K_IMAGE -> {
                val imgs = shown.filter { it.kind == Entry.K_IMAGE }
                val names = imgs.map { it.name }
                MediaHolder.names = names
                MediaHolder.images = imgs
                startActivity(
                    Intent(this, ImageActivity::class.java)
                        .putExtra("remote", remote).putExtra("dir", base.path).putExtra("index", names.indexOf(e.name))
                )
            }
            Entry.K_VIDEO -> {
                MediaHolder.videos = shown.filter { it.kind == Entry.K_VIDEO }.map { it.name }
                MediaHolder.videoInfo = shown.filter { it.kind == Entry.K_VIDEO }.associateBy { it.name }
                startActivity(
                    Intent(this, PlayerActivity::class.java)
                        .putExtra("remote", remote).putExtra("dir", base.path).putExtra("name", e.name)
                )
            }
            else -> toast("No built-in viewer for this file type")
        }
    }

    // ------------------------------------------------------------------ selection

    private fun onItemClick(e: Entry) { if (selecting) toggle(e) else open(e) }

    /** Long press starts multi-select (and toggles the item once it is on). */
    private fun onItemLong(e: Entry) {
        if (pickMode || listLoc == null) return
        if (selecting) { toggle(e); return }
        selecting = true
        selected.add(e.name)
        setMode(true)
        rebindAll()
    }

    private fun toggle(e: Entry) {
        if (!selected.remove(e.name)) selected.add(e.name)
        if (selected.isEmpty()) { exitSelection(); return }
        val pos = adapter.items.indexOfFirst { it.name == e.name }
        if (pos >= 0) adapter.notifyItemChanged(pos)
        updateTitle()
        syncMenu()
    }

    private fun exitSelection() {
        selected.clear()
        selecting = false
        setMode(false)
        rebindAll()
    }

    /** Every visible row must be redrawn: checks, background and the per-item menu button change with the mode. */
    private fun rebindAll() = adapter.notifyItemRangeChanged(0, adapter.itemCount)

    /** "Select all" in the top menu; when everything is selected it becomes "Deselect all". */
    private fun toggleSelectAll() {
        if (pickMode || listLoc == null) return
        if (shown.isEmpty()) { toast("Nothing to select"); return }
        if (selecting && selected.size == shown.size) { exitSelection(); return }
        selected.addAll(shown.map { it.name })
        if (!selecting) { selecting = true; setMode(true) }
        rebindAll()
        updateTitle()
        syncMenu()
    }

    /** "New file" / "New folder" in the top menu (also while files are selected: the selection stays). */
    private fun newItem(folder: Boolean) {
        val base = listLoc ?: return
        Dialogs.prompt(this, if (folder) "New folder" else "New file", "Name", if (folder) "New folder" else "untitled.txt", "Create") { name ->
            when {
                name == "." || name == ".." -> toast("Invalid name")
                entries.any { it.name == name } -> toast("\"$name\" already exists")
                else -> Thread {
                    val err = try {
                        if (folder) Ops.mkdir(base, name) else Ops.newFile(base, name)
                        null
                    } catch (e: Exception) { e.message ?: "Error" }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        if (err == null) load() else toast(err)
                    }
                }.start()
            }
        }
    }

    private fun selectedEntries(): List<Entry> = shown.filter { it.name in selected }

    private fun selectionPaste(cut: Boolean) {
        val src = listLoc ?: return
        val items = selectedEntries()
        if (items.isEmpty()) return
        pendingPick = { d -> Batch.paste(this, src, items, d, cut) { afterBatch() } }
        folderPicker.launch(Unit)
    }

    private fun selectionDelete() {
        val src = listLoc ?: return
        val items = selectedEntries()
        if (items.isEmpty()) return
        Batch.delete(this, src, items) { afterBatch() }
    }

    private fun afterBatch() {
        if (selecting) exitSelection()
        load()
    }

    /** The three-dot menu on every file and folder. */
    private fun showItemMenu(e: Entry, v: View) {
        val src = listLoc ?: return
        val pm = PopupMenu(this, v, Gravity.END)
        pm.setForceShowIcon(true)
        val m = pm.menu
        m.add(0, 1, 0, "Open").setIcon(R.drawable.ic_arrow_end)
        m.add(0, 2, 1, "About").setIcon(R.drawable.ic_info)
        m.add(0, 3, 2, "Rename").setIcon(R.drawable.ic_doc)
        m.add(0, 4, 3, "Copy to…").setIcon(R.drawable.ic_copy)
        m.add(0, 5, 4, "Move to…").setIcon(R.drawable.ic_move)
        if (src.remote == null && !e.isDir) m.add(0, 6, 5, "Back up now").setIcon(R.drawable.ic_cloud_upload)
        m.add(0, 7, 6, "Delete").setIcon(R.drawable.ic_delete)
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> open(e)
                2 -> MediaActions.about(this, src, e.name, null)
                3 -> Dialogs.prompt(this, "Rename", "Name", e.name, "Rename") { n ->
                    if (n != e.name) OpRunner.run(this, "Renaming…", { c, p -> Ops.rename(src, e, n, c, p) }) { err ->
                        if (err == null) load() else toast(err)
                    }
                }
                4 -> { pendingPick = { d -> MediaActions.copyMove(this, src, e.name, d, false, e.isDir, e.size, e.modified) { load() } }; folderPicker.launch(Unit) }
                5 -> { pendingPick = { d -> MediaActions.copyMove(this, src, e.name, d, true, e.isDir, e.size, e.modified) { load() } }; folderPicker.launch(Unit) }
                6 -> MediaActions.backup(this, src, e.name) { cb -> pendingPick = cb; folderPicker.launch(Unit) }
                7 -> MediaActions.delete(this, src, e.name, e.isDir) { load() }
            }
            true
        }
        pm.show()
    }

    // ---- folder picker mode (used by "Move to folder", "Copy to folder" and "Back up now") ----
    private fun setupPickBar() {
        findViewById<View>(R.id.pasteBar).visibility = View.VISIBLE
        findViewById<Button>(R.id.pasteBtn).apply {
            text = "Select"
            setOnClickListener {
                setResult(RESULT_OK, Intent().putExtra("remote", loc.remote ?: "").putExtra("path", loc.path))
                finish()
            }
        }
        findViewById<Button>(R.id.pasteCancel).setOnClickListener { finish() }
    }

    private fun updatePickBar() {
        if (!pickMode) return
        findViewById<TextView>(R.id.pasteText).text =
            "Select: " + (if (loc.remote == null) loc.path else "${loc.remote}:/${loc.path}")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        Thumbs.cancelAll()
        ioList.shutdownNow()
        ioOps.shutdownNow()
        super.onDestroy()
    }
}
