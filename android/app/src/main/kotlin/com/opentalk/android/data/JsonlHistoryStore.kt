package com.opentalk.android.data

import com.opentalk.android.api.HistoryStore
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/** A store whose `clear()` can invalidate tickets issued before it (see `PrivacyGate`). */
interface ClearTracking {
    /** Bumped by every `clear()`. */
    val clearEpoch: Long

    /**
     * Appends [entry] only while [clearEpoch] still equals [epoch]; the check and the write happen under the store's
     * own lock, so a `clear()` can never fall between them. Returns whether the entry was written.
     */
    suspend fun appendIfNotCleared(entry: HistoryEntry, epoch: Long): Boolean
}

/**
 * `filesDir/history.jsonl`: append-only JSON Lines, one `core/history.rs` Entry per line (PLAN D8).
 *
 * Same robustness rules as the desktop: an append is a single flushed write that first repairs a torn tail (a last
 * line without its newline), unparseable lines are skipped on load and PRESERVED verbatim by the rewriting
 * operations (they may belong to a newer version), delete / prune rewrite through a temp file + rename, a UTF-8 BOM
 * on a line is tolerated. Every file operation runs under one mutex on `Dispatchers.IO`.
 *
 * @param now clock for ids and retention (tests inject one).
 */
class JsonlHistoryStore(
    filesDir: File,
    private val now: () -> Long = System::currentTimeMillis,
) : HistoryStore, ClearTracking {
    private val file = File(filesDir, FILE_NAME)
    private val mutex = Mutex()
    private val lastId = AtomicLong(0)
    private val clears = AtomicLong(0)
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override val changes: SharedFlow<Unit> = changed

    override val clearEpoch: Long get() = clears.get()

    /** Unix ms, bumped past every id this process has issued or seen (desktop `next_id`). */
    override fun nextId(): Long = lastId.updateAndGet { maxOf(now(), it + 1) }

    override suspend fun append(entry: HistoryEntry) {
        appendChecked(entry, null)
    }

    override suspend fun appendIfNotCleared(entry: HistoryEntry, epoch: Long): Boolean = appendChecked(entry, epoch)

    private suspend fun appendChecked(entry: HistoryEntry, epoch: Long?): Boolean {
        val stored = prepare(entry)
        val line = (CODEC.encodeToString(HistoryEntry.serializer(), stored) + "\n").toByteArray(Charsets.UTF_8)
        val written = io {
            // clear() bumps the epoch under this same lock, so this check cannot be overtaken by a clear.
            if (epoch != null && clears.get() != epoch) return@io false
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { f ->
                var payload = line
                val len = f.length()
                if (len > 0) {
                    f.seek(len - 1)
                    // A crash mid-append can leave a line without its newline: start on a fresh line so the damage
                    // stays confined to that one (skipped) line.
                    if (f.read() != '\n'.code) payload = byteArrayOf('\n'.code.toByte()) + line
                }
                f.seek(len)
                f.write(payload)
                f.fd.sync()
            }
            true
        }
        if (written) changed.tryEmit(Unit)
        return written
    }

    /** Gives id 0 a fresh id and keeps later [nextId] calls ahead of explicitly chosen ids. */
    private fun prepare(entry: HistoryEntry): HistoryEntry {
        if (entry.id == 0L) {
            val ts = if (entry.ts == 0L) now() else entry.ts
            val id = lastId.updateAndGet { maxOf(ts, it + 1) }
            return entry.copy(id = id, ts = ts)
        }
        lastId.accumulateAndGet(entry.id) { a, b -> maxOf(a, b) }
        return entry
    }

    override suspend fun find(id: Long): HistoryEntry? = io { findLocked(id) }

    override suspend fun load(limit: Int): List<HistoryEntry> = io { readAll() }.take(limit.coerceAtLeast(0))

    override suspend fun search(query: String, includeDiscarded: Boolean, limit: Int): List<HistoryEntry> {
        val all = io { readAll() }
        return HistoryQuery.visible(all, query, includeDiscarded).map { all[it] }.take(limit.coerceAtLeast(0))
    }

    override suspend fun recentOk(n: Int): List<HistoryEntry> = io { recentOkLocked(n) }

    override suspend fun delete(id: Long) {
        io { rewriteKeeping { it.id != id } }
        changed.tryEmit(Unit)
    }

    override suspend fun clear() {
        io {
            clears.incrementAndGet()
            if (file.exists() && !file.delete()) throw IOException("could not delete the history file")
        }
        changed.tryEmit(Unit)
    }

    override suspend fun prune(retentionDays: Int) {
        if (retentionDays <= 0) return
        val cutoff = now() - retentionDays * DAY_MS
        val removed = io { rewriteKeeping { it.ts >= cutoff } }
        if (removed > 0) changed.tryEmit(Unit)
    }

    // ---- file access (call only inside io {}) ----

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    private fun readAll(): List<HistoryEntry> {
        val bytes = try {
            if (file.isFile) file.readBytes() else return emptyList()
        } catch (e: IOException) {
            OtLog.w(TAG, "history unreadable: ${e.javaClass.simpleName}")
            return emptyList()
        }
        return newestFirst(lines(bytes).mapNotNull { parse(bytes, it) })
    }

    private fun findLocked(id: Long): HistoryEntry? {
        // The entry a user opens is usually a recent one: look at the end of the file first and widen the window.
        var window = TAIL_BYTES * 4
        while (true) {
            val (start, buf) = readTail(window) ?: return null
            val whole = start == 0L
            val body = wholeLines(start, buf)
            val found = lines(body).asReversed()
                .filter { whole || hasId(body, it, id) }
                .mapNotNull { parse(body, it) }
                .firstOrNull { it.id == id }
            if (found != null || whole) return found
            window *= 2
        }
    }

    private fun recentOkLocked(n: Int): List<HistoryEntry> {
        if (n <= 0) return emptyList()
        var window = TAIL_BYTES
        while (true) {
            val (start, buf) = readTail(window) ?: return emptyList()
            val body = wholeLines(start, buf)
            val ok = lines(body).mapNotNull { parse(body, it) }
                .filter { it.status == HistoryStatus.OK && it.text.isNotBlank() }
            if (ok.size >= n || start == 0L) return newestFirst(ok).take(n)
            window *= 2
        }
    }

    /** Newest first by (ts, id) descending; ties keep reverse file order (a stable sort of the reversed list). */
    private fun newestFirst(inFileOrder: List<HistoryEntry>): List<HistoryEntry> =
        inFileOrder.asReversed().sortedWith(compareByDescending<HistoryEntry> { it.ts }.thenByDescending { it.id })

    /** The last [window] bytes (all of it when shorter) and the offset they start at; null when there is no file. */
    private fun readTail(window: Long): Pair<Long, ByteArray>? {
        if (!file.isFile) return null
        return try {
            RandomAccessFile(file, "r").use { f ->
                val len = f.length()
                val start = maxOf(0L, len - window)
                f.seek(start)
                val buf = ByteArray((len - start).toInt())
                f.readFully(buf)
                start to buf
            }
        } catch (e: IOException) {
            OtLog.w(TAG, "history unreadable: ${e.javaClass.simpleName}")
            null
        }
    }

    /** [buf] read from offset [start] without the partial line a cut start lands in. */
    private fun wholeLines(start: Long, buf: ByteArray): ByteArray {
        if (start == 0L) return buf
        val nl = buf.indexOf('\n'.code.toByte())
        return if (nl < 0) ByteArray(0) else buf.copyOfRange(nl + 1, buf.size)
    }

    /**
     * Rewrites the file keeping every line [keep] approves; unparseable lines are preserved verbatim. Returns the
     * number of removed entries (no write happens when it is 0).
     */
    private fun rewriteKeeping(keep: (HistoryEntry) -> Boolean): Int {
        if (!file.isFile) return 0
        val bytes = file.readBytes()
        val out = java.io.ByteArrayOutputStream(bytes.size)
        var removed = 0
        for (range in lines(bytes)) {
            val entry = parse(bytes, range)
            if (entry != null && !keep(entry)) {
                removed++
                continue
            }
            var end = range.last + 1
            if (end > range.first && bytes[end - 1] == '\r'.code.toByte()) end--
            out.write(bytes, range.first, end - range.first)
            out.write('\n'.code)
        }
        if (removed == 0) return 0
        AtomicFiles.write(file, File(file.parentFile, "$FILE_NAME.tmp"), out.toByteArray())
        return removed
    }

    // ---- line handling ----

    /** Non-blank lines of [bytes] as index ranges (the newline excluded). */
    private fun lines(bytes: ByteArray): List<IntRange> {
        val ranges = ArrayList<IntRange>()
        var start = 0
        val nl = '\n'.code.toByte()
        for (i in 0..bytes.size) {
            if (i == bytes.size || bytes[i] == nl) {
                if (i > start && !isBlank(bytes, start, i)) ranges += start until i
                start = i + 1
            }
        }
        return ranges
    }

    private fun isBlank(bytes: ByteArray, from: Int, to: Int): Boolean {
        for (i in from until to) {
            val b = bytes[i].toInt()
            if (b != ' '.code && b != '\t'.code && b != '\r'.code && b != '\n'.code && b != 0x0C) return false
        }
        return true
    }

    /**
     * Cheap pre-filter: does [range] hold an `"id"` key followed (after optional whitespace around the colon) by the
     * number [id]? Tolerates hand-edited spacing; a false positive is harmless because the line is parsed afterwards.
     */
    private fun hasId(bytes: ByteArray, range: IntRange, id: Long): Boolean {
        val digits = id.toString().toByteArray(Charsets.US_ASCII)
        val end = range.last + 1
        var i = range.first
        while (i + KEY_ID.size <= end) {
            if (matchesAt(bytes, i, KEY_ID)) {
                var k = i + KEY_ID.size
                while (k < end && isSpace(bytes[k])) k++
                if (k < end && bytes[k] == ':'.code.toByte()) {
                    k++
                    while (k < end && isSpace(bytes[k])) k++
                    if (k + digits.size <= end && matchesAt(bytes, k, digits) &&
                        (k + digits.size == end || bytes[k + digits.size] !in '0'.code.toByte()..'9'.code.toByte())
                    ) return true
                }
            }
            i++
        }
        return false
    }

    private fun matchesAt(bytes: ByteArray, at: Int, pattern: ByteArray): Boolean {
        for (j in pattern.indices) if (bytes[at + j] != pattern[j]) return false
        return true
    }

    private fun isSpace(b: Byte): Boolean = b == ' '.code.toByte() || b == '\t'.code.toByte() || b == '\r'.code.toByte()

    private fun parse(bytes: ByteArray, range: IntRange): HistoryEntry? {
        var from = range.first
        var to = range.last + 1
        if (to > from && bytes[to - 1] == '\r'.code.toByte()) to--
        // A hand-edited file may start with a UTF-8 BOM.
        if (to - from >= 3 && bytes[from] == 0xEF.toByte() && bytes[from + 1] == 0xBB.toByte() && bytes[from + 2] == 0xBF.toByte()) from += 3
        if (to <= from) return null
        return try {
            CODEC.decodeFromString(HistoryEntry.serializer(), String(bytes, from, to - from, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val FILE_NAME = "history.jsonl"
        const val TAG = "HistoryStore"
        const val TAIL_BYTES = 64L * 1024
        const val DAY_MS = 86_400_000L
        val KEY_ID = "\"id\"".toByteArray(Charsets.US_ASCII)
        val CODEC: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = false
            coerceInputValues = true
        }
    }
}
