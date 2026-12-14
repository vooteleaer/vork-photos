package org.vork.photos

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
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
 * position; ops from vorkd move them. Not thread safe: call it from one
 * coroutine at a time (the screen reads [get] on the main thread between).
 */
class RowSource(
    val libraries: List<String>,
    val spec: JSONObject,
    private val api: ViewApi = CoreViewApi,
    val pageSize: Int = 200,
    val keepPages: Int = 8,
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
        val j = parse(api.viewOpen(libs, spec.toString(), 0, 0))
        view = j.getLong("view")
        viewVersion = j.getLong("version")
        total = j.getInt("total")
        bump()
    }

    /** The photo at [pos] if its page is held; else null, and the page is wanted. */
    fun get(pos: Int): Photo? {
        val p = rows[pos]
        if (p == null && pos in 0 until total) wantedPos = pos
        return p
    }

    /** How many pages hold rows now. */
    fun heldPages(): Int = rows.keys.map { it / pageSize }.toSet().size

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

    private fun loadPage(page: Int) {
        val j = parse(api.viewRead(view, (page * pageSize).toLong(), pageSize.toLong()))
        total = j.getInt("total")
        store(j)
    }

    /** Makes the page of [pos] and its neighbours held, and lets the least recent pages go. */
    suspend fun ensure(pos: Int) {
        if (view < 0) open()
        val centre = (pos.coerceAtLeast(0)) / pageSize
        lastPage = centre
        wantedPos = -1
        val last = maxOf(0, (total - 1) / pageSize)
        var changed = false
        for (p in (centre - 1)..(centre + 1)) {
            if (p < 0 || p > last) continue
            recent.remove(p)
            recent.add(p)
            if (!complete(p)) {
                loadPage(p)
                changed = true
            }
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
        if (view < 0) return
        val pos = maxOf(0, lastPage - 1) * pageSize
        val answer = try {
            parse(api.viewWait(view, viewVersion, pos.toLong(), (3 * pageSize).toLong(), timeoutMs))
        } catch (e: ViewException) {
            if (!isGone(e)) throw e
            reopen()
            return
        }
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
        val v = answer.getLong("version")
        if (v == viewVersion) return
        val ops = answer.getJSONArray("ops")
        for (i in 0 until ops.length()) apply(ops.getJSONObject(i))
        viewVersion = v
        total = answer.getInt("total")
        // Rows beyond the end are gone; rows that slid in without an op are read again.
        rows.tailMap(total, true).clear()
        for (p in recent.toList()) if (p * pageSize < total && !complete(p)) loadPage(p)
        bump()
    }

    /** The daemon forgot the view: open it again and read the held pages anew. */
    private fun reopen() {
        val held = recent.toList()
        val j = parse(api.viewOpen(libs, spec.toString(), 0, 0))
        view = j.getLong("view")
        viewVersion = j.getLong("version")
        total = j.getInt("total")
        rows.clear()
        for (p in held) if (p * pageSize < total || p == 0) loadPage(p)
        bump()
    }

    fun close() {
        if (view >= 0) api.viewClose(view)
        view = -1
        rows.clear()
        recent.clear()
    }
}

/** A group of a group view: the day, album or person, how many photos, the newest. */
data class PhotoGroup(val value: String, val count: Int, val first: Photo) {
    companion object {
        fun of(j: JSONObject) = PhotoGroup(j.getString("value"), j.getInt("count"), Photo.of(j.getJSONObject("first")))
    }
}

/** A whole group view, held: groups are few (days, albums, people), and the daemon tells what changes. */
class GroupSource(val libraries: List<String>, val spec: String, private val api: ViewApi = CoreViewApi) {
    var groups: List<PhotoGroup> by androidx.compose.runtime.mutableStateOf(emptyList())
        private set

    var version by mutableIntStateOf(0)
        private set

    private var view = -1L
    private var viewVersion = 0L
    private val libs get() = JSONArray(libraries).toString()

    private fun readAll(first: JSONObject): List<PhotoGroup> {
        view = first.getLong("view")
        viewVersion = first.getLong("version")
        val total = first.getInt("total")
        val all = ArrayList<PhotoGroup>()
        fun take(j: JSONObject) {
            val a = j.getJSONArray("groups")
            for (i in 0 until a.length()) all.add(PhotoGroup.of(a.getJSONObject(i)))
        }
        take(first)
        while (all.size < total) {
            val before = all.size
            take(parse(api.groupRead(view, all.size.toLong(), 500)))
            if (all.size == before) break
        }
        return all
    }

    suspend fun open() {
        groups = readAll(parse(api.groupOpen(libs, spec, 0, 500)))
        version += 1
    }

    suspend fun waitAndApply(timeoutMs: Long) {
        if (view < 0) return
        val answer = try {
            parse(api.groupWait(view, viewVersion, 0, 500, timeoutMs))
        } catch (e: ViewException) {
            if (!isGone(e)) throw e
            open()
            return
        }
        val reset = answer.optJSONObject("reset")
        if (reset != null) {
            groups = readAll(reset)
            version += 1
            return
        }
        val v = answer.getLong("version")
        if (v == viewVersion) return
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
        viewVersion = v
        groups = list
        version += 1
    }

    fun close() {
        if (view >= 0) api.groupClose(view)
        view = -1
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
}
