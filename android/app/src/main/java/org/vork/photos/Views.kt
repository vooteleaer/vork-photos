package org.vork.photos

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap

/** The JNI calls the views use (ADR-0041): the seam the unit tests fake. */
interface ViewApi {
    fun viewOpen(libraries: String, spec: String, pos: Long, len: Long): String
    fun viewRead(view: Long, pos: Long, len: Long): String
    fun viewWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String
    fun viewClose(view: Long)
    fun groupOpen(libraries: String, spec: String, pos: Long, len: Long): String
    fun groupRead(view: Long, pos: Long, len: Long): String
    fun groupWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String
    fun groupClose(view: Long)
}

object CoreViewApi : ViewApi {
    override fun viewOpen(libraries: String, spec: String, pos: Long, len: Long) = Core.viewOpen(libraries, spec, pos, len)
    override fun viewRead(view: Long, pos: Long, len: Long) = Core.viewRead(view, pos, len)
    override fun viewWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long) = Core.viewWait(view, version, pos, len, timeoutMs)
    override fun viewClose(view: Long) = Core.viewClose(view)
    override fun groupOpen(libraries: String, spec: String, pos: Long, len: Long) = Core.groupOpen(libraries, spec, pos, len)
    override fun groupRead(view: Long, pos: Long, len: Long) = Core.groupRead(view, pos, len)
    override fun groupWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long) = Core.groupWait(view, version, pos, len, timeoutMs)
    override fun groupClose(view: Long) = Core.groupClose(view)
}

/** The row views the app opens (ADR-0041), as `viewOpen` takes them. */
object Spec {
    fun timeline(): JSONObject = JSONObject().put("timeline", true)
    fun album(variants: List<String>): JSONObject = JSONObject().put("album", JSONArray(variants))
    fun person(id: String): JSONObject = JSONObject().put("person", id)
    /** For a count only: opened with a window of length 0. */
    fun library(): JSONObject = JSONObject().put("library", true)
}

/** Raised for an `{"error"}` answer. */
class ViewException(message: String) : Exception(message)

private fun parse(answer: String): JSONObject {
    val j = JSONObject(answer)
    if (j.has("error")) throw ViewException(j.optString("error"))
    return j
}

private fun isGone(e: ViewException) = e.message?.contains("no such view") == true

/**
 * A row view of vorkd that keeps only a window of its rows: the pages around
 * where the screen is, [keepPages] of them at most. Rows are held by their
 * position; ops from vorkd move them.
 *
 * Threading: the suspend functions must be called from Main (Compose's
 * scopes). Their blocking JNI calls run on [io]; every change to the held
 * rows and to the Compose state happens back on the caller's dispatcher, so
 * [get] on Main never races them. The rows held are always all of one
 * version of the view: a page read at a newer version than the rows makes the
 * other rows go (they are read again), so ops never apply twice.
 */
class RowSource(
    val libraries: List<String>,
    val spec: JSONObject,
    private val api: ViewApi = CoreViewApi,
    val pageSize: Int = 200,
    val keepPages: Int = 8,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** How many rows the view has. */
    var total by mutableIntStateOf(0)
        private set

    /** Bumped on every change, so the screen recomposes. */
    var version by mutableIntStateOf(0)
        private set

    private var view = -1L
    private var viewVersion = 0L
    private val rows = TreeMap<Int, Photo>()

    /** Let go ([release]): it never opens again, and its waits end. */
    var closed = false
        private set
    /** The pages asked for, the least recent first. */
    private val recent = LinkedHashSet<Int>()
    private var lastPage = 0

    /** A position [get] found missing, for the loader to [ensure]. */
    @Volatile
    var wantedPos: Int = -1
        private set

    private val libs get() = JSONArray(libraries).toString()

    private fun bump() {
        version += 1
    }

    /** Opens the view (no rows yet: [ensure] reads them). */
    suspend fun open() {
        reopen()
        bump()
    }

    /** Opens the view anew: no rows held, its version and total. */
    private suspend fun reopen() {
        if (closed) throw ViewException("closed")
        val libs = libs
        val spec = spec.toString()
        val j = parse(withContext(io) { api.viewOpen(libs, spec, 0, 0) })
        view = j.getLong("view")
        viewVersion = j.getLong("version")
        total = j.getInt("total")
        rows.clear()
    }

    /** The photo at [pos] if its page is held; else null, and the page is wanted. */
    fun get(pos: Int): Photo? {
        val p = rows[pos]
        if (p == null && pos in 0 until total) wantedPos = pos
        return p
    }

    /** Where photo [ns]/[id] is among the rows held, the nearest to [near] if twice; null if not held. */
    fun indexOf(ns: String, id: String, near: Int): Int? =
        rows.entries.filter { it.value.ns == ns && it.value.id == id }.minByOrNull { kotlin.math.abs(it.key - near) }?.key

    /** A count only (`{"library":true}`): no rows, its waits ask for none. */
    private val countOnly = spec.optBoolean("library")

    /** How many pages hold rows now. */
    fun heldPages(): Int = rows.keys.map { it / pageSize }.toSet().size

    private fun valid(page: Int) = page == 0 || page * pageSize < total

    private fun complete(page: Int): Boolean {
        val from = page * pageSize
        val to = minOf(total, from + pageSize)
        return (from until to).all { rows.containsKey(it) }
    }

    private fun store(page: JSONObject) {
        val start = page.getInt("start")
        val a = page.getJSONArray("rows")
        for (i in 0 until a.length()) rows[start + i] = Photo.of(a.getJSONObject(i))
    }

    /** Reads [page]; if the daemon forgot the view, opens it anew and reads again. */
    private suspend fun readPage(page: Int): JSONObject {
        suspend fun once(): JSONObject {
            val v = view
            return parse(withContext(io) { api.viewRead(v, (page * pageSize).toLong(), pageSize.toLong()) })
        }
        return try {
            once()
        } catch (e: ViewException) {
            if (!isGone(e)) throw e
            reopen()
            once()
        }
    }

    private suspend fun loadPage(page: Int) {
        val j = readPage(page)
        val ver = j.getLong("version")
        // Older than the rows held (another load got there first): read again.
        if (ver < viewVersion) return
        // Newer: the other rows are of a version gone by; they are read again.
        if (ver > viewVersion) {
            rows.clear()
            viewVersion = ver
        }
        total = j.getInt("total")
        store(j)
    }

    /** Reads the pages in [pages] that aren't held (again, if the view moved on meanwhile). */
    private suspend fun fill(pages: List<Int>) {
        repeat(6) {
            if (closed) return
            val missing = pages.filter { valid(it) && !complete(it) }
            if (missing.isEmpty()) return
            for (p in missing) if (valid(p) && !complete(p)) loadPage(p)
        }
    }

    /** Makes the page of [pos] and its neighbours held, and lets the least recent pages go. */
    suspend fun ensure(pos: Int) {
        if (closed) return
        if (view < 0) open()
        val centre = (pos.coerceAtLeast(0)) / pageSize
        lastPage = centre
        wantedPos = -1
        var changed = false
        val wanted = ((centre - 1)..(centre + 1)).filter { it >= 0 && valid(it) }
        for (p in wanted) {
            recent.remove(p)
            recent.add(p)
        }
        if (wanted.any { !complete(it) }) {
            fill(wanted)
            changed = true
        }
        // The pages just wanted are the newest; the oldest go.
        while (recent.size > keepPages) {
            val old = recent.first()
            recent.remove(old)
            rows.subMap(old * pageSize, old * pageSize + pageSize).clear()
            changed = true
        }
        if (changed) bump()
    }

    /** Loads what [get] found missing. */
    suspend fun ensureWanted() {
        val w = wantedPos
        if (w >= 0) ensure(w)
    }

    private fun shift(from: Int, by: Int) {
        val moved = rows.tailMap(from, true).toList()
        for ((k, _) in moved) rows.remove(k)
        for ((k, v) in moved) rows[k + by] = v
    }

    private fun apply(op: JSONObject) {
        val pos = op.getInt("pos")
        val row = op.optJSONObject("row")?.let { Photo.of(it) }
        when (op.getString("op")) {
            "insert" -> {
                shift(pos, 1)
                if (row != null) rows[pos] = row
            }
            "remove" -> {
                rows.remove(pos)
                shift(pos + 1, -1)
            }
            "update" -> if (row != null) rows[pos] = row else rows.remove(pos)
        }
    }

    /** One wait on the view for the window around the last [ensure]d position, and what it says applied. */
    suspend fun waitAndApply(timeoutMs: Long) {
        if (view < 0 || closed) return
        val pos = maxOf(0, lastPage - 1) * pageSize
        val v = view
        val sent = viewVersion
        val answer = try {
            parse(withContext(io) { api.viewWait(v, sent, pos.toLong(), if (countOnly) 0L else (3 * pageSize).toLong(), timeoutMs) })
        } catch (e: ViewException) {
            if (closed) return
            if (!isGone(e)) throw e
            reopen()
            fill(recent.toList())
            bump()
            return
        }
        if (closed) return
        val reset = answer.optJSONObject("reset")
        if (reset != null) {
            rows.clear()
            viewVersion = reset.getLong("version")
            total = reset.getInt("total")
            store(reset)
            val start = reset.getInt("start")
            val n = reset.getJSONArray("rows").length()
            recent.clear()
            for (p in start / pageSize..(start + n - 1).coerceAtLeast(start) / pageSize) if (complete(p)) recent.add(p)
            bump()
            return
        }
        val newVersion = answer.getLong("version")
        // A load moved the rows to another version while this waited: these ops are of the one before.
        if (viewVersion != sent || newVersion == viewVersion) return
        val ops = answer.getJSONArray("ops")
        for (i in 0 until ops.length()) apply(ops.getJSONObject(i))
        viewVersion = newVersion
        total = answer.getInt("total")
        // Rows beyond the end are gone; rows that slid in without an op are read again.
        rows.tailMap(total, true).clear()
        fill(recent.toList())
        bump()
    }

    fun close() {
        closed = true
        if (view >= 0) api.viewClose(view)
        view = -1
        rows.clear()
        recent.clear()
    }

    /** As [close], from Main: the state at once, the blocking call on [io]. */
    suspend fun release() {
        closed = true
        val v = view
        view = -1
        rows.clear()
        recent.clear()
        if (v >= 0) withContext(io) { api.viewClose(v) }
    }
}

/** A group of a group view: the day, album or person, how many photos, the newest. */
data class PhotoGroup(val value: String, val count: Int, val first: Photo) {
    companion object {
        fun of(j: JSONObject) = PhotoGroup(j.getString("value"), j.getInt("count"), Photo.of(j.getJSONObject("first")))
    }
}

/**
 * A whole group view, held: groups are few (days, albums, people), and the
 * daemon tells what changes. Threading as [RowSource]: suspend functions from
 * Main, the blocking calls on [io].
 */
class GroupSource(
    val libraries: List<String>,
    val spec: String,
    private val api: ViewApi = CoreViewApi,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    var groups: List<PhotoGroup> by androidx.compose.runtime.mutableStateOf(emptyList())
        private set

    var version by mutableIntStateOf(0)
        private set

    private var view = -1L
    private var viewVersion = 0L
    private val libs get() = JSONArray(libraries).toString()

    /** Let go ([release]): it never opens again, and its waits end. */
    var closed = false
        private set

    private fun take(j: JSONObject, into: MutableList<PhotoGroup>) {
        val a = j.getJSONArray("groups")
        for (i in 0 until a.length()) into.add(PhotoGroup.of(a.getJSONObject(i)))
    }

    /** Opens the view and reads all its groups, all of one version. */
    private suspend fun openAndRead() {
        if (closed) throw ViewException("closed")
        val libs = libs
        var first = parse(withContext(io) { api.groupOpen(libs, spec, 0, 500) })
        repeat(6) {
            view = first.getLong("view")
            val ver = first.getLong("version")
            val total = first.getInt("total")
            val all = ArrayList<PhotoGroup>()
            take(first, all)
            var same = true
            while (all.size < total && same) {
                val v = view
                val at = all.size.toLong()
                val j = try {
                    parse(withContext(io) { api.groupRead(v, at, 500) })
                } catch (e: ViewException) {
                    if (!isGone(e)) throw e
                    // The view went: begin again with a new one.
                    first = parse(withContext(io) { api.groupOpen(libs, spec, 0, 500) })
                    same = false
                    null
                }
                if (j == null) break
                if (j.getLong("version") != ver || j.getJSONArray("groups").length() == 0) {
                    // It changed while reading (or ended short): begin again at the newer version.
                    val v2 = view
                    first = parse(withContext(io) { api.groupRead(v2, 0, 500) })
                    same = false
                } else {
                    take(j, all)
                }
            }
            if (same) {
                viewVersion = ver
                groups = all
                return
            }
        }
        throw ViewException("the group view kept changing")
    }

    suspend fun open() {
        openAndRead()
        version += 1
    }

    suspend fun waitAndApply(timeoutMs: Long) {
        if (view < 0 || closed) return
        val v = view
        val sent = viewVersion
        val answer = try {
            parse(withContext(io) { api.groupWait(v, sent, 0, 500, timeoutMs) })
        } catch (e: ViewException) {
            if (closed) return
            if (!isGone(e)) throw e
            open()
            return
        }
        if (closed) return
        val reset = answer.optJSONObject("reset")
        if (reset != null) {
            // A reset is a whole window of one version; take it, then the rest if there is more.
            val all = ArrayList<PhotoGroup>()
            take(reset, all)
            if (all.size < reset.getInt("total")) openAndRead() else {
                viewVersion = reset.getLong("version")
                groups = all
            }
            version += 1
            return
        }
        val newVersion = answer.getLong("version")
        if (newVersion == viewVersion) return
        val list = groups.toMutableList()
        val ops = answer.getJSONArray("ops")
        for (i in 0 until ops.length()) {
            val op = ops.getJSONObject(i)
            val pos = op.getInt("pos")
            when (op.getString("op")) {
                "upsert" -> {
                    val g = PhotoGroup.of(op.getJSONObject("group"))
                    if (pos < list.size && list[pos].value == g.value) list[pos] = g else list.add(pos.coerceAtMost(list.size), g)
                }
                "remove" -> if (pos < list.size) list.removeAt(pos)
            }
        }
        viewVersion = newVersion
        groups = list
        version += 1
    }

    fun close() {
        closed = true
        if (view >= 0) api.groupClose(view)
        view = -1
    }

    /** As [close], from Main: the blocking call on [io]. */
    suspend fun release() {
        closed = true
        val v = view
        view = -1
        if (v >= 0) withContext(io) { api.groupClose(v) }
    }
}

/** A cell of the timeline grid: a day's heading, or a photo (its row in the view). */
sealed class TimelineCell {
    data class Heading(val day: String) : TimelineCell()
    data class Pic(val row: Int) : TimelineCell()
}

/** The timeline by day: for each day a heading cell, then a cell for each of its photos. */
class TimelineLayout(private val days: List<Pair<String, Int>>) {
    /** Cell where each day's heading is, and the row of its first photo. */
    private val headCell = IntArray(days.size)
    private val firstRow = IntArray(days.size)
    val cells: Int

    init {
        var cell = 0
        var row = 0
        for ((i, d) in days.withIndex()) {
            headCell[i] = cell
            firstRow[i] = row
            cell += 1 + d.second
            row += d.second
        }
        cells = cell
    }

    /** The day whose block holds [cell]. */
    private fun dayOfCell(cell: Int): Int {
        var lo = 0
        var hi = days.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (headCell[mid] <= cell) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun at(cell: Int): TimelineCell {
        val d = dayOfCell(cell)
        return if (cell == headCell[d]) TimelineCell.Heading(days[d].first) else TimelineCell.Pic(firstRow[d] + cell - headCell[d] - 1)
    }

    /** The cell showing row [row]. */
    fun cellOf(row: Int): Int {
        var lo = 0
        var hi = days.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (firstRow[mid] <= row) lo = mid else hi = mid - 1
        }
        return headCell[lo] + 1 + (row - firstRow[lo])
    }

    /** `YYYY-MM` of the day at [cell], "" when undated. */
    fun monthAt(cell: Int): String = days[dayOfCell(cell)].first.take(7)

    /** The first cell of the grid line [cell] is on, [columns] to a line: a heading is a line of its own, each day's photos start a line. */
    fun lineStart(cell: Int, columns: Int): Int {
        if (days.isEmpty()) return cell - cell % columns
        val d = dayOfCell(cell)
        val h = headCell[d]
        if (cell <= h) return h
        return h + 1 + (cell - h - 1) / columns * columns
    }
}

/** A grid's lines: [columns] to a line, laid out by [layout] (days with headings), or none (cell i is row i). */
class GridLines(val layout: TimelineLayout?, val columns: Int) {
    fun cellOf(row: Int): Int = layout?.cellOf(row) ?: row

    fun lineStart(cell: Int): Int = layout?.lineStart(cell, columns) ?: (cell - cell % columns)

    /** The start of the line [k] lines above the one [cell] is on (0 at the top). */
    fun linesUp(cell: Int, k: Int): Int {
        var t = lineStart(cell)
        repeat(k) { if (t > 0) t = lineStart(t - 1) }
        return t
    }

    /** How many lines [cell] is below the line starting at [top] (0 if it's on it or above). */
    fun linesBelow(top: Int, cell: Int): Int {
        var t = lineStart(cell)
        var k = 0
        while (t > top && k < 1000) {
            t = lineStart(t - 1)
            k++
        }
        return k
    }
}

/**
 * Where the grid's top line starts after rows or days changed, so a photo
 * tracked on screen stays as many lines below the top as it was: it was at
 * [oldRow] under [old] with the top line at [oldTop]; it's now at [newRow]
 * under [new].
 */
fun keepTop(old: GridLines, oldTop: Int, oldRow: Int, new: GridLines, newRow: Int): Int =
    new.linesUp(new.cellOf(newRow), old.linesBelow(oldTop, old.cellOf(oldRow)))
