package org.vork.photos

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The photos core (Rust, `android/jni`), the same as the GTK and Haiku
 * front ends use. Every call blocks: call it off the main thread. Answers
 * are JSON; errors are a string, "" when fine.
 */
object Core {
    init {
        System.loadLibrary("vork_photos")
    }

    /** `storage`: the class whose static `connect()` gives connections. */
    external fun init(storage: Class<*>)
    /** Keeps the query cache in [path] across starts (ADR-0040). */
    external fun keepQueryCache(path: String)
    /** The libraries this app may use: `[{name, writable}]`, or `{"error"}`. */
    external fun libraries(): String
    /** Every picture in `libraries` (a JSON array), newest first, or `{"error"}`. */
    external fun photos(libraries: String): String
    /** Keeps the photos of [libraries] as a list of this load's own: `{"id", "count"}` or `{"error"}` (ADR-0040). */
    external fun photosBegin(libraries: String): String
    /** Photos [offset] until [offset] + [limit] of list [id], as a JSON array, or `{"error"}`. */
    external fun photosPage(id: Long, offset: Int, limit: Int): String
    /** Lets list [id] go. */
    external fun photosEnd(id: Long)
    /** Opens a row view (ADR-0041): [spec] `{"timeline":true}`, `{"album":["A","a"]}`, `{"person":"id"}` or `{"library":true}`; `{view, version, total, start, rows}` or `{"error"}`. */
    external fun viewOpen(libraries: String, spec: String, pos: Long, len: Long): String
    /** Rows [pos] until [pos] + [len] of [view], as `viewOpen` answers. */
    external fun viewRead(view: Long, pos: Long, len: Long): String
    /** Waits for [view] to pass [version]: `{version, total, ops}`, `{reset: page}` or `{"error"}`. */
    external fun viewWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String
    external fun viewClose(view: Long)
    /** Opens a group view: [spec] "days", "albums" or "people"; `{view, version, total, start, groups: [{value, count, first}]}`. */
    external fun groupOpen(libraries: String, spec: String, pos: Long, len: Long): String
    external fun groupRead(view: Long, pos: Long, len: Long): String
    /** As `viewWait`, with `upsert`/`remove` ops. */
    external fun groupWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String
    external fun groupClose(view: Long)
    /** The albums: `[{name, count, variants, cover}]`. */
    external fun albums(libraries: String): String
    /** Block `cap` of a record in `ns` if at most `max` bytes, else null. */
    external fun read(ns: String, cap: String, max: Long): ByteArray?
    /** Bytes `offset..offset + len` of block `cap` of a record in `ns` (a video played as it comes), or null. */
    external fun readRange(ns: String, cap: String, offset: Long, len: Long): ByteArray?
    /** Imports the video open at `fd` (owned by the core from now on) a piece at a time, with its frames (JPEG, or null): its record ID, or "error: …". */
    external fun importVideo(ns: String, fd: Int, path: String, mtimeMs: Long, mime: String, thumb: ByteArray?, preview: ByteArray?): String
    /** Imports the picture open at `fd` (owned by the core from now on): its record ID, or "error: …". */
    external fun importPhoto(ns: String, fd: Int, path: String, mtimeMs: Long): String
    /** `photos`: a JSON array of `{ns, id}`. */
    external fun setFavorite(photos: String, on: Boolean): String
    external fun people(libraries: String): String
    /** Names `person` (`{ns, id, …}`) `name`, on their record and their photos in `libraries`: "" when fine. */
    external fun renamePerson(libraries: String, person: String, name: String): String
    /** Person `from` is `into` (each `{ns, id, …}`): their photos in `libraries` are tagged with `into`, `from` goes. "" when fine. */
    external fun mergePerson(libraries: String, from: String, into: String): String
    external fun fileInAlbum(photos: String, name: String, on: Boolean): String
    external fun setCover(libraries: String, name: String, photo: String): String
    external fun renameAlbum(libraries: String, from: String, to: String): String
    /** Moves `photos` (`[{ns, id}]`) into library `to`: content by reference, out of where they were. */
    external fun movePhotos(photos: String, to: String): String
    /** Deletes `photos` (`[{ns, id}]`) from their libraries, on every device. */
    external fun deletePhotos(photos: String): String
    /** Moves every photo of album `name` in `libraries` into library `to`. */
    external fun moveAlbum(libraries: String, name: String, to: String): String
    /** `{library: change count}`: reload when they differ. */
    external fun changeCounts(libraries: String): String
    /** Waits (at most `timeoutMs`) until a library in `known` (`{library: count}`) changes: `{changed, known}`. */
    external fun waitChange(known: String, timeoutMs: Long): String
    /** Where the core writes its own panics (a folder, and the header each report starts with). */
    external fun crashDir(dir: String, header: String)
    /** A crash or trouble report to vØrk storage (`kind`, from `source`): true once it took it. */
    external fun crashReport(kind: String, source: String, text: String): Boolean
}

suspend fun <T> core(work: () -> T): T = withContext(Dispatchers.IO) { work() }
