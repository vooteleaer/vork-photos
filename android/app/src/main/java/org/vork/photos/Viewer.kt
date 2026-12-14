package org.vork.photos

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.filled.Face
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray

/**
 * One picture filling the screen, the others a swipe away: pinch or double
 * tap to zoom (the original is read once zoomed in), a tap hides the bars,
 * Info shows what's known of it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Viewer(gallery: Gallery, source: RowSource, start: Int, close: () -> Unit, openPerson: (Person) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(initialPage = start.coerceIn(0, (source.total - 1).coerceAtLeast(0))) { source.total }
    // The photo shown and its neighbours are read (the source keeps the pages around them).
    val trouble = remember(source) { gallery.Trouble() }
    LaunchedEffect(source) {
        snapshotFlow { source.version to pager.currentPage }.collect { (_, page) ->
            for (i in listOf(page, page + 1, page - 1)) {
                if (i !in 0 until source.total || source.get(i) != null) continue
                try {
                    source.ensure(i)
                    trouble.over()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    trouble.show(e)
                }
                break
            }
        }
    }
    // The photo shown stays shown when photos come or go before it (the backup adds new ones first).
    LaunchedEffect(source) {
        var shown: Pair<String, String>? = null
        var shownAt = -1
        snapshotFlow { source.version to pager.currentPage }.collect { (_, page) ->
            val here = source.get(page)
            val was = shown
            if (was != null && page == shownAt && !pager.isScrollInProgress && (here == null || here.ns != was.first || here.id != was.second)) {
                val at = source.indexOf(was.first, was.second, page)
                if (at != null && at != page) {
                    pager.scrollToPage(at)
                    shownAt = at
                    return@collect
                }
            }
            // Swiped to a page not read yet: nothing to keep until it's there.
            val swiped = page != shownAt
            shownAt = page
            if (here != null) shown = here.ns to here.id else if (swiped) shown = null
        }
    }
    // Read here so the pages are drawn again when rows come or change.
    val version = source.version
    val photoAt = { i: Int -> if (version >= 0) source.get(i)?.let { gallery.look(it) } else null }
    var chrome by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    // People's faces outlined, with their names.
    var faces by remember { mutableStateOf(false) }
    // Favourites changed here show at once.
    val current = { photoAt(pager.currentPage) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(state = pager, userScrollEnabled = !zoomed, beyondViewportPageCount = 1) { page ->
            val shown = photoAt(page)
            if (shown == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else if (shown.isVideo) {
                VideoPlayer(shown, active = page == pager.currentPage, chrome = chrome, tap = { chrome = !chrome })
            } else {
                Zoomable(shown, active = page == pager.currentPage, faces = faces && chrome, tap = { chrome = !chrome }, zoomedChanged = { if (page == pager.currentPage) zoomed = it })
            }
        }
        val p = current()
        if (chrome && p != null) {
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.4f)).statusBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(dayLabel(p.day), color = Color.White, style = MaterialTheme.typography.titleSmall)
                    Text(p.whenTaken.drop(11).take(5), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.4f)).navigationBarsPadding(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly) {
                IconButton(onClick = { scope.launch { share(context, listOf(p)) } }) { Icon(Icons.Filled.Share, "Share", tint = Color.White) }
                IconButton(onClick = {
                    scope.launch {
                        val err = core { Core.setFavorite(JSONArray(listOf(p.ref())).toString(), !p.favorite) }
                        if (err.isEmpty()) gallery.update(listOf(p.copy(favorite = !p.favorite)))
                    }
                }) { Icon(Icons.Filled.Star, "Favourite", tint = if (p.favorite) Color.White else Color.White.copy(alpha = 0.4f)) }
                if (p.people.any { it.face != null }) {
                    IconButton(onClick = { faces = !faces }) { Icon(Icons.Filled.Face, "Faces", tint = if (faces) Color.White else Color.White.copy(alpha = 0.4f)) }
                }
                IconButton(onClick = { info = true }) { Icon(Icons.Filled.Info, "Info", tint = Color.White) }
            }
        }
    }
    val p = current()
    if (info && p != null) {
        ModalBottomSheet(onDismissRequest = { info = false }) {
            Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
                Text(p.title, style = MaterialTheme.typography.titleMedium)
                p.details.forEach { (label, value) ->
                    Row(Modifier.padding(top = 8.dp)) {
                        Text(label, Modifier.weight(0.3f), style = MaterialTheme.typography.bodySmall)
                        Text(value, Modifier.weight(0.7f))
                    }
                }
                if (p.people.isNotEmpty()) {
                    Text("People", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp)) {
                        p.people.forEach { t ->
                            val who = gallery.people.firstOrNull { it.id == t.id } ?: Person(p.ns, t.id, t.name, null, null)
                            Column(Modifier.width(72.dp).clickable { info = false; openPerson(who) }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Avatar(gallery, who, Modifier.size(56.dp))
                                Text(who.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                val albums = p.albums
                if (albums.isNotEmpty()) {
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.List, null, Modifier.padding(end = 8.dp))
                        Text(albums.joinToString(", "))
                    }
                }
                p.geo?.let { (lat, lon) ->
                    val map = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon?z=16")).setPackage(MAP_APP)
                    if (map.resolveActivity(context.packageManager) != null) {
                        OutlinedButton(onClick = { context.startActivity(map) }, modifier = Modifier.padding(top = 12.dp)) { Text("Show on the map") }
                    }
                }
            }
        }
    }
}

/**
 * The faces in `p` outlined, each with its name, over the picture as it's
 * fitted to the screen (`aspect` its width over height), zooming with it.
 */
@Composable
private fun FaceBoxes(p: Photo, aspect: Float, modifier: Modifier) {
    val label = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
        }
    }
    Canvas(modifier) {
        // Where the picture is: fitted, centred.
        val (w, h) = if (size.width / size.height > aspect) size.height * aspect to size.height else size.width to size.width / aspect
        val (left, top) = (size.width - w) / 2 to (size.height - h) / 2
        label.textSize = 14.dp.toPx()
        for (t in p.people) {
            val f = t.face ?: continue
            val at = Offset(left + f.x1 * w, top + f.y1 * h)
            drawRect(Color.White, topLeft = at, size = Size((f.x2 - f.x1) * w, (f.y2 - f.y1) * h), style = Stroke(2.dp.toPx()))
            drawContext.canvas.nativeCanvas.drawText(t.name, at.x, top + f.y2 * h + label.textSize * 1.2f, label)
        }
    }
}

/** vØrk storage's map app (shows a place it's handed as a geo: link). */
const val MAP_APP = "org.vork.map"

/** A picture that zooms: its preview first, the original once zoomed in. */
@Composable
private fun Zoomable(p: Photo, active: Boolean, faces: Boolean, tap: () -> Unit, zoomedChanged: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var wantOriginal by remember { mutableStateOf(false) }
    val image by produceState<Bitmap?>(null, p.ns, p.id) { value = Images.best(p, 1800) }
    val sharp by produceState<Bitmap?>(null, p.ns, p.id, wantOriginal) {
        if (wantOriginal && p.original != null && p.original != p.preview) value = Images.load(p.ns, p.original, 4096)
    }
    LaunchedEffect(active) {
        if (!active) {
            scale = 1f
            offset = Offset.Zero
        }
    }
    LaunchedEffect(scale) {
        zoomedChanged(scale > 1.01f)
        if (scale > 1.5f) wantOriginal = true
    }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(p.id) {
                detectTapGestures(
                    onTap = { tap() },
                    onDoubleTap = { at ->
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                            offset = (Offset(size.width / 2f, size.height / 2f) - at) * 1.5f
                        }
                    },
                )
            }
            .pointerInput(p.id) {
                // Two fingers zoom; one pans only when zoomed (else the pager swipes).
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers > 1 || scale > 1f) {
                            val z = event.calculateZoom()
                            scale = (scale * z).coerceIn(1f, 6f)
                            val maxX = size.width * (scale - 1) / 2
                            val maxY = size.height * (scale - 1) / 2
                            offset = if (scale <= 1f) Offset.Zero else (offset + event.calculatePan()).let { Offset(it.x.coerceIn(-maxX, maxX), it.y.coerceIn(-maxY, maxY)) }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val shown = sharp ?: image
        if (shown == null) {
            CircularProgressIndicator()
        } else {
            val layer = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }
            Image(shown.asImageBitmap(), p.title, contentScale = ContentScale.Fit, modifier = layer)
            if (faces) FaceBoxes(p, shown.width.toFloat() / shown.height, layer)
        }
    }
}
