package ocd

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.LocalDate

/** Text files shared with the python tools: universal newlines on read, the platform's on write, and always written in place
 *  (replacing a file would break its hardlink into the mirror repository). */
object TextFile {
    fun newlines(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n')
    fun read(f: File, onError: CodingErrorAction = CodingErrorAction.REPORT): String =
        newlines(Charsets.UTF_8.newDecoder().onMalformedInput(onError).onUnmappableCharacter(onError).decode(ByteBuffer.wrap(f.readBytes())).toString())
    private fun disk(s: String) = s.replace("\n", System.lineSeparator()).toByteArray()
    fun write(f: File, s: String) { f.parentFile?.mkdirs(); f.writeBytes(disk(s)) }
    fun append(f: File, s: String) { f.parentFile?.mkdirs(); f.appendBytes(disk(s)) }
}

/** the first `n` code points (python slices count code points, not UTF-16 units) */
fun String.head(n: Int): String = if (length <= n || codePointCount(0, length) <= n) this else substring(0, offsetByCodePoints(0, n))
fun hex(s: String): Long = s.trim().removePrefix("0x").removePrefix("0X").toLong(16)

/** A checklist item id, by the kind of machine check that can close it. */
sealed interface ItemId {
    val raw: String
    val unit: String get() = "U-E$raw"
    /** whole function (or its .asm twin): closed by the compile gate */
    data class Lift(override val raw: String, val rva: String) : ItemId { val gateArg get() = "0x$rva" }
    /** one chunk of a big function: range coverage, line density and the compile gate */
    data class Chunk(override val raw: String, val rva: String, val suffix: String) : ItemId { val gateArg get() = "0x$rva$suffix" }
    /** the chunk table of a big function: closed when the table covers the range */
    data class Plan(override val raw: String, val rva: String) : ItemId
    /** everything else needs a person */
    data class Other(override val raw: String) : ItemId

    companion object {
        private val LIFT = Regex("X[1-7]\\.([0-9a-f]+)(?:\\.asm)?")
        private val CHUNK = Regex("X[1-7]\\.([0-9a-f]+)(\\.c\\d+)")
        private val PLAN = Regex("X[1-7]\\.([0-9a-f]+)\\.plan")
        fun parse(raw: String): ItemId =
            LIFT.matchEntire(raw)?.let { Lift(raw, it.groupValues[1]) }
                ?: CHUNK.matchEntire(raw)?.let { Chunk(raw, it.groupValues[1], it.groupValues[2]) }
                ?: PLAN.matchEntire(raw)?.let { Plan(raw, it.groupValues[1]) }
                ?: Other(raw)
    }
}

data class Counts(val done: Int, val open: Int)
data class ByteRange(val start: String, val end: String)
/** the checklist with a recomputed STATUS block, and the one-line summary of it */
data class StatusText(val text: String, val line: String)

/** The review ledger: a unit named here may be queued again (tools/nextitems.py nets it against reviewed.consumed.txt). Append-only. */
object Reviews {
    private val file get() = File(Cfg.PROG, "reviewed.txt")
    @Synchronized fun add(units: List<String>) { if (units.isNotEmpty()) TextFile.append(file, units.joinToString("\n") + "\n") }
}

/** docs/RENDER_CHECKLIST.md. The daemon is its only writer: ticks, the STATUS block, and the tools that rewrite it (started through [exclusive]). */
object Checklist {
    private val file get() = File(Cfg.REPO, "docs/RENDER_CHECKLIST.md")
    private val goalCopy get() = File(Cfg.REPO, "docs/RENDER_NATIVE_CHECKLIST.md")
    private val sizeFile get() = File(Cfg.REPO, "docs/data/native_functions.tsv")
    private val writer = Mutex()
    private val io = Any()                                             // a reader in this process never sees a half-written file

    private val OPEN_ID = Regex("(?md)^- \\[ \\] (\\S+) ")
    private val DONE_LINE = Regex("(?md)^- \\[x\\] ")
    private val OPEN_LINE = Regex("(?md)^- \\[ \\] ")
    private val SECTION = Regex("## (X\\w+)\\. ")
    private val ITEM = Regex("- \\[( |x)\\] (\\S+) ")
    private val SIZED = Regex("X[1-7]\\.([0-9a-f]+)(?:\\.asm)?")
    private val STATUS_BLOCK = Regex("<!-- STATUS:BEGIN -->[\\s\\S]*?<!-- STATUS:END -->\n")

    private val sizes by lazy { sizesIn(TextFile.read(sizeFile)) }
    /** the function's size in bytes for an item id such as X2.e817cf0, or null when the id names no sized function */
    fun sizeOf(id: String): Long? = SIZED.matchEntire(id)?.let { sizes[hex(it.groupValues[1])] }

    // ---- reading
    fun text(): String = synchronized(io) { TextFile.read(file) }
    fun openIn(text: String): Set<String> = OPEN_ID.findAll(text).mapTo(LinkedHashSet()) { it.groupValues[1] }
    /** open item ids; empty when the file cannot be read */
    fun openIds(): Set<String> = try { openIn(text()) } catch (_: Exception) { emptySet() }
    @Volatile private var countedAt = 0L
    @Volatile private var counted = Counts(0, 0)
    /** ticked and open items, recounted only when the file changes */
    fun counts(): Counts {
        val m = file.lastModified()
        if (m != countedAt) runCatching { val t = text(); counted = Counts(DONE_LINE.findAll(t).count(), OPEN_LINE.findAll(t).count()); countedAt = m }
        return counted
    }
    /** the address range an open item states, introduced by `word` ("range" for a chunk, "split" for a plan) */
    fun rangeIn(text: String, id: String, word: String): ByteRange? =
        Regex("(?md)^- \\[ \\] " + Regex.escape(id) + " .*?" + word + " (0x[0-9a-f]+)\\.\\.(0x[0-9a-f]+)").find(text)?.let { ByteRange(it.groupValues[1], it.groupValues[2]) }

    // ---- pure rewrites
    /** the text with item `id` flipped to done and the note appended to its line; null when it is not open */
    fun tickIn(text: String, id: String, note: String): String? {
        val m = Regex("(?md)^- \\[ \\] " + Regex.escape(id) + " (.*)$").find(text) ?: return null
        return text.replaceRange(m.range, "- [x] $id ${m.groupValues[1]} | $note")
    }
    /** function size in bytes by address */
    fun sizesIn(tsv: String): Map<Long, Long> = buildMap {
        for (l in tsv.split("\n")) { val p = l.split("\t"); if (!l.startsWith("#") && p.size > 3) put(hex(p[0]), hex(p[1])) }
    }
    private class Section(var done: Int = 0, var open: Int = 0, var lifted: Long = 0, var total: Long? = null)
    /** the text with its STATUS block recomputed (same wording as tools/checklist_status.py); null for a checklist without the native marker.
     *  `note` null leaves the "Last change" line out. */
    fun statusIn(text: String, sizes: Map<Long, Long>, note: String?, date: LocalDate): StatusText? {
        if ("<!-- NATIVE -->" !in text) return null
        val sections = sortedMapOf<String, Section>()
        var current: Section? = null
        for (l in text.split("\n")) {
            val head = SECTION.matchAt(l, 0)
            if (head != null) { current = sections.getOrPut(head.groupValues[1]) { Section() }; continue }
            val item = ITEM.matchAt(l, 0) ?: continue
            val s = current ?: continue
            val ticked = item.groupValues[1] == "x"
            if (ticked) s.done++ else s.open++
            val bytes = SIZED.matchEntire(item.groupValues[2])?.let { sizes[hex(it.groupValues[1])] } ?: continue
            s.total = (s.total ?: 0) + bytes
            if (ticked) s.lifted += bytes
        }
        val done = sections.values.sumOf { it.done }; val open = sections.values.sumOf { it.open }
        val lifted = sections.values.sumOf { it.lifted }; val total = sections.values.sumOf { it.total ?: 0 }
        val rows = sections.entries.joinToString("\n") { (k, s) ->
            "| $k | ${s.done} | ${s.open} | " + (s.total?.let { "${s.lifted / 1024} / ${it / 1024} KB (${100 * s.lifted / maxOf(it, 1)}%)" } ?: "") + " |"
        }
        val block = "<!-- STATUS:BEGIN -->\n" +
            "## STATUS (auto-updated by tools/checklist_status.py after every tick; last update $date)\n" +
            "**Items: $done done / $open open.** Lifted code (L1, statically complete, liftcheck OK): **${lifted / 1024} of ${total / 1024} KB (${100 * lifted / maxOf(total, 1)}%)**. " +
            "The done state is Native mode over the whole path (X6z); until then this number is the honest progress, and nothing is live-verified (L2) before the gates.\n" +
            (if (note != null) "**Last change:** $note" else "") + "\n\n" +
            "| Section | done | open | lifted bytes |\n|---|---|---|---|\n" + rows + "\n<!-- STATUS:END -->\n"
        return StatusText(STATUS_BLOCK.replace(text) { block }, "$done done / $open open; lifted ${lifted / 1024}/${total / 1024} KB")
    }

    // ---- writing (always under `writer`)
    private fun save(text: String) = synchronized(io) { TextFile.write(file, text) }
    private fun publish(text: String, note: String?, reviewed: List<String>): String {
        Reviews.add(reviewed)
        val status = statusIn(text, sizesIn(TextFile.read(sizeFile)), note, LocalDate.now())
        if (status == null) {                                          // not the native checklist: the script still knows that layout
            save(text)
            return py(*listOfNotNull("tools/checklist_status.py", note).toTypedArray()).first.trim()
        }
        save(status.text)
        runCatching { goalCopy.writeBytes(file.readBytes()) }          // the goal-named copy, hardlinked into the mirror repository
        return status.line
    }
    /** record reviews and recompute the STATUS block; returns the summary line */
    suspend fun update(note: String?, reviewed: List<String> = emptyList()): String = writer.withLock { publish(text(), note, reviewed) }
    /** flip one open item to done, ledger its unit as reviewed, recompute the STATUS block; false when the item was not open */
    suspend fun tick(item: ItemId, note: String): Boolean = writer.withLock {
        val ticked = tickIn(text(), item.raw, note)
        if (ticked != null) publish(ticked, "tick ${item.raw}", listOf(item.unit))
        ticked != null
    }
    /** run a tool that rewrites the checklist itself, with every other write held back */
    suspend fun <T> exclusive(block: suspend () -> T): T = writer.withLock { block() }
}
