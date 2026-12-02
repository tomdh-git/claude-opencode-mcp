package ocd

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap

/** External command-line workers beside the opencode units: ChatGPT through `codex exec`, Gemini through Antigravity's `agy -p`. Each uses the one account that tool is signed into.
 *  Same items, prompts, report files and gate as opencode units. One worker = one item; every process run is one "turn", and a turn that ends early (error, tool denial, gate failure) is
 *  continued in the same conversation. The worker count per provider tunes itself: it grows while items succeed and memory is free, halves on a rate limit, and drops to zero ("out")
 *  when the quota is used up, until the reset time (or the next probe). Settings: providers.json in the daemon folder, reread when it changes. */
object Ext {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tickLock = Mutex()

    class Spec(val enabled: Boolean, val start: Int, val max: Int, val effort: String, val retryEffort: String, val model: String?, val timeoutMin: Long, val extraArgs: List<String>, val prefer: List<String>,
                /** the command that switches the tool to another stored account when this one's quota is gone (Antigravity: `agy-auth rotate`); empty = no rotation */
                val rotate: List<String>)

    class State {
        @Volatile var target = 0; @Volatile var outUntil = 0L; @Volatile var outWhy = ""; @Volatile var done = 0; @Volatile var failed = 0
        @Volatile var wins = 0; @Volatile var limitStreak = 0; @Volatile var failStreak = 0; @Volatile var usedPct: Double? = null; @Volatile var resetAt: Long? = null
        @Volatile var tokens = 0L; @Volatile var model: String? = null
    }

    class Worker(val name: String, val provider: String) {
        @Volatile var conv: String? = null; @Volatile var proc: Process? = null; @Volatile var turn = 0; @Volatile var noProg = 0
        @Volatile var effort = ""; @Volatile var model: String? = null; @Volatile var started = System.currentTimeMillis(); @Volatile var lastOut = System.currentTimeMillis()
        /** the last time the tool produced real work (any output line that is not an error/reconnect line); a reconnect loop moves lastOut but not this */
        @Volatile var lastGood = System.currentTimeMillis()
        @Volatile var note = "starting"; @Volatile var doing = "starting"; @Volatile var onFile = ""
        @Volatile var tokens = 0L; @Volatile var dropped = false; @Volatile var extra = ""
        val file get() = File(Cfg.PROG, "oc_$name.md")
        val prompt get() = File(Cfg.PROG, "_p_$name.txt")
        val rva get() = name.removePrefix("U-E").substringAfter('.')
    }

    /** what one turn produced */
    class Turn { var ok = false; var error = ""; var code = -1 }

    abstract class Cli(val id: String, val title: String) {
        abstract fun binary(): File?
        /** command line and the text to feed on stdin */
        abstract fun command(bin: File, w: Worker, s: Spec, message: String): Pair<List<String>, String>
        abstract fun parse(o: JsonObject, w: Worker, t: Turn)
        open fun usage(w: Worker): Pair<Double, Long>? = null
        open fun model(bin: File, s: Spec, effort: String): String? = s.model
    }

    private object Codex : Cli("codex", "ChatGPT (Codex)") {
        override fun binary(): File? = File(System.getenv("LOCALAPPDATA") ?: "", "OpenAI/Codex/bin").listFiles()?.map { File(it, "codex.exe") }?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
        override fun command(bin: File, w: Worker, s: Spec, message: String): Pair<List<String>, String> {
            val c = mutableListOf(bin.path, "exec", "--json", "-C", Cfg.REPO.path, "-s", "workspace-write", "-c", "model_reasoning_effort=${w.effort}")
            w.model?.let { c += listOf("-m", it) }; c += s.extraArgs
            w.conv?.let { c += listOf("resume", it) }; c += "-"
            return c to message
        }
        override fun parse(o: JsonObject, w: Worker, t: Turn) {
            when (o.str("type")) {
                "thread.started" -> o.str("thread_id")?.let { w.conv = it }
                "turn.completed" -> { t.ok = true; o.sub("usage")?.let { w.tokens += (it.long("input_tokens") ?: 0) + (it.long("output_tokens") ?: 0) - (it.long("cached_input_tokens") ?: 0) } }
                "turn.failed" -> { t.ok = false; t.error = o.sub("error")?.str("message") ?: o.toString() }
                "error" -> if (t.error.isEmpty()) t.error = o.str("message") ?: o.toString()
                "item.started", "item.completed" -> o.sub("item")?.let { i ->
                    w.note = (i.str("type") ?: "") + " " + (i.str("command") ?: i.str("text") ?: "").replace('\n', ' ').take(120)
                    val done = o.str("type") == "item.completed"
                    when (i.str("type")) {
                        "command_execution" -> { val c = i.str("command") ?: ""; w.doing = if (done) "thinking" else Doing.verb(c); Doing.file(c).let { if (it.isNotEmpty()) w.onFile = it } }
                        "file_change" -> { w.doing = if (done) "thinking" else "editing"; (i.arr("changes")?.lastOrNull() as? JsonObject)?.str("path")?.let { w.onFile = Doing.base(it) } }
                        "reasoning" -> w.doing = "thinking"
                        "agent_message" -> w.doing = "replying"
                    }
                }
            }
        }
        /** true when some enabled account of the codex-multi-auth pool has room (refreshed live), false when all are used up, null when the tool does not answer */
        fun room(): Boolean? {
            val cmd = File(System.getenv("APPDATA") ?: "", "npm/codex-multi-auth.cmd").path
            val r = exec(listOf("cmd", "/c", cmd, "limits", "--json", "--refresh"), 90_000)
            val json = r.out.substring(r.out.indexOf('{').takeIf { it >= 0 } ?: return null)
            val used = runCatching { JSON.parseToJsonElement(json).jsonObject.arr("accounts")?.map { it.jsonObject }?.filter { (it["enabled"] as? JsonPrimitive)?.booleanOrNull != false }
                ?.mapNotNull { it.sub("quota")?.sub("primary")?.let { p -> (p["usedPercent"] as? JsonPrimitive)?.doubleOrNull } } }.getOrNull() ?: return null
            return if (used.isEmpty()) null else used.min() < 97.0
        }
        /** the plan's usage window, from the session file codex itself writes */
        override fun usage(w: Worker): Pair<Double, Long>? {
            val id = w.conv ?: return null
            val f = File(Cfg.HOME, ".codex/sessions").walkBottomUp().firstOrNull { it.isFile && it.name.endsWith("$id.jsonl") } ?: return null
            val line = f.useLines { ls -> ls.lastOrNull { "\"rate_limits\":{" in it } } ?: return null
            return Regex("\"used_percent\":([0-9.]+),\"window_minutes\":\\d+,\"resets_at\":(\\d+)").findAll(line).map { it.groupValues[1].toDouble() to it.groupValues[2].toLong() * 1000 }.maxByOrNull { it.first }
        }
    }

    private object Agy : Cli("agy", "Antigravity (Gemini)") {
        @Volatile private var slugs: List<String> = emptyList(); @Volatile private var listedAt = 0L
        override fun binary(): File? = File(System.getenv("LOCALAPPDATA") ?: "", "agy/bin").let { d -> listOf("agy.exe", "agy.cmd").map { File(d, it) }.firstOrNull { it.isFile } }
        /** newest Gemini the list offers, by the configured family preference (first family with a match wins, highest version inside it), at the wanted effort */
        override fun model(bin: File, s: Spec, effort: String): String? {
            if (s.model != null) return s.model
            if (System.currentTimeMillis() - listedAt > 3_600_000) {
                listedAt = System.currentTimeMillis()
                slugs = runCatching { val p = ProcessBuilder(bin.path, "models").directory(Cfg.REPO).redirectErrorStream(true).also { it.environment()["AGY_CLI_DISABLE_AUTO_UPDATE"] = "true" }.start(); p.outputStream.close()
                    val out = p.inputStream.readBytes().toString(Charsets.UTF_8); p.waitFor(); out.lines().mapNotNull { Regex("^\\s*(gemini-[a-z0-9.\\-]+)").find(it)?.groupValues?.get(1) } }.getOrDefault(emptyList())
                if (slugs.isEmpty()) listedAt = 0
            }
            val version = Regex("gemini-(\\d+(?:\\.\\d+)?)")
            for (family in s.prefer) {
                val hit = slugs.filter { family in it }.groupBy { version.find(it)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }.maxByOrNull { it.key }?.value ?: continue
                return hit.find { it.endsWith("-$effort") } ?: hit.find { it.endsWith("-medium") } ?: hit.first()
            }
            return null
        }
        override fun usage(w: Worker): Pair<Double, Long>? = quota()

        /** the weekly quota as (percent used, reset time in ms): `agy -p /usage` is answered by the CLI itself, with no model request. One log file is overwritten each time, instead of a new one per call. */
        fun quota(): Pair<Double, Long>? {
            val bin = binary() ?: return null
            val log = File(System.getProperty("java.io.tmpdir"), "agy-usage-daemon.log").path
            val r = exec(listOf(bin.path, "--log-file", log, "-p", "/usage", "--output-format", "json"), 45_000)
            val json = r.out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("{") } ?: return null
            val buckets = runCatching { JSON.parseToJsonElement(json).jsonObject.sub("command")?.sub("data")?.arr("groups")?.flatMap { g -> g.jsonObject.arr("buckets") ?: JsonArray(emptyList()) } }.getOrNull() ?: return null
            val tightest = buckets.mapNotNull { b -> (b.jsonObject["remaining_fraction"] as? JsonPrimitive)?.doubleOrNull?.let { it to b.jsonObject.str("reset_time") } }.minByOrNull { it.first } ?: return null
            val reset = tightest.second?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
            return (1.0 - tightest.first) * 100.0 to reset
        }

        override fun command(bin: File, w: Worker, s: Spec, message: String): Pair<List<String>, String> {
            val c = mutableListOf(bin.path, "-p", message, "--output-format", "stream-json", "--print-timeout", "${s.timeoutMin}m")
            w.model?.let { c += listOf("--model", it) }; w.conv?.let { c += listOf("--conversation", it) }; c += s.extraArgs
            return c to ""
        }
        override fun parse(o: JsonObject, w: Worker, t: Turn) {
            find(o, "conversation_id")?.let { w.conv = it }
            val r = o.sub("result") ?: o.takeIf { it["status"] != null && it["conversation_id"] != null }
            if (r != null && r["status"] != null) {
                val st = r.str("status") ?: ""; t.ok = st == "SUCCESS"; if (!t.ok) t.error = (r.str("error") ?: "") + " [$st]"
                r.sub("usage")?.long("total_tokens")?.let { w.tokens += it }
            } else {
                w.note = (o.str("type") ?: o.str("event") ?: "") + " " + o.toString().take(120)
                val input = holder(o)
                if (input != null) { val (what, file) = Doing.describe(input); w.doing = what; if (file.isNotEmpty()) w.onFile = file } else w.doing = "thinking"
            }
        }
        /** the nested object that looks like a tool input */
        private fun holder(e: JsonElement): JsonObject? = when (e) {
            is JsonObject -> if (e.str("command") != null || e.str("path") != null || e.str("file_path") != null) e else e.values.firstNotNullOfOrNull { holder(it) }
            is JsonArray -> e.firstNotNullOfOrNull { holder(it) }
            else -> null
        }
        private fun find(e: JsonElement, key: String): String? = when (e) {
            is JsonObject -> e.str(key) ?: e.values.firstNotNullOfOrNull { find(it, key) }
            is JsonArray -> e.firstNotNullOfOrNull { find(it, key) }
            else -> null
        }
    }

    private val clis = listOf<Cli>(Codex, Agy)
    private val states: Map<String, State> = clis.associate { it.id to State() }
    val workers = ConcurrentHashMap<String, Worker>()
    /** items reserved with their prompt built, waiting for a free slot: a finished worker is replaced at once */
    private val ready = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val filling = Mutex()
    fun names(): Set<String> = workers.keys.toSet() + ready

    private val configFile = File(Cfg.DIR, "providers.json")
    private val stateFile = File(Cfg.DIR, "ocd-ext-state.json")
    private val events = File(Cfg.PROG, "provider_events.txt")
    private val logDir = File(Cfg.PROG, "ext")
    @Volatile private var specs: Map<String, Spec> = emptyMap(); @Volatile private var specsAt = -1L
    @Volatile private var minFreeMb = 1200L; @Volatile private var maxCpuPct = 85L

    private val QUOTA = Regex("usage limit|quota|resource[_ ]?exhausted|rate[_ -]?limit|too many requests|\\b429\\b|capacity|hit your limit|limit reached", RegexOption.IGNORE_CASE)
    private val USED_UP = Regex("usage limit|quota (exceeded|exhausted|reached)|exhausted your|weekly|monthly|upgrade to|hit your limit", RegexOption.IGNORE_CASE)
    private val CONV_LOST = Regex("conversation.{0,60}(not found|does not exist|no such|unknown|invalid)", RegexOption.IGNORE_CASE)
    private val AUTH = Regex("authentication required|not logged in|\\b401\\b|please (sign|log) ?in", RegexOption.IGNORE_CASE)
    private val DENIED = Regex("soft.?den|permission.{0,40}den|requires approval|not permitted to run", RegexOption.IGNORE_CASE)
    private const val STALL_MS = 15 * 60_000L

    private fun defaults() = buildJsonObject {
        put("minFreeMb", 1200); put("maxCpuPct", 85)
        put("codex", buildJsonObject { put("enabled", true); put("start", 1); put("max", 3); put("effort", "medium"); put("retryEffort", "high"); put("model", JsonNull); put("timeoutMin", 45) })
        put("agy", buildJsonObject { put("enabled", true); put("start", 1); put("max", 4); put("effort", "medium"); put("retryEffort", "high"); put("model", JsonNull); put("timeoutMin", 45)
            put("prefer", buildJsonArray { add("hydrogen"); add("flash") }); put("extraArgs", buildJsonArray { }) })
    }

    @Synchronized private fun loadSpecs() {
        if (!configFile.exists()) configFile.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), defaults()))
        if (configFile.lastModified() == specsAt) return
        val root = runCatching { JSON.parseToJsonElement(configFile.readText()).jsonObject }.getOrElse { Log.log("providers.json unreadable", it.toString().take(80)); return }
        specsAt = configFile.lastModified(); minFreeMb = root.long("minFreeMb") ?: 1200; maxCpuPct = root.long("maxCpuPct") ?: 85
        specs = clis.associate { c ->
            val o = root.sub(c.id) ?: JsonObject(emptyMap())
            fun list(k: String) = o.arr(k)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
            c.id to Spec((o["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false, (o.long("start") ?: 1).toInt(), (o.long("max") ?: 1).toInt(), o.str("effort") ?: "medium", o.str("retryEffort") ?: "high",
                o.str("model"), o.long("timeoutMin") ?: 45, list("extraArgs"), list("prefer").ifEmpty { listOf("hydrogen", "flash") }, list("rotate"))
        }
    }

    /** operator switch (dashboard): enable/disable a provider or change its worker ceiling */
    @Synchronized fun configure(id: String, enabled: Boolean?, max: Int?): Boolean {
        if (states[id] == null) return false; loadSpecs()
        val root = JSON.parseToJsonElement(configFile.readText()).jsonObject.toMutableMap()
        val o = (root[id] as? JsonObject ?: JsonObject(emptyMap())).toMutableMap()
        enabled?.let { o["enabled"] = JsonPrimitive(it); if (it) states.getValue(id).apply { outUntil = 0; outWhy = ""; failStreak = 0; limitStreak = 0 } }
        max?.let { o["max"] = JsonPrimitive(it.coerceIn(0, 8)) }
        root[id] = JsonObject(o); configFile.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), JsonObject(root))); specsAt = -1; loadSpecs()
        scope.launch { tick() }; return true
    }

    private fun event(text: String) { Log.note("PROVIDER", "ext", text); runCatching { events.appendText(java.time.LocalDateTime.now().withNano(0).toString() + " " + text + "\n") } }
    private val machine get() = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private fun freeMb(): Long = machine.freeMemorySize / 1_048_576
    private fun cpuPct(): Int = (machine.cpuLoad * 100).toInt()

    @Synchronized private fun save() {
        runCatching { stateFile.writeText(buildJsonObject {
            put("providers", buildJsonObject { for ((id, s) in states) put(id, buildJsonObject { put("target", s.target); put("outUntil", s.outUntil); put("outWhy", s.outWhy); put("done", s.done); put("failed", s.failed); s.usedPct?.let { put("usedPct", it) }; s.resetAt?.let { put("resetAt", it) }; put("tokens", s.tokens) }) })
            put("workers", buildJsonArray { for (w in workers.values) add(buildJsonObject { put("name", w.name); put("provider", w.provider); w.conv?.let { put("conv", it) }; put("turn", w.turn); w.proc?.let { p -> put("pid", p.pid()); p.info().startInstant().ifPresent { put("pidStart", it.toEpochMilli()) } } }) })
        }.toString()) }
    }

    private fun kill(p: ProcessHandle) { p.descendants().forEach { it.destroyForcibly() }; p.destroyForcibly() }

    /** after a restart: kill the processes the previous daemon left behind and continue their conversations */
    fun restore() {
        loadSpecs(); logDir.mkdirs()
        val root = runCatching { JSON.parseToJsonElement(stateFile.readText()).jsonObject }.getOrNull() ?: return
        for ((id, s) in states) root.sub("providers")?.sub(id)?.let { o -> s.target = (o.long("target") ?: 0).toInt(); s.outUntil = o.long("outUntil") ?: 0; s.outWhy = o.str("outWhy") ?: ""; s.done = (o.long("done") ?: 0).toInt(); s.failed = (o.long("failed") ?: 0).toInt()
            s.usedPct = (o["usedPct"] as? JsonPrimitive)?.doubleOrNull; s.resetAt = o.long("resetAt"); s.tokens = o.long("tokens") ?: 0 }
        if (Cfg.SHADOW) return
        for (e in root.arr("workers") ?: JsonArray(emptyList())) {
            val o = e.jsonObject; val name = o.str("name") ?: continue; val provider = o.str("provider") ?: continue
            o.long("pid")?.let { pid -> ProcessHandle.of(pid).ifPresent { h -> if (h.info().startInstant().map { it.toEpochMilli() }.orElse(-1) == o.long("pidStart")) kill(h) } }
            val conv = o.str("conv") ?: continue
            if (name !in Repo.openItems() || states[provider] == null) continue
            val w = Worker(name, provider).also { it.conv = conv; it.turn = (o.long("turn") ?: 1).toInt() }
            workers[name] = w; launchWorker(w, "The orchestrator restarted while you were working. Re-read your progress file and continue this unit.")
        }
    }

    /** start workers up to each provider's tuned count */
    suspend fun tick() {
        if (Cfg.SHADOW || !Sched.ready) return
        tickLock.withLock { try {
            loadSpecs(); val now = System.currentTimeMillis()
            for (w in workers.values) w.proc?.let { p -> val last = maxOf(w.lastOut, Repo.mtime(w.file)); if (p.isAlive && now - last > STALL_MS) { Log.note("STALL", w.name, "${w.provider}: silent ${STALL_MS / 60_000} min, turn killed"); kill(p.toHandle()) } }
            for (cli in clis) {
                val spec = specs[cli.id] ?: continue; val s = states.getValue(cli.id)
                if (!spec.enabled || cli.binary() == null) continue
                if (s.outUntil > now) continue
                if (s.outWhy.isNotEmpty()) { s.outWhy = ""; s.target = 1; s.limitStreak = 0; s.failStreak = 0; event("${cli.title}: probing again with one worker") }
                if (s.target <= 0) s.target = spec.start
                if (s.limitStreak == 0 && s.failStreak < 3) s.target = maxOf(s.target, spec.start)      // `start` is the count a healthy provider runs; limits and failures go below it
                s.target = s.target.coerceIn(1, maxOf(1, spec.max))
                var have = workers.values.count { it.provider == cli.id }
                while (have < minOf(s.target, spec.max)) {
                    if (freeMb() < minFreeMb) { Log.log("ext: only ${freeMb()} MB free, not adding a ${cli.id} worker"); break }
                    if (have > 0 && cpuPct() > maxCpuPct) { Log.log("ext: processor at ${cpuPct()}%, not adding a ${cli.id} worker"); break }
                    val name = ready.peek() ?: break
                    if (name !in Repo.openItems()) { ready.poll(); continue }
                    val w = Worker(name, cli.id); workers[name] = w; ready.remove(name); Repo.archivePrevOutput(w.name, w.file); launchWorker(w, null); have++
                    delay(500)                                    // one start at a time: the memory reading above has to see the previous one
                }
            }
        } catch (e: Exception) { if (e is CancellationException) throw e; Log.log("ext tick error", e.toString().take(160)) } }
        fill()
    }

    /** how many prompts to keep ready: one per slot of the providers that can work now */
    private fun wanted(): Int = clis.sumOf { c -> val spec = specs[c.id]; if (spec == null || !spec.enabled || c.binary() == null || states.getValue(c.id).outUntil > System.currentTimeMillis()) 0 else spec.max }.coerceAtMost(4)

    private fun fill() {
        scope.launch {
            if (!filling.tryLock()) return@launch
            var added = false
            try {
                if (wanted() == 0) ready.clear()
                while (ready.size < wanted()) { Sched.claim { ready.add(it) } ?: break; added = true; scope.launch { tick() } }
            } catch (e: Exception) { if (e is CancellationException) throw e; Log.log("ext fill error", e.toString().take(160)) }
            finally { filling.unlock() }
            if (added) tick()
        }
    }

    private fun rules(w: Worker) = "\n\nRUN RULES: you run unattended from the repository root ${Cfg.REPO.path.replace('\\', '/')}. Never ask questions. Do not start subagents. Run no git commands, no ninja or build.bat. " +
        "Edit only the files this unit needs; never edit docs/RENDER_CHECKLIST.md or tick items. Your progress file is docs/progress/oc_${w.name}.md: create it first with '## NEXT' as its first line, and update it after each step. " +
        "Finish only when `python tools/ctx/gate.py 0x${w.rva}` prints GATE OK: then the line after '## NEXT' must be DONE, followed by a '## LIFTCHECK' section with that GATE OK line and a line 'CLOSES? YES'."

    private fun launchWorker(w: Worker, resumeMessage: String?) {
        scope.launch {
            val cli = clis.first { it.id == w.provider }; val s = states.getValue(cli.id)
            var message = resumeMessage; var rotations = 0
            try {
                Log.say("STARTED ${w.name} on ${cli.id}"); Bus.emit(BusEvent.UnitStarted(w.name)); Bus.emit(BusEvent.QueueChanged)
                while (!w.dropped) {
                    val spec = specs.getValue(cli.id); val bin = cli.binary() ?: break
                    w.turn++; w.effort = if (w.turn >= 3) spec.retryEffort else spec.effort; w.model = cli.model(bin, spec, w.effort); s.model = w.model ?: "default"
                    if (cli.id == "agy" && w.model == null) { out(cli, s, "no preferred Gemini model in `agy models` (not signed in?)", null); break }
                    val full = when {
                        w.conv != null -> (message ?: "Continue this unit.") + w.extra
                        cli.id == "agy" -> "Read the file docs/progress/_p_${w.name}.txt completely and carry out the unit it describes." + rules(w) + w.extra
                        else -> w.prompt.readText() + rules(w) + w.extra
                    }
                    w.extra = ""
                    val before = Repo.mtime(w.file); val tokensBefore = w.tokens
                    val t = runTurn(cli, bin, w, spec, full)
                    s.tokens += w.tokens - tokensBefore
                    cli.usage(w)?.let { (pct, reset) -> s.usedPct = pct; s.resetAt = reset }
                    save()
                    if (w.dropped) break
                    val done = Repo.isDone(w.file)
                    val checked = if (done) Gate.run("0x${w.rva}") else null
                    if (checked?.result is GateResult.Passed) { succeed(cli, s, w); return@launch }
                    val gate = checked?.let { r -> (r.result as? GateResult.Crashed)?.detail ?: r.stdout.trim() } ?: ""
                    if (!t.ok && t.error.isNotEmpty()) {
                        Log.note("EXT-ERROR", w.name, "${cli.id}: ${t.error.replace('\n', ' ').take(200)}")
                        if (AUTH.containsMatchIn(t.error)) { out(cli, s, "needs sign-in: ${t.error.take(120)}", null); break }
                        if (cli.id == "agy" && w.conv != null && CONV_LOST.containsMatchIn(t.error)) { Log.note("CONV-LOST", w.name, "agy: conversation not found, starting it over from the progress file"); w.conv = null; message = null; continue }
                        if ((cli.id == "agy" || cli.id == "codex") && USED_UP.containsMatchIn(t.error) && rotations < 4 && rotateAccount(spec, w)) { rotations++; w.turn--; message = "The last run stopped because the account's quota ran out; the account was switched. Re-read docs/progress/oc_${w.name}.md and continue the unit where it stopped."; continue }
                        if (QUOTA.containsMatchIn(t.error)) { if (limit(cli, s, t.error)) break; message = "The last run stopped on a rate limit. Re-read your progress file and continue."; delay(120_000); continue }
                    }
                    if ((s.usedPct ?: 0.0) >= 100.0) {
                        if ((cli.id == "agy" || cli.id == "codex") && rotations < 4 && rotateAccount(spec, w)) { rotations++; w.turn--; message = "The account's quota ran out and the account was switched. Re-read docs/progress/oc_${w.name}.md and continue the unit where it stopped."; continue }
                        out(cli, s, "usage window used up", s.resetAt); break
                    }
                    val progressed = Repo.mtime(w.file) > before
                    w.noProg = if (progressed) 0 else w.noProg + 1
                    if (!progressed && DENIED.containsMatchIn(t.error)) { out(cli, s, "tool calls are denied in headless mode: it needs permission rules", null); break }
                    if (w.noProg >= 3 || w.turn >= 8) { fail(cli, s, w, "${w.turn} turns, ${w.noProg} without progress: ${t.error.take(120)}"); return@launch }
                    message = when {
                        done -> "Your DONE was rejected, the gate does not pass. Fix this, run the gate again, and only then set DONE:\n${gate.take(2000)}"
                        !t.ok -> "The last run ended with an error (${t.error.take(200)}). Re-read docs/progress/oc_${w.name}.md and continue the unit where it stopped."
                        else -> "The unit is not finished. Re-read docs/progress/oc_${w.name}.md (## NEXT), continue, and finish with the gate."
                    }
                    delay(minOf(60_000L, 5_000L * (w.noProg + 1)))
                }
                release(w, "released")
            } catch (e: Exception) { if (e is CancellationException) throw e; Log.log(w.name, "ext worker error", e.toString().take(200)); release(w, "worker error") }
        }
    }

    private fun runTurn(cli: Cli, bin: File, w: Worker, spec: Spec, message: String): Turn {
        val t = Turn(); val log = File(logDir, "${w.name}.${cli.id}.log")
        val (cmd, stdin) = cli.command(bin, w, spec, message)
        val pb = ProcessBuilder(cmd).directory(Cfg.REPO); pb.environment()["PYTHONUTF8"] = "1"; pb.environment()["AGY_CLI_DISABLE_AUTO_UPDATE"] = "true"
        log.appendText("\n--- turn ${w.turn} ${java.time.Instant.now()} effort=${w.effort} model=${w.model ?: "default"}\n")
        val p = pb.start(); w.proc = p; w.lastOut = System.currentTimeMillis(); save()
        val err = StringBuilder()
        val errThread = Thread { runCatching { p.errorStream.bufferedReader().forEachLine { synchronized(err) { err.appendLine(it); if (err.length > 8000) err.delete(0, err.length - 4000) }; log.appendText("ERR $it\n"); w.lastOut = System.currentTimeMillis() } } }.also { it.isDaemon = true; it.start() }
        val killer = scope.launch { delay(spec.timeoutMin * 60_000 + 60_000); if (p.isAlive) kill(p.toHandle()) }
        try {
            Thread { runCatching { p.outputStream.use { it.write(stdin.toByteArray()) } } }.also { it.isDaemon = true; it.start() }
            p.inputStream.bufferedReader().forEachLine { line ->
                w.lastOut = System.currentTimeMillis(); log.appendText(line.take(4000) + "\n")
                val o = if (line.startsWith("{")) runCatching { JSON.parseToJsonElement(line).jsonObject }.getOrNull() else null
                if (o == null || o.str("type") != "error") w.lastGood = System.currentTimeMillis()
                if (o != null) cli.parse(o, w, t)
            }
            t.code = p.waitFor(); errThread.join(2000)
        } finally { killer.cancel(); if (p.isAlive) kill(p.toHandle()); w.proc = null }
        val tail = synchronized(err) { err.toString().takeLast(1500).trim() }
        if (t.code != 0) { t.ok = false; if (t.error.isEmpty()) t.error = tail.ifEmpty { "exit ${t.code}" } }
        else if (DENIED.containsMatchIn(tail)) t.error = (t.error + " " + tail).trim()
        return t
    }

    private fun succeed(cli: Cli, s: State, w: Worker) {
        s.done++; s.wins++; s.failStreak = 0; s.limitStreak = 0
        val max = specs[cli.id]?.max ?: 1
        if (s.wins >= s.target && s.target < max && freeMb() > minFreeMb + 500 && cpuPct() <= maxCpuPct) { s.target++; s.wins = 0; Log.say("TUNE ${cli.id}: ${s.target} workers (steady successes)") }
        Log.say("${w.name} DONE on ${cli.id} after ${w.turn} turn(s)"); workers.remove(w.name); save()
        pyDetached("tools/triage.py", w.name); Bus.emit(BusEvent.UnitFinished(w.name)); scope.launch { tick() }
    }
    private fun fail(cli: Cli, s: State, w: Worker, why: String) {
        s.failed++; s.failStreak++; s.wins = 0
        if (s.failStreak >= 3 && s.target > 1) { s.target = 1; Log.say("TUNE ${cli.id}: 1 worker (${s.failStreak} failed items in a row)") }
        Log.note("EXT-FAILED", w.name, "${cli.id}: $why"); workers.remove(w.name); save(); Bus.emit(BusEvent.UnitFinished(w.name))
        if (s.failStreak >= 6) out(cli, s, "6 items failed in a row, last: $why", null)
        scope.launch { tick() }
    }
    /** hand the item back without counting a failure; a partial report is renamed so it does not look like a dead unit */
    private fun release(w: Worker, why: String) {
        if (workers.remove(w.name) == null) return
        if (w.file.exists() && !Repo.isDone(w.file)) Repo.archivePrevOutput(w.name, w.file)
        Log.log(w.name, w.provider, why); save(); Bus.emit(BusEvent.QueueChanged); scope.launch { tick() }
    }
    private val rotateLock = Any()

    /** Antigravity's account is used up: switch to another stored account with the configured rotate command until one has room, so the unit goes on in the same conversation.
     *  Serialized, because the credential is shared by every agy process; a worker that finds room already (another one rotated first) just goes on. */
    private fun rotateAccount(spec: Spec, w: Worker): Boolean = synchronized(rotateLock) {
        if (spec.rotate.isEmpty()) return false
        if (w.provider == "codex") {
            // the codex-multi-auth pool: only switch when some enabled account still has room
            if (Codex.room() != true) return false
            val r = exec(spec.rotate, 120_000)
            Log.note("ROTATE", w.name, "codex: exit ${r.code} ${(r.out + r.err).replace(Regex("[A-Za-z0-9._%+-]+@"), "***@").replace('\n', ' ').trim().takeLast(160)}")
            return r.code == 0
        }
        val s = states.getValue("agy")
        // agy-auth's own "healthiest account" pick cannot see the quota of most stored accounts (lookups are refused), so it kept landing on used-up ones:
        // go through the stored accounts by number ("{n}" in the command) and ask agy itself (/usage) whether the one it switched to has room
        val first = Agy.quota() ?: return false
        s.usedPct = first.first; s.resetAt = first.second
        if (first.first < 97.0) return true
        for (n in 1..12) {
            val r = exec(spec.rotate.map { it.replace("{n}", n.toString()) }, 120_000)
            Log.note("ROTATE", w.name, "agy account $n: exit ${r.code} ${(r.out + r.err).replace(Regex("[A-Za-z0-9._%+-]+@"), "***@").replace('\n', ' ').trim().takeLast(120)}")
            if (r.code != 0) break   // no account with that number: the list is exhausted
            val q = Agy.quota() ?: return false
            s.usedPct = q.first; s.resetAt = q.second
            if (q.first < 97.0) { Log.say("ROTATE agy: account $n has room (${q.first.toInt()}% used), ${w.name} goes on"); return true }
        }
        false
    }

    /** a rate limit: halve the worker count; true when the provider is out */
    @Synchronized private fun limit(cli: Cli, s: State, error: String): Boolean {
        if (s.outUntil > System.currentTimeMillis()) return true
        s.limitStreak++; s.wins = 0
        val was = s.target; s.target = maxOf(1, s.target / 2)
        if (was != s.target) Log.say("TUNE ${cli.id}: ${s.target} workers (rate limit)")
        if (USED_UP.containsMatchIn(error) || s.limitStreak >= 4) { out(cli, s, error.replace('\n', ' ').take(200), s.resetAt?.takeIf { (s.usedPct ?: 0.0) >= 90 }); return true }
        return false
    }
    @Synchronized private fun out(cli: Cli, s: State, why: String, until: Long?) {
        if (s.outUntil > System.currentTimeMillis()) return
        val auth = why.startsWith("needs sign-in") || why.startsWith("tool calls are denied") || why.startsWith("no preferred")
        s.outUntil = until?.takeIf { it > System.currentTimeMillis() } ?: (System.currentTimeMillis() + if (auth) 24 * 3_600_000L else 5 * 3_600_000L)
        s.outWhy = why; s.target = 0
        event("${cli.title} OUT: $why. Next try ${java.time.Instant.ofEpochMilli(s.outUntil).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withNano(0)}")
        save()
    }

    /** operator commands for an external worker: !drop and !restart act now, text joins the next turn */
    fun nudge(name: String, text: String): Boolean {
        val w = workers[name] ?: return false
        when {
            text.startsWith("!drop") -> { w.dropped = true; w.proc?.let { kill(it.toHandle()) } }
            text.startsWith("!restart") || text.startsWith("!retry") -> w.proc?.let { kill(it.toHandle()) }
            else -> { w.extra = "\nORCHESTRATOR NOTE: $text"; w.proc?.let { kill(it.toHandle()) } }
        }
        Log.note("NUDGE", name, text.take(100)); return true
    }

    fun unitsJson(): List<JsonObject> = workers.values.map { w -> buildJsonObject {
        put("name", w.name); put("id", "ext_${w.provider}_${w.conv ?: w.name}"); put("provider", w.provider); put("model", (w.model ?: "default") + "/" + w.effort); put("running", true); put("busy", w.proc != null); put("done", false); put("stuck", false)
        put("idleS", (System.currentTimeMillis() - w.lastOut) / 1000); put("actIdleS", (System.currentTimeMillis() - maxOf(w.lastOut, Repo.mtime(w.file))) / 1000)
        put("stalledS", (System.currentTimeMillis() - maxOf(w.lastGood, Repo.mtime(w.file))) / 1000)
        put("doing", if (w.proc != null) w.doing else "waiting to continue"); put("file", w.onFile)
        put("noProg", 0); put("stallKicks", 0); put("consFail", w.noProg); put("turn", w.turn); put("tokens", w.tokens); put("ageS", (System.currentTimeMillis() - w.started) / 1000); put("note", w.note)
    } }

    fun providersJson(): List<JsonObject> { loadSpecs(); val now = System.currentTimeMillis(); return clis.map { c ->
        val spec = specs[c.id]; val s = states.getValue(c.id)
        buildJsonObject {
            put("id", c.id); put("title", c.title)
            put("state", when { spec?.enabled != true -> "off"; c.binary() == null -> "missing"; s.outUntil > now -> "out"; else -> "ok" })
            put("running", workers.values.count { it.provider == c.id }); put("target", s.target); put("max", spec?.max ?: 0); put("done", s.done); put("failed", s.failed); put("tokens", s.tokens)
            s.model?.let { put("model", it) }; s.usedPct?.let { put("usedPct", it) }; s.resetAt?.let { put("resetAt", it) }
            if (s.outUntil > now) { put("retryAt", s.outUntil); put("note", s.outWhy) }
        }
    } }
}
