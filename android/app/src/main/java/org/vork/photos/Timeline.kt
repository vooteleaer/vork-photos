package org.vork.photos

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dayFormat = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.getDefault())
private val monthFormat = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())

fun dayLabel(day: String): String = runCatching { LocalDate.parse(day).format(dayFormat) }.getOrDefault(day.ifEmpty { "No date" })
fun monthLabel(day: String): String = runCatching { LocalDate.parse(day).format(monthFormat) }.getOrDefault(day.take(7))

/**
 * Pictures by the day they were taken, newest first (Immich's timeline):
 * four to a row, a heading per day ([layout]; none, an album's or a
 * person's grid), a handle on the right to scroll by month. Only the rows
 * on screen are read from [source]. Tap opens one; a long press selects,
 * for marking favourite, filing in an album, sharing or deleting.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Timeline(gallery: Gallery, source: RowSource, layout: TimelineLayout?, open: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cells = layout?.cells ?: source.total
    val cellAt = { i: Int -> layout?.at(i) ?: TimelineCell.Pic(i) }
    // Selected photos by "ns/id", as they were when chosen.
    val selected = remember(source) { mutableStateMapOf<String, Photo>() }
    var filing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    // The rows the grid shows are read; again when the view or the layout changes.
    // Kept across the loader's restarts (a new layout on every change), so the error it showed is the one it takes away.
    val trouble = remember(source) { gallery.Trouble() }
    LaunchedEffect(source, layout) {
        snapshotFlow { source.version to grid.layoutInfo.visibleItemsInfo.map { it.index } }.collect { (version, visible) ->
            if (version == 0) return@collect
            val n = layout?.cells ?: source.total
            val rows = visible.filter { it < n }.mapNotNull { (cellAt(it) as? TimelineCell.Pic)?.row }.filter { it < source.total }
            for (r in listOfNotNull(rows.minOrNull(), rows.maxOrNull()).distinct()) {
                if (source.get(r) != null) continue
                try {
                    source.ensure(r)
                    trouble.over()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    trouble.show(e)
                }
            }
        }
    }
    // The same photos stay on screen when photos come or go above them (or a day's heading does):
    // a photo near the top is tracked, and after a change the top line is put back as many lines above it.
    val place = remember(source) { Place() }
    LaunchedEffect(source, layout) {
        val lines = GridLines(layout, COLUMNS)
        snapshotFlow { source.version to grid.firstVisibleItemIndex }.collect { (_, first) ->
            val n = layout?.cells ?: source.total
            val id = place.id
            val before = place.lines
            // The top line is where it was left: not scrolled by the user since.
            if (id != null && before != null && place.top == first && !grid.isScrollInProgress && n > 0) {
                val here = source.get(place.row)
                val row = if (here != null && here.ns == place.ns && here.id == id) place.row else source.indexOf(place.ns, id, place.row)
                if (row != null) {
                    val target = keepTop(before, place.top, place.row, lines, row).coerceIn(0, n - 1)
                    place.row = row
                    place.lines = lines
                    if (target != first) {
                        place.top = target
                        grid.scrollToItem(target, grid.firstVisibleItemScrollOffset)
                    }
                    return@collect
                }
            }
            // The first photo on screen, to keep there.
            place.top = first
            place.lines = lines
            place.id = null
            for (item in grid.layoutInfo.visibleItemsInfo.sortedBy { it.index }) {
                if (item.index >= n) break
                val row = (cellAt(item.index) as? TimelineCell.Pic)?.row ?: continue
                val p = source.get(row) ?: continue
                place.ns = p.ns
                place.id = p.id
                place.row = row
                break
            }
        }
    }
    if (source.version > 0 && source.total == 0 && gallery.reading == null) {
        Box(Modifier.fillMaxSize().padding(24.dp)) {
            Text("No photos in the libraries shown. Back up this phone's pictures (Backup), or show other libraries (☰).", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val toggle = { p: Photo ->
        val k = "${p.ns}/${p.id}"
        if (selected.containsKey(k)) selected.remove(k) else selected[k] = p
    }
    Column {
        AnimatedVisibility(selected.isNotEmpty()) {
            Surface(tonalElevation = 3.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { selected.clear() }) { Icon(Icons.Filled.Close, "Clear") }
                    Text("${selected.size} selected", Modifier.weight(1f))
                    val chosen = { selected.values.map { gallery.look(it) ?: it } }
                    val allFavorite = chosen().all { it.favorite }
                    IconButton(onClick = {
                        val list = chosen()
                        scope.launch {
                            val err = core { Core.setFavorite(JSONArray(list.map { it.ref() }).toString(), !allFavorite) }
                            if (err.isEmpty()) gallery.update(list.map { it.copy(favorite = !allFavorite) }) else gallery.error = err
                        }
                    }) { Icon(Icons.Filled.Star, "Favourite", tint = if (allFavorite) MaterialTheme.colorScheme.primary else LocalContentColor.current.copy(alpha = 0.4f)) }
                    IconButton(onClick = { filing = true }) { Icon(Icons.Filled.Add, "Add to albums") }
                    IconButton(onClick = { val list = chosen(); scope.launch { share(context, list) } }) { Icon(Icons.Filled.Share, "Share") }
                    IconButton(onClick = { deleting = true }) { Icon(Icons.Filled.Delete, "Delete") }
                }
            }
        }
        Box(Modifier.fillMaxSize()) {
            // Read here so the cells are drawn again when rows come or change.
            val version = source.version
            LazyVerticalGrid(columns = GridCells.Fixed(COLUMNS), state = grid, modifier = Modifier.fillMaxSize()) {
                items(cells, key = { it }, span = { i -> GridItemSpan(if (cellAt(i) is TimelineCell.Heading) maxLineSpan else 1) }) { i ->
                    when (val c = cellAt(i)) {
                        is TimelineCell.Heading -> Text(dayLabel(c.day), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 12.dp, top = 16.dp, bottom = 6.dp))
                        is TimelineCell.Pic -> {
                            val p = if (version >= 0) source.get(c.row)?.let { gallery.look(it) } else null
                            if (p == null) {
                                Box(Modifier.aspectRatio(1f).padding(1.dp).background(MaterialTheme.colorScheme.surfaceVariant))
                            } else {
                                SideEffect { Startup.firstRows() }
                                val isSelected = selected.containsKey("${p.ns}/${p.id}")
                                Box(
                                    Modifier.aspectRatio(1f).padding(1.dp).combinedClickable(
                                        onClick = { if (selected.isEmpty()) open(c.row) else toggle(p) },
                                        onLongClick = { toggle(p) },
                                    ),
                                ) {
                                    Thumb(p, Modifier.fillMaxSize().padding(if (isSelected) 8.dp else 0.dp).clip(RoundedCornerShape(if (isSelected) 8.dp else 0.dp)))
                                    if (p.favorite) Icon(Icons.Filled.Star, null, tint = Color.White, modifier = Modifier.align(Alignment.BottomStart).padding(4.dp).size(14.dp))
                                    if (isSelected) Icon(Icons.Filled.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.align(Alignment.TopStart).padding(2.dp).size(20.dp))
                                }
                            }
                        }
                    }
                }
            }
            Scrubber(grid, cells, label = { i ->
                val at = i.coerceIn(0, cells - 1)
                if (layout != null) {
                    layout.monthAt(at).let { m -> if (m.isEmpty()) "No date" else monthLabel("$m-01") }
                } else {
                    source.get(at)?.let { monthLabel(it.day) } ?: ""
                }
            })
        }
    }
    if (deleting) {
        val n = selected.size
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(if (n == 1) "Delete this photo?" else "Delete $n photos?") },
            text = { Text("They're deleted from their library on every device that holds it. Copies still on this phone stay there.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    val list = selected.values.toList()
                    scope.launch {
                        val err = core { Core.deletePhotos(JSONArray(list.map { it.ref() }).toString()) }
                        selected.clear()
                        if (err.isEmpty()) gallery.remove(list) else { gallery.error = err; gallery.load() }
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
    if (filing) AlbumPicker(gallery, onDismiss = { filing = false }) { albums ->
        filing = false
        val list = selected.values.map { gallery.look(it) ?: it }
        scope.launch {
            val refs = JSONArray(list.map { it.ref() }).toString()
            // An album in one library takes its new photos there (the first such, if several):
            // asked before filing, which may put the album in a second library for a moment.
            val to = albums.firstNotNullOfOrNull { a ->
                gallery.albums.find { it.name.equals(a.name, true) }?.let { runCatching { gallery.librariesOf(it) }.getOrNull()?.singleOrNull() }
            }
            val errs = albums.map { a -> core { Core.fileInAlbum(refs, a.name, true) } }.filter { it.isNotEmpty() }.toMutableList()
            val away = if (errs.isEmpty() && to != null) list.filter { it.ns != to } else emptyList()
            if (away.isNotEmpty()) core { Core.movePhotos(JSONArray(away.map { it.ref() }).toString(), to!!) }.let { if (it.isNotEmpty()) errs += it }
            if (errs.isEmpty()) {
                gallery.update(list.map { p -> p.copy(albums = p.albums + albums.map { it.name }.filter { !p.inAlbum(it) }) })
                selected.clear()
                if (away.isNotEmpty()) gallery.load()
            } else {
                gallery.error = errs.first()
            }
        }
    }
}

/** Photos to a line of the grid. */
private const val COLUMNS = 4

/** Where the grid is: a photo near the top (where, and its row), the top line's first cell, and the lines then. */
private class Place {
    var ns = ""
    var id: String? = null
    var row = 0
    var top = 0
    var lines: GridLines? = null
}

/** A picture's thumbnail, read when shown. */
@Composable
fun Thumb(p: Photo, modifier: Modifier) {
    val side = 320
    val image by produceState<Bitmap?>(p.thumb?.let { Images.cached(it, side) }, p.ns, p.id) {
        if (value == null) value = Images.best(p, side)
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        image?.let { Image(it.asImageBitmap(), p.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        if (p.isVideo) VideoBadge(p, Modifier.align(Alignment.BottomEnd))
    }
}

/** A handle on the right edge: dragged, the grid follows, and the month shows. */
@Composable
private fun Scrubber(grid: LazyGridState, count: Int, label: (Int) -> String) {
    if (count < 60) return
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var at by remember { mutableStateOf(0f) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = constraints.maxHeight.toFloat()
        val handle = 48.dp
        val handlePx = with(LocalDensity.current) { handle.toPx() }
        val shown = if (dragging) at else grid.firstVisibleItemIndex.toFloat() / count.coerceAtLeast(1)
        val y = (shown * (height - handlePx)).coerceIn(0f, height - handlePx)
        Box(
            Modifier.align(Alignment.TopEnd).fillMaxHeight().width(32.dp).pointerDrag(
                start = { offset -> dragging = true; at = (offset / height).coerceIn(0f, 1f); scope.launch { grid.scrollToItem((at * (count - 1)).toInt()) } },
                drag = { offset -> at = (offset / height).coerceIn(0f, 1f); scope.launch { grid.scrollToItem((at * (count - 1)).toInt()) } },
                end = { dragging = false },
            ),
        ) {
            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(0, y.toInt()) }.align(Alignment.TopEnd).padding(end = 2.dp).size(width = 6.dp, height = handle).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = if (dragging) 1f else 0.5f)))
        }
        if (dragging) {
            Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 6.dp, modifier = Modifier.align(Alignment.TopEnd).offset { androidx.compose.ui.unit.IntOffset(0, y.toInt()) }.padding(end = 40.dp)) {
                Text(label((at * (count - 1)).toInt()), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Vertical drags on this: where they start and go (y in pixels), and their end. */
private fun Modifier.pointerDrag(start: (Float) -> Unit, drag: (Float) -> Unit, end: () -> Unit): Modifier =
    this.pointerInput(Unit) {
        detectVerticalDragGestures(
            onDragStart = { start(it.y) },
            onDragEnd = end,
            onDragCancel = end,
            onVerticalDrag = { change, _ -> change.consume(); drag(change.position.y) },
        )
    }

/**
 * Chooses the albums to add to, any number of them (and makes new ones,
 * chosen once made). Nothing is added until Add.
 */
@Composable
fun AlbumPicker(gallery: Gallery, onDismiss: () -> Unit, chose: (List<Album>) -> Unit) {
    var making by remember { mutableStateOf(false) }
    val picked = remember { mutableStateListOf<Album>() }
    if (making) {
        NewAlbum(gallery, onDismiss = { making = false }) { a ->
            if (picked.none { it.name.equals(a.name, true) }) picked.add(a)
            making = false
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to albums") },
        text = {
            // The albums there are, and new ones named here (not there until Add).
            val shown = gallery.albums + picked.filter { p -> gallery.albums.none { it.name.equals(p.name, true) } }
            LazyColumn {
                items(shown, key = { it.name.lowercase() }) { a ->
                    val on = picked.any { it.name.equals(a.name, true) }
                    val flip = { if (on) picked.removeAll { it.name.equals(a.name, true) } else picked.add(a) }
                    Row(Modifier.fillMaxWidth().clickable { flip() }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = on, onCheckedChange = { flip() })
                        Column {
                            Text(a.name)
                            Text(if (a.count > 0) "${a.count}" else "new", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (shown.isEmpty()) item { Text("No albums yet.") }
                item { TextButton(onClick = { making = true }) { Text("New album…") } }
            }
        },
        confirmButton = { TextButton(enabled = picked.isNotEmpty(), onClick = { chose(picked.toList()) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Hands pictures to another app: copies in the cache, through a FileProvider. */
suspend fun share(context: Context, photos: List<Photo>) {
    val dir = File(context.cacheDir, "shared")
    dir.deleteRecursively()
    dir.mkdirs()
    val uris = ArrayList<android.net.Uri>()
    for (p in photos) {
        val cap = p.original ?: continue
        val name = p.title.replace('/', '_').ifEmpty { if (p.isVideo) "${p.id}.mp4" else "${p.id}.jpg" }
        val f = File(dir, name)
        if (p.isVideo) {
            // Whole, a piece at a time (never all in memory); its frame is no video.
            val written = core {
                runCatching {
                    f.outputStream().use { out ->
                        var at = 0L
                        val total = Photo.size(cap)
                        while (at < total) {
                            val piece = Core.readRange(p.ns, cap, at, StorageSource.PIECE) ?: error("not readable now")
                            if (piece.isEmpty()) break
                            out.write(piece)
                            at += piece.size
                        }
                    }
                }.isSuccess
            }
            if (!written) continue
        } else {
            val bytes = core { Core.read(p.ns, cap, Images.MAX_ORIGINAL) } ?: core { p.preview?.let { Core.read(p.ns, it, Images.MAX_ORIGINAL) } } ?: continue
            f.writeBytes(bytes)
        }
        uris += FileProvider.getUriForFile(context, "org.vork.photos.shared", f)
    }
    if (uris.isEmpty()) return
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(photos[0].type.ifEmpty { if (photos[0].isVideo) "video/*" else "image/*" })
    } else {
        val type = when {
            photos.all { it.isVideo } -> "video/*"
            photos.none { it.isVideo } -> "image/*"
            else -> "*/*"
        }
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris).setType(type)
    }
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
