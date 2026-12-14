package org.vork.photos

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun photoJson(id: String) = JSONObject().put("ns", "lib").put("id", id).put("when", "2024-01-01T00:00:00")

/** A row view in memory: photos "p0".."pN-1", counting the calls it gets. */
private class FakeApi(n: Int) : ViewApi {
    val rows = MutableList(n) { "p$it" }
    var nextView = 1L
    var version = 1L
    val opens = ArrayList<Long>()
    val reads = ArrayList<Long>()
    /** What changed from version v to v+1, by v. */
    val history = HashMap<Long, JSONObject>()
    /** The next read answers "no such view". */
    var forgetOnRead = false

    /** The daemon's rows change: a remove at [pos], now version+1. */
    fun remove(pos: Int) {
        rows.removeAt(pos)
        history[version] = JSONObject().put("op", "remove").put("pos", pos).put("row", JSONObject.NULL)
        version++
    }

    /** Answers queued for the next waits. */
    val waits = ArrayDeque<String>()
    /** The window length each wait asked for. */
    val waitLens = ArrayList<Long>()

    /** The daemon's rows change: [id] inserted at [pos], now version+1. */
    fun insert(pos: Int, id: String) {
        rows.add(pos, id)
        history[version] = JSONObject().put("op", "insert").put("pos", pos).put("row", JSONObject.NULL)
        version++
    }

    private fun page(view: Long, pos: Long, len: Long): String {
        val a = JSONArray()
        for (i in pos.toInt() until minOf(rows.size, (pos + len).toInt())) a.put(photoJson(rows[i]))
        return JSONObject().put("view", view).put("version", version).put("total", rows.size).put("start", pos).put("rows", a).toString()
    }

    override fun viewOpen(libraries: String, spec: String, pos: Long, len: Long): String {
        val v = nextView++
        opens.add(v)
        return page(v, pos, len)
    }

    override fun viewRead(view: Long, pos: Long, len: Long): String {
        if (forgetOnRead) {
            forgetOnRead = false
            return """{"error":"no such view"}"""
        }
        reads.add(pos)
        return page(view, pos, len)
    }

    override fun viewWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String =
        waits.removeFirstOrNull().also { waitLens.add(len) } ?: run {
            val ops = JSONArray()
            for (v in version until this.version) ops.put(history.getValue(v))
            JSONObject().put("version", this.version).put("total", rows.size).put("ops", ops).toString()
        }

    override fun viewClose(view: Long) {}
    override fun groupOpen(libraries: String, spec: String, pos: Long, len: Long) = error("unused")
    override fun groupRead(view: Long, pos: Long, len: Long) = error("unused")
    override fun groupWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long) = error("unused")
    override fun groupClose(view: Long) {}
}

class ViewsTest {
    private fun source(api: FakeApi, pageSize: Int = 200, keep: Int = 8) =
        RowSource(listOf("lib"), JSONObject().put("timeline", true), api, pageSize, keep, Dispatchers.Unconfined)

    @Test
    fun pages_load_on_demand() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        assertEquals(1000, s.total)
        assertNull(s.get(450))
        s.ensure(450)
        assertEquals("p450", s.get(450)?.id)
        // Page 2 and its neighbours, no further.
        assertTrue(api.reads.toString(), api.reads.all { it in listOf(200L, 400L, 600L) })
        assertTrue(api.reads.contains(400L))
    }

    @Test
    fun keeps_at_most_keepPages_pages() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api, pageSize = 10, keep = 8)
        s.open()
        for (pos in listOf(5, 905, 105, 805, 205, 705, 305, 605, 405, 505, 55, 855, 155, 755, 255, 655, 355, 555, 455, 955)) {
            s.ensure(pos)
            assertTrue(s.heldPages() <= 8)
        }
        assertEquals("p955", s.get(955)?.id)
        assertNull(s.get(5))
    }

    @Test
    fun applies_ops_and_keeps_window() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        s.ensure(450)
        val before449 = s.get(449)!!.id
        val ops = JSONArray()
            .put(JSONObject().put("op", "insert").put("pos", 0).put("row", photoJson("X")))
            .put(JSONObject().put("op", "remove").put("pos", 451))
        // The daemon's rows change the same way (re-reads see them).
        api.rows.add(0, "X")
        api.rows.removeAt(451)
        api.version = 2
        api.waits.add(JSONObject().put("version", 2).put("total", 1000).put("ops", ops).toString())
        s.waitAndApply(100)
        assertEquals("X", s.get(0)?.id)
        assertEquals(before449, s.get(450)?.id)
        assertEquals(1000, s.total)
    }

    @Test
    fun reopens_after_no_such_view() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        s.ensure(450)
        api.waits.add("""{"error":"no such view"}""")
        val opensBefore = api.opens.size
        s.waitAndApply(100)
        assertEquals(opensBefore + 1, api.opens.size)
        assertNotNull(s.get(450))
        assertEquals("p450", s.get(450)?.id)
    }

    /** A page read at a newer version than the rows held: ops must not apply twice. */
    @Test
    fun page_read_at_newer_version_is_not_shifted_twice() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        s.ensure(450)
        api.remove(0)
        // Scrolling on reads page 4 at the new version, while 1..3 are at the old one.
        s.ensure(650)
        s.waitAndApply(100)
        s.ensure(650)
        for (pos in 400 until 999) assertEquals("position $pos", api.rows[pos], s.get(pos)?.id)
    }

    @Test
    fun read_after_no_such_view_reopens_and_retries() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        api.forgetOnRead = true
        val opens = api.opens.size
        s.ensure(450)
        assertEquals(opens + 1, api.opens.size)
        assertEquals("p450", s.get(450)?.id)
    }

    @Test
    fun layout_cells() {
        val l = TimelineLayout(listOf("2024-08-02" to 3, "2024-08-01" to 2, "" to 1))
        assertEquals(9, l.cells)
        assertEquals(TimelineCell.Heading("2024-08-02"), l.at(0))
        assertEquals(TimelineCell.Pic(0), l.at(1))
        assertEquals(TimelineCell.Heading("2024-08-01"), l.at(4))
        assertEquals(TimelineCell.Pic(3), l.at(5))
        assertEquals(TimelineCell.Heading(""), l.at(7))
        assertEquals(TimelineCell.Pic(5), l.at(8))
        assertEquals(5, l.cellOf(3))
        assertEquals("2024-08", l.monthAt(5))
    }

    @Test
    fun released_source_never_opens_again() = runBlocking {
        val api = FakeApi(10)
        val s = source(api)
        s.open()
        s.ensure(0)
        s.release()
        api.waits.add("""{"error":"no such view"}""")
        s.waitAndApply(10)
        s.ensure(0)
        assertEquals(1, api.opens.size)
        assertTrue(s.closed)
        assertNull(s.get(0))
    }

    @Test
    fun index_of_finds_a_photo_after_inserts_above_it() = runBlocking {
        val api = FakeApi(50)
        val s = source(api, pageSize = 20)
        s.open()
        s.ensure(0)
        assertEquals(10, s.indexOf("lib", "p10", 10))
        api.insert(0, "new1")
        api.insert(0, "new2")
        s.waitAndApply(10)
        assertEquals(12, s.indexOf("lib", "p10", 10))
        assertNull(s.indexOf("lib", "p49", 10))
    }

    @Test
    fun count_views_wait_for_no_rows() = runBlocking {
        val api = FakeApi(30)
        val count = RowSource(listOf("lib"), JSONObject().put("library", true), api, 200, 8, Dispatchers.Unconfined)
        count.open()
        count.waitAndApply(10)
        val timeline = source(api)
        timeline.open()
        timeline.ensure(0)
        timeline.waitAndApply(10)
        assertEquals(listOf(0L, 600L), api.waitLens)
        assertEquals(30, count.total)
    }

    @Test
    fun inserts_at_row_0_keep_the_tracked_photo_on_the_top_line() {
        val g = GridLines(null, 4)
        var top = 8
        var row = 8
        val tops = ArrayList<Int>()
        repeat(4) {
            val now = row + 1
            top = keepTop(g, top, row, g, now)
            row = now
            tops.add(top)
            assertEquals(g.lineStart(g.cellOf(row)), top)
        }
        assertEquals(listOf(8, 8, 8, 12), tops)
    }

    @Test
    fun a_new_day_above_keeps_the_tracked_photo_on_the_top_line() {
        val old = GridLines(TimelineLayout(listOf("2024-08-02" to 3, "2024-08-01" to 5)), 4)
        // Row 5 is the third photo of 1 August: cell 7, on the line starting at 5.
        assertEquals(7, old.cellOf(5))
        assertEquals(5, old.lineStart(7))
        val new = GridLines(TimelineLayout(listOf("2024-08-03" to 1, "2024-08-02" to 3, "2024-08-01" to 5)), 4)
        assertEquals(7, keepTop(old, 5, 5, new, 6))
        assertEquals(new.lineStart(new.cellOf(6)), 7)
    }

    @Test
    fun a_day_emptied_above_keeps_the_tracked_photo_and_the_heading_over_it() {
        val old = GridLines(TimelineLayout(listOf("a" to 2, "b" to 3)), 4)
        // Row 3: day b's second photo, cell 5, line 4; b's heading (cell 3) is the top line.
        assertEquals(5, old.cellOf(3))
        assertEquals(4, keepTop(old, 4, 3, old, 3))
        val new = GridLines(TimelineLayout(listOf("b" to 3)), 4)
        // With the photo's line at the top: its line in the new layout.
        assertEquals(1, keepTop(old, 4, 3, new, 1))
        // With the heading at the top, one line above the photo: the heading stays at the top.
        assertEquals(0, keepTop(old, 3, 3, new, 1))
    }
}
