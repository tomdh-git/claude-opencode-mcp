package ocd

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.nio.file.*

/** L3 scheduler / policy: which item next, how many run, when the queue is topped up. Wakes on bus events, never on file polling.
 *  The item-selection POLICY (tiers, retry backoff, needs-hint parking, review gate) stays in tools/nextitems.py + tools/mkeasy.py on purpose: they are the shared source of truth
 *  with the orchestrator's other tools; this layer only calls them. Everything stateful (queue, uniqueness, pop) is in the Store. */
object Sched {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** nothing is scheduled until the daemon has adopted the units that are already running (a pump before adoption started every queued entry a second time) */
    @Volatile var ready = false
    private val pumpLock = Mutex(); private val refillLock = Mutex()
    @Volatile private var pumpAgain = false; @Volatile private var refillAgain = false

    private fun archiveLater(id: String) { scope.launch { runCatching { OpenCode.act("archive $id") { OpenCode.setArchived(id, true) } } } }

    /** move queue heads into free slots */
    suspend fun pump() {
        if (Cfg.SHADOW || !ready) return
        if (!pumpLock.tryLock()) { pumpAgain = true; return }
        try {
            while (true) {
                val live = Runner.live(); val zenLive = live.count { it.name in Cfg.zenNames }
                val base = !Pool.paused && live.size - zenLive < Cfg.MAXRUN
                val zen = !Cfg.zenOnly && Cfg.zenOn && !Pool.zenPaused && zenLive < Cfg.ZEN_THREADS
                if (!base && !zen) break
                val e = Store.pop() ?: break
                when {
                    // the same SESSION is already a live unit (adopted from another controller): never start it twice (that re-prompts it and archives its running output file)
                    Runner.units.containsKey(e.id) -> { Log.log("queue entry dropped, session already a live unit:", e.name); continue }
                    e.name !in Repo.openItems() -> { Log.log("queue entry dropped, checklist item already ticked:", e.name); archiveLater(e.id); continue }
                    e.name in Ext.names() -> { Log.log("queue entry dropped, an external worker has the item:", e.name); archiveLater(e.id); continue }
                    Runner.live().any { it.name == e.name && it.id != e.id } -> { Log.log("queue entry dropped, unit already running:", e.name); archiveLater(e.id); continue }
                }
                if (!Cfg.zenOnly) {                                      // Kilo slots fill first; the extra slots run on Zen
                    Cfg.setZen(e.name, !base)
                    OpenCode.act("switchModel ${e.id}") { OpenCode.switchModel(e.id, Cfg.modelFor(e.name)) }; Log.note("ARM", e.name, Cfg.armOf(e.name) + " " + Cfg.modelFor(e.name).id)
                }
                Runner.start(e)
                Log.say("STARTED ${e.name} from queue (${Store.queue().size} left)"); Bus.emit(BusEvent.QueueChanged)
            }
        } catch (e: Exception) { if (e is CancellationException) throw e; Log.log("pump error", e.toString().take(120)) }
        finally { pumpLock.unlock(); if (pumpAgain) { pumpAgain = false; scope.launch { pump() } } }
    }
    fun drop(name: String) { for (r in Store.dropName(name)) { Log.note("QUEUE", r.name, "dropped"); Bus.emit(BusEvent.QueueChanged); archiveLater(r.id) } }

    /** move every live and queued unit session to the model its name maps to now (used when the daemon leaves Zen) */
    suspend fun remodel() {
        val all = Runner.live().map { it.id to it.name } + Store.queue().map { it.id to it.name }
        for ((id, name) in all) runCatching { OpenCode.act("switchModel $id") { OpenCode.switchModel(id, Cfg.modelFor(name)) }; Log.note("ARM", name, "remodel -> " + Cfg.modelFor(name).id) }
            .onFailure { Log.log(name, "remodel failed", it.toString().take(100)) }
    }

    /** every Zen key is used up: running Zen units finish on Kilo (no new one starts until the Kilo count is under MAXRUN again) */
    suspend fun zenStopped() {
        for (u in Runner.live().filter { it.name in Cfg.zenNames }) {
            Cfg.setZen(u.name, false)
            runCatching { OpenCode.act("switchModel ${u.id}") { OpenCode.switchModel(u.id, Cfg.modelFor(u.name)) }; Log.note("ARM", u.name, "Zen stopped -> " + Cfg.modelFor(u.name).id) }
                .onFailure { Log.log(u.name, "remodel failed", it.toString().take(100)) }
        }
        Bus.emit(BusEvent.KeysRecovered)
    }

    /** keep TOPUP pre-created units queued */
    suspend fun refill() {
        if (Cfg.SHADOW || !ready) return
        if (!refillLock.tryLock()) { refillAgain = true; return }
        try {
            val open = Repo.openItems()
            val pending = Store.queue().filter { it.name in open }.map { it.name }.toMutableSet()
            val need = Cfg.TOPUP - pending.size; if (need <= 0) return
            val live = mutableSetOf<String>()
            try { for (x in OpenCode.sessions()) if (!x.archived && (x.outcome == "running" || x.generating || (x.outcome == null && System.currentTimeMillis() - x.updated < 600_000))) live.add(x.title) }
            catch (e: Exception) { Log.log("session list failed, not refilling", e.toString().take(100)); return }
            Runner.live().forEach { live.add(it.name) }
            val ids = withContext(Dispatchers.IO) { py("tools/nextitems.py", (need + 8).toString()).first }.lines().map { it.trim() }.filter { it.isNotEmpty() }
            var made = 0
            for (id in ids) {
                val name = "U-E$id"; if (made >= need) break
                if (name in pending || name in live || !reserving.add(name)) continue
                try {
                if (name in Ext.names()) continue
                val promptFile = buildPrompt(id) ?: continue
                val sid = OpenCode.create(name, Cfg.modelFor(name)); Store.journal("ARM", name, Cfg.armOf(name) + " " + Cfg.modelFor(name).id + "/" + Cfg.modelFor(name).variant)
                if (Store.enqueue(sid, name, File(Cfg.PROG, "oc_$name.md").path, promptFile.path)) { pending.add(name); made++; Log.say(java.time.Instant.now().toString(), "queued", name, sid); Bus.emit(BusEvent.QueueChanged) }
                else archiveLater(sid)   // the store refused a duplicate: never keep the orphan session
                } finally { reserving.remove(name) }
            }
        } catch (e: Exception) { if (e is CancellationException) throw e; Log.log("refill error", e.toString().take(200)) }
        finally { refillLock.unlock(); if (refillAgain) { refillAgain = false; scope.launch { refill() } } else scope.launch { pump() } }
    }

    private suspend fun buildPrompt(id: String): File? {
        val promptFile = File(Cfg.PROG, "_p_U-E$id.txt"); withContext(Dispatchers.IO) {
            py("tools/mkeasy.py", id)
            // single (whole-function) items get a static pack computed by programs; the unit reads it first (tools/ctx/pack.py)
            if (SINGLE_ID.matches(id) && promptFile.exists()) {
                val rva = id.substringAfter('.')
                py("tools/ctx/pack.py", "build", "0x$rva")
                // one self-contained prompt (pack + data + scaffold inlined); when it is rewritten the old "read the pack" line below is not needed
                val rewritten = py("tools/ctx/mkprompt.py", id).first.contains("prompt rewritten")
                if (!rewritten && File(Cfg.REPO, "docs/progress/pack/$rva.md").exists()) promptFile.appendText(System.lineSeparator() + "PACK: docs/progress/pack/$rva.md was computed by programs from the exe (listing, callers, callee status, strings, field accesses, closest finished lift). Read it FIRST and do not recompute what it states; think only about its [open] decisions. Finish with python tools/ctx/gate.py 0x$rva (one line) before writing CLOSES? YES. Keep reply text to 2 short lines between tool calls (no analysis in text); a small function must take under 12 turns. See the Speed rules in docs/OPENCODE_BRIEF.md." + System.lineSeparator())
            }
        }
        if (!promptFile.exists()) { Log.log("no prompt for", id); return null }
        return promptFile
    }
    private val SINGLE_ID = Regex("^X[0-9][.][0-9a-f]+$")

    /** names whose prompt is being built right now, by the queue refill or for an external worker, so an item is never handed out twice */
    private val reserving = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** hand the next free whole-function item to an external worker; `take` registers it. Returns the unit name. */
    suspend fun claim(take: (String) -> Unit): String? {
        // plan and chunk items come first and fill a short list; the whole-function ones an external worker takes are further down
        val ids = withContext(Dispatchers.IO) { py("tools/nextitems.py", "400").first }.lines().map { it.trim() }.filter { SINGLE_ID.matches(it) }
            // ChatGPT and Antigravity take the largest functions first; Kilo and Zen work from the smallest up, so they meet in the middle and the limited quota is not spent on small ones
            .sortedByDescending { Checklist.sizeOf(it) ?: 0L }
        for (id in ids) {
            val name = "U-E$id"
            if (!SINGLE_ID.matches(id) || !reserving.add(name)) continue
            try {
                val taken = Store.queue().any { it.name == name } || Runner.live().any { it.name == name } || name in Ext.names()
                if (!taken && buildPrompt(id) != null) { take(name); return name }
            } finally { reserving.remove(name) }
        }
        return null
    }

    fun onBus(e: BusEvent) {
        when (e) {
            is BusEvent.UnitFinished -> scope.launch {
                // programs decide close / retry / resolve from the gate (Finisher), then tick the item if its check passes (Ticker); slots are refilled between the two
                val id = e.name.removePrefix("U-E")
                if (!Cfg.SHADOW && SINGLE_ID.matches(id)) runCatching { Log.log("finish", id, Finisher.run(id).line.take(160)) }.onFailure { Log.log("finish failed", id, it.toString().take(160)) }
                pump(); refill()
                if (!Cfg.SHADOW && Cfg.AUTO_TICK && e.name.startsWith("U-E")) runCatching { Ticker.one(id) }.onFailure { Log.log("tick failed", id, it.toString().take(160)) }
            }
            is BusEvent.UnitStarted -> scope.launch { refill() }      // NOT QueueChanged: refill/pump emit that one (mirrors listen to it); listening to it looped forever
            BusEvent.ReviewRecorded -> scope.launch { refill() }
            BusEvent.KeysRecovered, is BusEvent.KeyRotated -> scope.launch { pump() }
            else -> {}
        }
    }
    /** the orchestrator's reviews (checklist_status.py / triage.py append to reviewed.txt) make items eligible again */
    fun watchReviews() {
        scope.launch(Dispatchers.IO) {
            try {
                val ws = FileSystems.getDefault().newWatchService()
                Cfg.PROG.toPath().register(ws, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_CREATE)
                File(Cfg.PROG, "hints").takeIf { it.isDirectory }?.toPath()?.register(ws, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_CREATE)
                while (true) { val k = ws.take(); for (ev in k.pollEvents()) { val n = ev.context().toString(); if (n == "reviewed.txt" || n == "needs_hint.txt" || n.endsWith(".txt") && k.watchable().toString().endsWith("hints")) Bus.emit(BusEvent.ReviewRecorded) }; k.reset() }
            } catch (e: Exception) { Log.log("watchReviews failed", e.toString().take(100)) }
        }
    }
    /** finished outputs nobody triaged would block their item as "awaiting review" and starve the slots: triage them (zero model; verify-kind ones stay for the orchestrator) */
    fun sweepTriage() { if (!Cfg.SHADOW) scope.launch(Dispatchers.IO) { py("tools/triage.py", "--sweep"); Bus.emit(BusEvent.ReviewRecorded) } }
}
