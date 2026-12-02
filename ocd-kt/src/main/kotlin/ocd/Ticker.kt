package ocd

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

enum class Verdict { YES, NO }

/** what a unit's report claims: its CLOSES? verdict (if it has one) and whether it says it is finished */
data class Closes(val verdict: Verdict?, val done: Boolean)

object UnitReport {
    fun file(id: String) = File(Cfg.PROG, "oc_U-E$id.md")
    private val VERDICT = Regex("\\b(YES|NO)\\b")
    private val DONE = Regex("(?imd)(?:^|## NEXT[ \\t]*\\n?)DONE\\b")
    private val DONE_HEADING = Regex("(?md)^## DONE[ \\t]*$")
    private val GATE_CLAIM = Regex("(?md)GATE OK\\.?[ \\t]*$")

    fun closes(text: String): Closes {
        val k = text.lastIndexOf("CLOSES")
        val verdict = if (k < 0) null else VERDICT.find(text.substring(k).head(160))?.let { Verdict.valueOf(it.groupValues[1]) }
        val head = text.head(400)
        val done = DONE.containsMatchIn(head) ||
            // some units head their report "## DONE": that counts only beside an explicit CLOSES? YES
            (verdict == Verdict.YES && DONE_HEADING.containsMatchIn(head)) ||
            // some end a finished report with neither DONE nor a CLOSES line: their own "GATE OK" counts (the gate is run again before any tick)
            (verdict == null && text.startsWith("## NEXT") && GATE_CLAIM.containsMatchIn(text))
        return Closes(verdict, done)
    }
}

/** the lifted sources under src/client/features/render/native */
object NativeSources {
    private val root get() = File(Cfg.REPO, "src/client/features/render/native")
    private fun entries(): Sequence<File> = root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }.filter { it != root && !it.name.startsWith(".") }

    /** the state a gate verdict was measured on: modification times (seconds) of the report and of every source named after the function */
    fun stamp(report: File, rva: String): String {
        val named = entries().filter { it.name.contains(rva, ignoreCase = true) }.sortedBy { it.relativeTo(root).path }.toList()
        return (listOf(report) + named).joinToString("|") { (it.lastModified() / 1000).toString() }
    }
    private fun lines(f: File): List<String>? = runCatching { TextFile.read(f, CodingErrorAction.IGNORE) }.getOrNull()?.let { t -> if (t.isEmpty()) emptyList() else t.removeSuffix("\n").split("\n") }
    /** sources whose header carries the chunk marker of this range, with their line count */
    private fun marked(r: ByteRange): Sequence<Pair<File, Int>> {
        val marker = "// CHUNK ${r.start}..${r.end}"
        return entries().filter { it.isFile && it.name.endsWith(".cpp", ignoreCase = true) }.mapNotNull { f ->
            lines(f)?.takeIf { l -> l.take(6).any { it.trim() == marker } }?.let { f to it.size }
        }
    }
    /** a chunk source that is mostly a list of call quotes passes liftcheck --range: require at least 0.05 source lines per byte of range. Empty when it passes. */
    fun densityFail(r: ByteRange): String {
        val (f, count) = marked(r).firstOrNull() ?: return ""
        val size = hex(r.end) - hex(r.start)
        if (count >= 0.05 * size) return ""
        return "chunk source ${f.name} has only $count lines for $size bytes of code: it is a call-quote list, not a translated body (need >= ${(0.05 * size).toLong()} lines: every instruction translated)"
    }
    /** move a density-failed chunk source to docs/progress/stubs/ (a unit that sees it just calls it done); the new path, or empty */
    fun stubAway(r: ByteRange): String {
        val (f, _) = marked(r).firstOrNull() ?: return ""
        val rel = "docs/progress/stubs/" + f.name + "." + LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"))
        val dst = File(Cfg.REPO, rel); dst.parentFile.mkdirs(); Files.move(f.toPath(), dst.toPath())
        return rel
    }
}

/** a .plan item is valid when its chunk table covers [start, end) contiguously with every chunk at most 0x1800 bytes */
object ChunkPlan {
    private val SPACE = Regex("\\s+")
    fun ok(checklist: String, item: ItemId.Plan): Boolean = try {
        val range = Checklist.rangeIn(checklist, item.raw, "split")
        val rows = TextFile.read(File(Cfg.REPO, "docs/data/native_chunks/${item.rva}.tsv")).split("\n")
            .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("0xSTART") }
            .map { l -> val (a, b) = l.trim().split(SPACE).let { it[0] to it[1] }; hex(a) to hex(b) }
        range != null && rows.isNotEmpty() && rows.first().first == hex(range.start) && rows.last().second == hex(range.end) &&
            rows.zipWithNext().all { (a, b) -> a.second == b.first } && rows.all { (a, b) -> b - a <= 0x1800 }
    } catch (_: Exception) { false }
}

sealed interface TickOutcome {
    data class Ticked(val id: String, val expand: Boolean = false) : TickOutcome
    /** the unit says finished, the machine check disagrees */
    data class Failed(val id: String, val why: String) : TickOutcome
    /** finished, but nothing a program can verify */
    data class NeedsLook(val id: String) : TickOutcome
    data object Skipped : TickOutcome
}

data class TickReport(val at: Long, val ticked: List<String>, val failed: List<String>, val review: List<String>, val lines: List<String>) {
    val text get() = lines.joinToString("\n")
}

/** Ticking: a finished unit's item is flipped to [x] only after the program check for its kind passes here (the machine check is the review).
 *  Replaces tools/overnight_check.py; the python script now only asks for a pass and prints the report. */
object Ticker {
    private val itemLocks = ConcurrentHashMap<String, Mutex>()
    private val passLock = Mutex()
    /** ticked since the last report anyone asked for, so ticks the daemon made on its own are still reported once */
    private val unreported = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile var last: TickReport? = null; private set
    val running get() = passLock.isLocked

    /** one decision at a time per item (a pass, a finished unit and its finish handler all touch the same report) */
    suspend fun <T> locked(id: String, block: suspend () -> T): T = itemLocks.getOrPut(id) { Mutex() }.withLock { block() }

    private fun note(id: String, what: String) = "DONE ${LocalDate.now()} oc_U-E$id.md $what"
    private fun writeHint(id: String, text: String, append: Boolean) {
        val f = File(Cfg.PROG, "hints/$id.txt"); if (append) TextFile.append(f, text) else TextFile.write(f, text)
    }

    /** the gate for one finished report, cached per report and source state; a new failure writes the compiler output as a hint and releases the unit for one retry */
    private suspend fun gate(item: ItemId, rva: String, arg: String, report: File): Pair<Boolean, String> {
        val key = withContext(Dispatchers.IO) { NativeSources.stamp(report, rva) }
        TickCache.get(item.raw)?.takeIf { it.key == key }?.let { return it.ok to it.line }
        val (line, ok) = when (val r = Gate.run(arg).result) {
            is GateResult.Crashed -> return false to r.detail
            is GateResult.Passed -> r.line to true
            is GateResult.Failed -> r.line to false
        }
        TickCache.put(item.raw, CachedGate(key, ok, line.head(300)))
        if (!ok) {
            val suffix = (item as? ItemId.Chunk)?.suffix ?: ""
            val log = File(Cfg.PROG, "gate/0x" + hex(rva).toString(16).uppercase() + suffix + ".log")
            val errors = if (!log.exists()) emptyList() else TextFile.read(log, CodingErrorAction.IGNORE).split("\n").filter { " error " in it || "FAIL" in it }.map { it.trim() }.take(15)
            writeHint(item.raw, "Your unit closed but `python tools/ctx/gate.py $arg` fails, so it is not done. Fix the compile / check errors without changing behaviour, rerun until GATE OK, then CLOSES? YES. Errors:\n$line\n${errors.joinToString("\n")}\n", append = false)
            Checklist.update("gate failed; auto-hinted", listOf(item.unit))
        }
        return ok to line
    }

    private suspend fun lift(item: ItemId.Lift, report: File): TickOutcome {
        val (ok, why) = gate(item, item.rva, item.gateArg, report)
        return if (ok && Checklist.tick(item, note(item.raw, "gate OK"))) TickOutcome.Ticked(item.raw) else TickOutcome.Failed(item.raw, why.head(200))
    }

    private suspend fun chunk(item: ItemId.Chunk, report: File): TickOutcome {
        val range = Checklist.rangeIn(Checklist.text(), item.raw, "range")
        val coverage = range?.let { withContext(Dispatchers.IO) { exec(listOf("python", "tools/sigs/liftcheck.py", "--range", item.rva, it.start, it.end), Cfg.GATE_TIMEOUT_MS) } }
        if (coverage != null && coverage.code == null) return TickOutcome.Failed(item.raw, "liftcheck did not finish")
        val covered = coverage?.code == 0
        var density = if (covered) withContext(Dispatchers.IO) { NativeSources.densityFail(range!!) } else ""
        if (covered && density.isEmpty()) {
            val (ok, why) = gate(item, item.rva, item.gateArg, report)
            if (!ok) return TickOutcome.Failed(item.raw, why.head(200))
            if (Checklist.tick(item, note(item.raw, "gate OK"))) return TickOutcome.Ticked(item.raw)
        }
        if (density.isNotEmpty()) {
            val moved = withContext(Dispatchers.IO) { NativeSources.stubAway(range!!) }
            if (moved.isNotEmpty()) density += " | the stub source was moved to $moved: write the whole chunk body again from scratch (header, // CHUNK marker, translated code in ~60-line appended pieces, call quotes in #if 0)"
        }
        val why = density.ifEmpty { (coverage?.let { c -> c.out.trimEnd('\n').split("\n").take(3).joinToString(" | ") { it.trim() } } ?: "no range").head(400) }
        if (range != null) {
            writeHint(item.raw, "Your chunk closed YES but `python tools/sigs/liftcheck.py --range ${item.rva} ${range.start} ${range.end} --explain` fails: $why . Fix exactly that: the chunk source needs the marker line '// CHUNK ${range.start}..${range.end}', every call as a PLAIN line '0xRVA  call ...' (two spaces, copied from the --explain output) inside an '#if 0 ... #endif' block, every instruction inside a cited '// 0xA..0xB' range. Rerun until LIFTCHECK OK, then CLOSES? YES.", append = true)
            Checklist.update("chunk check failed; auto-hinted", listOf(item.unit))
        }
        return TickOutcome.Failed(item.raw, why.head(200))
    }

    private suspend fun plan(item: ItemId.Plan): TickOutcome {
        if (!ChunkPlan.ok(Checklist.text(), item)) return TickOutcome.NeedsLook(item.raw)
        return if (Checklist.tick(item, note(item.raw, "chunk plan validated"))) TickOutcome.Ticked(item.raw, expand = true) else TickOutcome.Skipped
    }

    private suspend fun decide(id: String): TickOutcome = locked(id) {
        if (id !in Checklist.openIds()) return@locked TickOutcome.Skipped
        val report = UnitReport.file(id)
        if (!report.exists()) return@locked TickOutcome.Skipped
        val claim = UnitReport.closes(TextFile.read(report, CodingErrorAction.IGNORE))
        if (!claim.done || claim.verdict == Verdict.NO) return@locked TickOutcome.Skipped      // a missing CLOSES line is judged by the check alone; an explicit NO is never ticked
        when (val item = ItemId.parse(id)) {
            is ItemId.Lift -> lift(item, report)
            is ItemId.Chunk -> chunk(item, report)
            is ItemId.Plan -> plan(item)
            is ItemId.Other -> TickOutcome.NeedsLook(id)
        }
    }

    /** new chunk items from validated plans */
    private suspend fun expand() = Checklist.exclusive { withContext(Dispatchers.IO) { py("tools/native_checklist_gen.py", "--expand") } }

    /** check one item, right after its unit finished */
    suspend fun one(id: String): TickOutcome {
        val o = decide(id)
        if (o is TickOutcome.Ticked) { unreported.add(o.id); Log.say("TICKED", o.id); if (o.expand) expand() }
        if (o is TickOutcome.Failed) Log.note("TICK-FAIL", "U-E$id", o.why)
        return o
    }

    /** check every finished report of an open item. `asked`: someone wants the full status report (the old overnight_check output) and the daemon nudged if slots are empty. */
    suspend fun pass(asked: Boolean): TickReport = passLock.withLock {
        val lines = ArrayList<String>()
        val busy = Runner.live().filter { it.running }.map { it.name } + Ext.workers.values.map { it.name }
        if (asked) lines.add("running ${busy.size}/${Cfg.MAXRUN}: ${busy.joinToString(" ")}")
        val open = Checklist.openIn(Checklist.text())
        val ticked = ArrayList<String>(); val failed = ArrayList<String>(); val review = ArrayList<String>(); var grow = false
        val reports = (Cfg.PROG.listFiles { f -> f.name.startsWith("oc_U-E") && f.name.endsWith(".md") } ?: emptyArray()).sortedBy { it.lastModified() }
        for (f in reports) {
            val id = f.name.removePrefix("oc_U-E").removeSuffix(".md")
            if (id !in open) continue
            try {
                when (val o = decide(id)) {
                    is TickOutcome.Ticked -> { ticked.add(o.id); grow = grow || o.expand }
                    is TickOutcome.Failed -> failed.add("${o.id}: ${o.why}")
                    is TickOutcome.NeedsLook -> review.add(o.id)
                    TickOutcome.Skipped -> {}
                }
            } catch (e: Exception) { if (e is CancellationException) throw e; Log.log("tick", id, "failed", e.toString().take(200)); failed.add("$id: daemon error ${e.toString().take(120)}") }
        }
        if (grow) expand()
        val earlier = if (asked) generateSequence { unreported.poll() }.toList() else { unreported.addAll(ticked); emptyList() }
        val all = earlier.filterNot { it in ticked } + ticked
        if (all.isNotEmpty()) lines.add("AUTO-TICKED ${all.size}: ${all.joinToString(" ")}")
        if (failed.isNotEmpty()) lines.add("LIFTCHECK FAIL (unit said YES; needs a hint): " + failed.joinToString(" || "))
        if (review.isNotEmpty()) lines.add("NEED LOOK (CLOSES YES, not auto-tickable): " + review.joinToString(" "))
        if (asked) {
            needsHint()?.let { lines.add(it) }
            lines.add(Checklist.update(""))
        }
        if (asked || ticked.isNotEmpty()) mirrorSync()?.let { lines.add(it) }
        if (asked) buildLine()?.let { lines.add(it) }
        lines.addAll(cleanGhosts())
        if (asked && busy.size < Cfg.MAXRUN) {
            Runner.resetCounters(); Runner.reconcile(); Sched.pump()
            lines.add("kicked daemon (only ${busy.size} running)")
        }
        TickReport(System.currentTimeMillis(), ticked, failed, review, lines).also { last = it; if (!asked && lines.isNotEmpty()) Log.say("TICK pass:", lines.joinToString(" ; ").take(600)) }
    }

    fun needsHint(): String? {
        val digest = runCatching { TextFile.read(File(Cfg.PROG, "DIGEST.md")) }.getOrNull() ?: return null
        val m = Regex("## NEEDS HINT \\((\\d+)\\)[^\\n]*\\n([\\s\\S]*?)\\n\\n").find(digest) ?: return null
        return if (m.groupValues[1] == "0") null else "NEEDS HINT: " + m.groupValues[2].replace("\n", " ").head(600)
    }
    /** the shared repository shows the units' progress: relink any hardlink an atomic save broke */
    private suspend fun mirrorSync(): String? = withContext(Dispatchers.IO) {
        val p = exec(listOf("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "tools/mirror_sync.ps1", "-Fix"), 300_000)
        if (p.code == 0) null else "MIRROR SYNC FAILED: " + p.err.ifEmpty { p.out }.trim().head(200)
    }
    fun buildLine(): String? {
        val f = File(Cfg.PROG, "build_native.log"); if (!f.exists()) return null
        val t = TextFile.read(f, CodingErrorAction.IGNORE)
        val ok = "EXIT 0" in t && "error" !in t.lowercase().substringBefore("exit").takeLast(3000)
        return "build: " + if (ok) "OK" else "FAILED: " + (Regex("(?d).*error.*").find(t)?.value ?: "?").head(200)
    }
    /** a generating unit whose item is already ticked, or a second one for the same item, burns tokens and a slot */
    private suspend fun cleanGhosts(): List<String> {
        val open = Checklist.openIds()
        if (open.isEmpty()) return emptyList()                          // unreadable checklist: judge nothing
        val out = ArrayList<String>(); val seen = HashSet<String>()
        for (u in Runner.live().filter { it.running && it.name.startsWith("U-E") }) {
            val ticked = u.name.removePrefix("U-E") !in open
            if (ticked || u.name in seen) {
                val why = if (ticked) "ticked" else "duplicate session"
                Runner.retire(u, "ghost: $why"); out.add("GHOST cleaned: ${u.name} ($why)")
            }
            seen.add(u.name)
        }
        for (w in Ext.workers.values.filter { it.name.removePrefix("U-E") !in open }) { Ext.nudge(w.name, "!drop"); out.add("GHOST cleaned: ${w.name} (ticked)") }
        return out
    }
}
