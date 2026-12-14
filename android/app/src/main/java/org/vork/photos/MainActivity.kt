package org.vork.photos

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

/** A library this app may use. */
data class Lib(val name: String, val writable: Boolean)

/**
 * What the app shows: the libraries it may use (each shown or not), and
 * vorkd's live views of those shown (ADR-0041): the timeline's rows, its
 * days, the people and albums, each library's count. Only the rows on
 * screen are read; the views tell what changes.
 *
 * Threading: everything here is called on Main; blocking calls run on IO.
 */
class Gallery(val context: Context) {
    var libraries by mutableStateOf<List<Lib>>(emptyList())
    val hidden = mutableStateListOf<String>().apply { addAll(prefs().getStringSet("hidden", emptySet())!!) }
    /** Every photo shown, newest first. */
    var timeline by mutableStateOf<RowSource?>(null)
        private set
    /** The timeline's days, newest first. */
    var days by mutableStateOf<GroupSource?>(null)
        private set
    private var albumsView by mutableStateOf<GroupSource?>(null)
    private var peopleView by mutableStateOf<GroupSource?>(null)
    private var libraryViews by mutableStateOf<Map<String, RowSource>>(emptyMap())
    var albums by mutableStateOf<List<Album>>(emptyList())
    /** The people (contacts) in the libraries shown. */
    var people by mutableStateOf<List<Person>>(emptyList())
    /** How many photos each person (by contact ID) is in. */
    val counts: Map<String, Int> by derivedStateOf { peopleView?.groups.orEmpty().associate { it.value.removePrefix("person:") to it.count } }
    /** The newest photo each person is in (it carries their face). */
    val faces: Map<String, Photo> by derivedStateOf { peopleView?.groups.orEmpty().associate { it.value.removePrefix("person:") to it.first } }
    /** How many photos each library shown holds. */
    val libraryCounts: Map<String, Int> by derivedStateOf { libraryViews.mapValues { it.value.total } }
    /** Bumped when the views are opened anew. */
    var generation by mutableIntStateOf(0)
        private set
    /** "Reading libraries…"; null when done. */
    var reading by mutableStateOf<String?>(null)
    var progress by mutableStateOf(0f)
    var error by mutableStateOf("")

    /** Changes made here, shown at once until the views bring them (or a minute passes). */
    private class Changed(val photo: Photo, val until: Long)
    private val changed = mutableStateMapOf<String, Changed>()
    /** Photos deleted here, gone at once. */
    private val gone = mutableStateMapOf<String, Boolean>()

    /** Where views are let go: not cancelled with a screen. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loading = Mutex()
    /** The error each view's loop showed, by the view (kept across the loops' restarts). */
    private val troubles = HashMap<Any, Trouble>()

    private fun prefs() = context.getSharedPreferences("gallery", Context.MODE_PRIVATE)

    val shown: List<String> get() = libraries.map { it.name }.filter { it !in hidden }

    fun toggle(name: String) {
        if (name in hidden) hidden.remove(name) else hidden.add(name)
        prefs().edit().putStringSet("hidden", hidden.toSet()).apply()
    }

    private fun key(p: Photo) = "${p.ns}/${p.id}"

    /** `p` as changed here; null if deleted here. */
    fun look(p: Photo): Photo? {
        val k = key(p)
        if (gone.containsKey(k)) return null
        val c = changed[k]
        return if (c != null && SystemClock.elapsedRealtime() < c.until) c.photo else p
    }

    /** Changes a photo here at once, as the core was asked to. */
    fun update(photos: List<Photo>) {
        val until = SystemClock.elapsedRealtime() + 60_000
        for (p in photos) changed[key(p)] = Changed(p, until)
    }

    /** Takes deleted photos out at once. */
    fun remove(photos: List<Photo>) {
        for (p in photos) gone[key(p)] = true
    }

    /** A row view of the libraries shown ([Spec]), for an album's or a person's screen: [release] it when it leaves. */
    fun rows(spec: JSONObject): RowSource = RowSource(shown, spec)

    /** Lets a view go, off Main. */
    fun release(source: RowSource) {
        troubles.remove(source)?.over()
        background.launch { runCatching { source.release() } }
    }

    private fun release(source: GroupSource) {
        troubles.remove(source)?.over()
        background.launch { runCatching { source.release() } }
    }

    /** The libraries shown that hold photos of `album`. */
    suspend fun librariesOf(album: Album): Set<String> {
        val spec = Spec.album(album.variants).toString()
        return shown.filter { ns ->
            core {
                val j = JSONObject(Core.viewOpen(JSONArray(listOf(ns)).toString(), spec, 0, 0))
                if (j.has("error")) throw ViewException(j.optString("error"))
                Core.viewClose(j.getLong("view"))
                j.getInt("total")
            } > 0
        }.toSet()
    }

    suspend fun refreshAlbums() {
        albums = Album.list(core { Core.albums(JSONArray(shown).toString()) })
    }

    suspend fun refreshPeople() {
        people = Person.list(core { Core.people(JSONArray(shown).toString()) })
    }

    /** Reads the libraries and opens the views of those shown anew. */
    suspend fun load() = loading.withLock { loadNow() }

    private suspend fun loadNow() {
        val answer = core { Core.libraries() }
        if (answer.trimStart().startsWith("{")) {
            error = JSONObject(answer).optString("error")
            return
        }
        error = ""
        val a = JSONArray(answer)
        libraries = (0 until a.length()).map { a.getJSONObject(it) }.map { Lib(it.getString("name"), it.optBoolean("writable")) }
        Backup.choose(context, libraries.filter { it.writable }.map { it.name })
        Backup.start(context)
        val names = shown
        val old = Old(timeline, days, albumsView, peopleView, libraryViews.values.toList())
        changed.clear()
        gone.clear()
        reading = "Reading libraries…"
        progress = 0f
        // Opened here, not yet shown: let go if the load ends early.
        val fresh = ArrayList<Any>()
        try {
            // The first screen: the days and the timeline's first page.
            val t = RowSource(names, Spec.timeline()).also { fresh += it }
            val d = GroupSource(names, "days").also { fresh += it }
            if (names.isNotEmpty()) {
                d.open()
                t.open()
                t.ensure(0)
            }
            timeline = t
            days = d
            fresh.clear()
            old.timeline?.let { release(it) }
            old.days?.let { release(it) }
            progress = 0.4f
            val p = GroupSource(names, "people").also { fresh += it }
            if (names.isNotEmpty()) p.open()
            people = if (names.isEmpty()) emptyList() else Person.list(core { Core.people(JSONArray(names).toString()) })
            peopleView = p
            fresh.clear()
            old.people?.let { release(it) }
            progress = 0.6f
            val al = GroupSource(names, "albums").also { fresh += it }
            if (names.isNotEmpty()) al.open()
            albums = if (names.isEmpty()) emptyList() else Album.list(core { Core.albums(JSONArray(names).toString()) })
            albumsView = al
            fresh.clear()
            old.albums?.let { release(it) }
            progress = 0.8f
            val counts = names.associateWith { RowSource(listOf(it), Spec.library()).also { s -> fresh += s } }
            for (s in counts.values) s.open()
            libraryViews = counts
            fresh.clear()
            old.counts.forEach { release(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        } finally {
            for (f in fresh) when (f) {
                is RowSource -> release(f)
                is GroupSource -> release(f)
            }
            reading = null
            generation += 1
        }
    }

    private class Old(val timeline: RowSource?, val days: GroupSource?, val albums: GroupSource?, val people: GroupSource?, val counts: List<RowSource>)

    /** Waits on [s] while it's open, applying what it says (none if it never opened). */
    suspend fun follow(s: RowSource) = keep(s, { s.closed || s.version == 0 }) { s.waitAndApply(60_000) }

    /** Follows every view the gallery holds, until cancelled (a new [generation], or the app leaves the screen). */
    suspend fun followAll() = coroutineScope {
        timeline?.let { s -> launch { follow(s) } }
        days?.let { g -> launch { keep(g, { g.closed || g.version == 0 }) { g.waitAndApply(60_000) } } }
        albumsView?.let { g ->
            launch {
                keep(g, { g.closed || g.version == 0 }) {
                    val v = g.version
                    g.waitAndApply(60_000)
                    if (g.version != v && !g.closed) refreshAlbums()
                }
            }
        }
        peopleView?.let { g ->
            launch {
                keep(g, { g.closed || g.version == 0 }) {
                    val v = g.version
                    g.waitAndApply(60_000)
                    if (g.version != v && !g.closed) refreshPeople()
                }
            }
        }
        libraryViews.values.forEach { s -> launch { follow(s) } }
    }

    /**
     * Runs [step] again and again until [done]; an error shows, and it tries
     * again a little later. The error it showed goes once a step works again,
     * or once [source] is let go: its [Trouble] outlives the loop (stopped
     * when the app leaves the screen, begun again when it's back).
     */
    private suspend fun keep(source: Any, done: () -> Boolean, step: suspend () -> Unit) {
        val trouble = troubles.getOrPut(source) { Trouble() }
        while (!done()) {
            try {
                step()
                trouble.over()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (done()) return
                trouble.show(e)
                delay(5_000)
            }
        }
    }

    /** An error one loop shows, taken away when that loop works again (unless another took its place). */
    inner class Trouble {
        private var shown: String? = null

        fun show(e: Exception) {
            val m = e.message ?: e.toString()
            error = m
            shown = m
        }

        fun over() {
            val m = shown ?: return
            if (error == m) error = ""
            shown = null
        }
    }
}

/** The time from the process's start to the first photo drawn, logged once (the 2 s goal of ADR-0041). */
object Startup {
    private var logged = false

    fun firstRows() {
        if (logged) return
        logged = true
        val ms = SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        Log.i("vork-photos", "vork-photos: first rows in $ms ms")
    }
}

enum class Tab { Photos, Albums, People, Backup }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gallery = remember { Gallery(context) }
    var tab by remember { mutableStateOf(Tab.Photos) }
    // The photos the viewer pages over, and the one tapped.
    var viewing by remember { mutableStateOf<Pair<RowSource, Int>?>(null) }
    var album by remember { mutableStateOf<Album?>(null) }
    var person by remember { mutableStateOf<Person?>(null) }
    var naming by remember { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var reloads by remember { mutableStateOf(0) }
    val letIn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { reloads++ }
    // Backing up is on from the start: ask once to see the phone's pictures.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { Backup.start(context) }
    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("backup", Context.MODE_PRIVATE)
        if (!Backup.allowed(context) && !prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            ask.launch(Backup.permissions())
        }
    }

    // New photos (the backup's too) come through the views: a reload only when the libraries shown change.
    LaunchedEffect(reloads, gallery.hidden.size) { gallery.load() }
    // What's backed up leaves the phone (if the user wants), without asking: media management.
    val remove = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        // The next ones, if there were more than one request takes.
        if (it.resultCode == android.app.Activity.RESULT_OK) Backup.removals++
    }
    LaunchedEffect(Backup.backedUp, Backup.removals) {
        withContext(Dispatchers.IO) { Backup.removeRequest(context) }?.let { remove.launch(IntentSenderRequest.Builder(it).build()) }
    }
    // Changes from elsewhere (another device, the backup): each view waits
    // on vorkd and applies what it says, while the app is on screen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow { gallery.generation }.collectLatest { gallery.followAll() }
        }
    }

    // The album as the views say now (its count and cases change as photos move).
    val current = album?.let { a -> gallery.albums.find { it.name.equals(a.name, true) } ?: a }
    // An album's or a person's photos: a view of their own, let go when the screen leaves.
    val sub = remember(current?.variants, person?.id, gallery.generation) {
        when {
            current != null -> gallery.rows(Spec.album(current.variants))
            person != null -> gallery.rows(Spec.person(person!!.id))
            else -> null
        }
    }
    DisposableEffect(sub) { onDispose { sub?.let { gallery.release(it) } } }
    LaunchedEffect(sub) {
        val s = sub ?: return@LaunchedEffect
        // Its error goes with the screen.
        val trouble = gallery.Trouble()
        try {
            try {
                s.open()
                s.ensure(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trouble.show(e)
            }
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { gallery.follow(s) }
        } finally {
            trouble.over()
        }
    }
    // The viewer's photos went with a reload: back to the grid.
    LaunchedEffect(viewing, gallery.timeline, sub) {
        val v = viewing?.first ?: return@LaunchedEffect
        if (v !== gallery.timeline && v !== sub) viewing = null
    }

    viewing?.let { (source, start) ->
        BackHandler { viewing = null }
        Viewer(gallery, source, start, close = { viewing = null }, openPerson = { p -> viewing = null; album = null; person = p; tab = Tab.People })
        return
    }

    // The libraries the album's photos are in (asked when it opens or changes).
    val albumLibraries by produceState<Set<String>?>(null, current?.name, current?.count, gallery.generation) {
        value = null
        value = current?.let { runCatching { gallery.librariesOf(it) }.getOrNull() }
    }
    var moving by remember { mutableStateOf(false) }
    if (moving && current != null) AlbumLibrary(gallery, current, albumLibraries.orEmpty(), onDismiss = { moving = false }) { to ->
        moving = false
        scope.launch {
            val e = core { Core.moveAlbum(JSONArray(gallery.libraries.map { it.name }).toString(), current.name, to) }
            if (to in gallery.hidden) gallery.toggle(to)
            gallery.load()
            if (e.isNotEmpty()) gallery.error = e
        }
    }

    val who = person
    if (naming && who != null) NamePerson(gallery, who, onDismiss = { naming = false }) { now ->
        naming = false
        person = now
        scope.launch { runCatching { gallery.refreshPeople() } }
    }

    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet { Drawer(gallery, letIn = { letIn.launch(VorkStorage.letIn()) }) }
    }) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(album?.name ?: person?.let { if (it.unnamed) "Unnamed" else it.name } ?: tab.name) },
                    navigationIcon = {
                        if (album != null) {
                            IconButton(onClick = { album = null }) { Icon(Icons.Filled.Close, "Close album") }
                        } else if (person != null) {
                            IconButton(onClick = { person = null }) { Icon(Icons.Filled.Close, "Close person") }
                        } else {
                            IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Filled.Menu, "Libraries") }
                        }
                    },
                    actions = {
                        current?.let { TextButton(onClick = { moving = true }) { Text(albumLibraries?.singleOrNull() ?: "Libraries…") } }
                        if (person != null) IconButton(onClick = { naming = true }) { Icon(Icons.Filled.Edit, "Name") }
                        IconButton(onClick = { reloads++ }) { Icon(Icons.Filled.Refresh, "Read again") }
                    },
                )
            },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(selected = tab == Tab.Photos, onClick = { tab = Tab.Photos; album = null; person = null }, icon = { Icon(Icons.Filled.Home, null) }, label = { Text("Photos") })
                    NavigationBarItem(selected = tab == Tab.Albums, onClick = { tab = Tab.Albums; person = null }, icon = { Icon(Icons.Filled.List, null) }, label = { Text("Albums") })
                    NavigationBarItem(selected = tab == Tab.People, onClick = { tab = Tab.People; album = null }, icon = { Icon(Icons.Filled.Face, null) }, label = { Text("People") })
                    NavigationBarItem(selected = tab == Tab.Backup, onClick = { tab = Tab.Backup; album = null; person = null }, icon = { Icon(Icons.Filled.Refresh, null) }, label = { Text("Backup") })
                }
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                gallery.reading?.let {
                    LinearProgressIndicator(progress = { gallery.progress }, modifier = Modifier.fillMaxWidth())
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
                }
                if (VorkStorage.problem != null) {
                    Problem(VorkStorage.problem!!, letIn = { letIn.launch(VorkStorage.letIn()) }, retry = { reloads++ })
                    return@Column
                }
                if (gallery.error.isNotEmpty()) Text(gallery.error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
                when {
                    album != null || person != null -> sub?.let { s -> Timeline(gallery, s, null, open = { i -> viewing = s to i }) }
                    tab == Tab.People -> People(gallery, open = { person = it })
                    tab == Tab.Photos -> gallery.timeline?.let { t ->
                        val days = gallery.days?.groups.orEmpty()
                        // Photos with no date are last in the timeline, and in no day.
                        val layout = remember(days, t.total) {
                            val dated = days.sumOf { it.count }
                            TimelineLayout(days.map { it.value to it.count } + if (t.total > dated) listOf("" to t.total - dated) else emptyList())
                        }
                        Timeline(gallery, t, layout, open = { i -> viewing = t to i })
                    }
                    tab == Tab.Albums -> Albums(gallery, open = { album = it })
                    tab == Tab.Backup -> BackupScreen(gallery)
                }
            }
        }
    }
}

/** vØrk storage can't be used yet: why, and what to do. */
@Composable
fun Problem(p: VorkStorage.Problem, letIn: () -> Unit, retry: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (p) {
            VorkStorage.Problem.NOT_INSTALLED -> {
                Text("vØrk storage isn't installed", style = MaterialTheme.typography.titleMedium)
                Text("Photos shows the pictures in your vØrk storage libraries. Install the vØrk storage app (from the vork-installers library) first.")
            }
            VorkStorage.Problem.NOT_LET_IN -> {
                Text("Let Photos use vØrk storage", style = MaterialTheme.typography.titleMedium)
                Text("vØrk storage asks which of your libraries Photos may see, and whether it may add to them (to back up this phone's pictures).")
                Button(onClick = letIn) { Text("Choose libraries…") }
            }
            VorkStorage.Problem.NOT_RUNNING -> {
                Text("vØrk storage isn't running", style = MaterialTheme.typography.titleMedium)
                Text("Open vØrk storage: it starts once vØrk is up.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VorkStorage.open(context)?.let { i -> OutlinedButton(onClick = { context.startActivity(i) }) { Text("Open vØrk storage") } }
                    Button(onClick = retry) { Text("Try again") }
                }
            }
        }
    }
}

/** The libraries: Announces above (in the vØrk storage app), each library a toggle. */
@Composable
fun Drawer(gallery: Gallery, letIn: () -> Unit) {
    val context = LocalContext.current
    LazyColumn(Modifier.padding(vertical = 8.dp)) {
        item {
            OutlinedButton(onClick = { VorkStorage.open(context)?.let { context.startActivity(it) } }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { Text("Announces") }
            Text("Libraries", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp))
        }
        items(gallery.libraries, key = { it.name }) { l ->
            val count = gallery.libraryCounts[l.name] ?: 0
            Row(Modifier.fillMaxWidth().clickable { gallery.toggle(l.name) }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = l.name !in gallery.hidden, onCheckedChange = { gallery.toggle(l.name) })
                Column {
                    Text(l.name)
                    val access = if (l.writable) "read and write" else "read only"
                    Text(if (l.name in gallery.hidden) access else "$access · $count photo(s)", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Photos sees only the libraries vØrk storage let it in to.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            Box(Modifier.padding(16.dp)) { OutlinedButton(onClick = letIn) { Text("Choose libraries…") } }
        }
    }
}
