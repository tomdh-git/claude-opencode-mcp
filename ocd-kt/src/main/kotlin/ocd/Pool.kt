package ocd

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Provider key pool: the single owner of Kilo key state. Knows nothing about units; talks to the rest through the Bus.
 *  Health = a REAL tiny chat request per key (2xx only). Rotation = probe the keys after the active one, activate the first that answers; when none does, `paused` until a re-probe succeeds. */
object Pool {
    private const val URL = "https://api.kilo.ai/api/gateway/chat/completions"
    private const val RETRY_MS = 90_000L
    private const val AUDIT_MS = 15 * 60_000L
    private const val DEAD_MS = 120_000L
    private const val ZEN_RETRY_MS = 300_000L
    private val ZEN_USED_UP = Regex("free-limit|free usage limit", RegexOption.IGNORE_CASE)
    @Volatile private var zenLimitAt = 0L
    @Volatile private var zenSwitchedAt = 0L
    private const val ZEN_FORGET_MS = 12 * 3_600_000L
    private val zenUsed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private class Key(val id: String, val label: String, val key: String, var coolUntil: Long = 0, var fails: Int = 0)
    private val keys = LinkedHashMap<String, Key>()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val picking = Mutex()
    @Volatile var paused = false; private set
    @Volatile private var switchedAt = 0L
    @Volatile private var lastAudit = 0L
    private var wake: Job? = null

    private fun refresh(): Kilo.State {
        val st = Kilo.load()
        for (a in st.accounts) if (a.apiKey != null && a.enabled && a.label !in keys) keys[a.label] = Key(a.id, a.label, a.apiKey)
        return st
    }
    private suspend fun probe(k: Key): Int = withContext(Dispatchers.IO) {
        fun ask(model: String): Pair<Int, String> = try {
            val body = buildJsonObject { put("model", model); put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "hi") }) }); put("max_tokens", 3) }
            val req = HttpRequest.newBuilder(URI(URL)).timeout(Duration.ofSeconds(25)).header("authorization", "Bearer " + k.key).header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
            http.send(req, HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to it.body() }
        } catch (_: Exception) { 0 to "" }
        val first = ask(Cfg.MODEL.id)
        val status = if (first.first == 429 && "rate-limited upstream" in first.second) ask(Cfg.FAST_MODEL.id).first else first.first
        Store.saveKey(k.label, k.coolUntil, k.fails, status); status
    }
    private fun healthy(status: Int) = status in 200..299

    /** probe the keys after `after` in order and activate the first that answers 2xx; false (and paused) when none does */
    suspend fun pick(after: String? = null): Boolean {
        if (Cfg.zenOnly) return !paused
        if (!picking.tryLock()) return !paused
        try {
            refresh()
            val all = keys.values.toList(); val i = all.indexOfFirst { it.label == after }
            for (k in all.drop(i + 1) + all.take(i + 1)) {
                if (healthy(probe(k))) {
                    k.fails = 0; k.coolUntil = 0
                    if (!Cfg.SHADOW) Kilo.switchTo(k.id)
                    switchedAt = System.currentTimeMillis(); val was = paused; paused = false
                    Log.say("KEY active ${k.label} (probe ok)"); Bus.emit(BusEvent.KeyRotated(k.label)); if (was) Bus.emit(BusEvent.KeysRecovered)
                    return true
                }
                k.fails++; k.coolUntil = System.currentTimeMillis() + DEAD_MS
            }
            paused = true; wake?.cancel(); wake = scope.launch { delay(RETRY_MS); wake = null; pick() }
            Log.say("ALL KEYS COOLING: every key failed a real probe, units paused, re-probing every ${RETRY_MS / 1000} s")
            Bus.emit(BusEvent.KeysExhausted); return false
        } finally { picking.unlock() }
    }

    @Volatile var zenPaused = false; private set
    fun pausedFor(unit: String): Boolean = if (!Cfg.zenOnly && unit in Cfg.zenNames) zenPaused else paused

    /** quota on a Zen thread: next Zen key; when none is left the Zen threads stop (Kilo is untouched). A first limit that does not say "used up" only waits. */
    @Synchronized private fun zenThreadLimit(why: String) {
        val now = System.currentTimeMillis()
        if (!Cfg.zenOn || zenPaused || now - zenSwitchedAt < 45_000) return
        val again = now - zenLimitAt < 3_600_000; zenLimitAt = now
        zenPaused = true
        if (!ZEN_USED_UP.containsMatchIn(why) && !again) {
            Log.say("ZEN limit (${why.take(160)}): Zen threads wait ${ZEN_RETRY_MS / 1000} s")
            scope.launch { delay(ZEN_RETRY_MS); zenPaused = false; Log.say("ZEN retry: Zen threads resumed"); Bus.emit(BusEvent.KeysRecovered) }
            return
        }
        scope.launch {
            delay(8000)
            val next = runCatching { nextZenKey() }.onFailure { Log.log("zen key switch failed", it.toString().take(120)) }.getOrNull()
            if (next != null) { zenSwitchedAt = System.currentTimeMillis(); zenLimitAt = 0; zenPaused = false; Log.say("ZEN key used up: now on Zen key $next"); Bus.emit(BusEvent.KeysRecovered) }
            else { Cfg.zenOn = false; zenPaused = false; Log.say("ZEN all used up: no Zen key left, Zen threads stopped"); Sched.zenStopped() }
        }
    }

    /** a unit hit a quota/rate error (or an operator asked): rotate off the active key. Debounced: failures within 8 s of a switch belong to the old key. */
    suspend fun onQuota(why: String, force: Boolean = false, unit: String? = null) {
        if (!Cfg.zenOnly && unit != null && unit in Cfg.zenNames) { zenThreadLimit(why); return }
        if (Cfg.zenOnly) { zenLimit(why); return }
        if (File(Cfg.DIR, "norotate").exists()) return
        if (!force && System.currentTimeMillis() - switchedAt < 8000) return
        val st = refresh(); val cur = st.accounts.find { it.id == st.activeId }?.label ?: return
        Log.say("KEY $cur hit the limit ($why): probe for a working key (running units are not interrupted)")
        pick(cur)
    }

    /** Zen-first mode. A used-up free quota, or a second limit within an hour, activates the next Zen key opencode holds; when every one was used up the daemon moves to Kilo for good. A first other limit only pauses ZEN_RETRY_MS. */
    @Synchronized private fun zenLimit(why: String) {
        val now = System.currentTimeMillis()
        // a rotation request (operator, plugin, watcher) or a Kilo error says nothing about Zen's quota: counting it would use up a good Zen key
        if (why.startsWith("rotate requested") || why == "operator request" || why.contains("api.kilo")) return
        if (paused || !Cfg.zenOnly || now - zenSwitchedAt < 45_000) return          // late errors of the previous key are not held against the new one
        val again = now - zenLimitAt < 3_600_000; zenLimitAt = now
        paused = true; Bus.emit(BusEvent.KeysExhausted); wake?.cancel()
        if (!ZEN_USED_UP.containsMatchIn(why) && !again) {
            Log.say("ZEN limit (${why.take(160)}): units paused, retrying in ${ZEN_RETRY_MS / 1000} s")
            wake = scope.launch { delay(ZEN_RETRY_MS); wake = null; paused = false; Log.say("ZEN retry: units resumed"); Bus.emit(BusEvent.KeysRecovered) }
            return
        }
        wake = scope.launch {
            delay(8000)                                                              // let the interrupts land
            val next = runCatching { nextZenKey() }.onFailure { Log.log("zen key switch failed", it.toString().take(120)) }.getOrNull()
            wake = null
            if (next != null) {
                zenSwitchedAt = System.currentTimeMillis(); zenLimitAt = 0; paused = false
                Log.say("ZEN key used up: now on Zen key $next"); Bus.emit(BusEvent.KeysRecovered)
            } else {
                Cfg.zenOnly = false; Log.say("ZEN all used up: no Zen key left, switching units to Kilo"); Sched.remodel(); pick()
            }
        }
    }

    /** mark the active Zen credential used up and activate the next one in label order that was not used up lately; null when none is left. Keys are only compared, never logged or written. */
    private suspend fun nextZenKey(): String? {
        val groups = OpenCode.credentials().filter { it.integrationID == "opencode" && it.key != null }.groupBy { it.key!! }.values
            .sortedBy { g -> g.first().label.filter { it.isDigit() }.toIntOrNull() ?: Int.MAX_VALUE }
        if (groups.isEmpty()) return null
        val now = System.currentTimeMillis(); val cur = groups.indexOfFirst { g -> g.any { it.active } }
        if (cur >= 0) zenUsed[groups[cur].first().key!!] = now
        val order = if (cur < 0) groups else groups.drop(cur + 1) + groups.take(cur)
        val hit = order.firstOrNull { now - (zenUsed[it.first().key!!] ?: 0L) > ZEN_FORGET_MS } ?: return null
        OpenCode.act("activate zen key ${hit.first().label}") { OpenCode.activateCredential(hit.first().id) }
        return hit.first().label
    }

    /** audit every key with a real request; rotate when the ACTIVE one is bad. Writes watchdog-keys.json (read by the python tools). */
    suspend fun audit(reason: String) {
        lastAudit = System.currentTimeMillis(); if (Cfg.zenOnly) return; val st = refresh()
        val res = st.accounts.filter { it.apiKey != null && it.enabled }.mapNotNull { a -> keys[a.label]?.let { k -> val s = probe(k); Triple(a, s, healthy(s)) } }
        val summary = res.joinToString(" ") { (a, s, ok) -> a.label + if (ok) ":ok" else ":$s" }
        Log.log("key audit ($reason): $summary")
        try {
            File(Cfg.DIR, "watchdog-keys.json").writeText(buildJsonObject {
                put("at", java.time.Instant.now().toString()); put("reason", reason); put("activeId", st.activeId)
                put("results", buildJsonArray { res.forEach { (a, s, ok) -> add(buildJsonObject { put("label", a.label); put("id", a.id); put("status", s); put("ok", ok) }) } })
            }.toString())
        } catch (_: Exception) {}
        if (res.none { it.third }) { Log.say("WATCHDOG ALL KEYS DOWN $summary"); return }
        val active = res.find { it.first.id == st.activeId }
        if (active != null && !active.third && !paused) onQuota("audit: active key failed", true)
    }
    val auditDue get() = System.currentTimeMillis() - lastAudit > AUDIT_MS
    suspend fun init() { refresh(); pick(); if (!Cfg.SHADOW) scope.launch { delay(30_000); Sched.remodel() } }
    fun summary(): JsonObject = buildJsonObject {
        put("paused", paused)
        put("keys", buildJsonArray { Store.keys().forEach { k -> add(buildJsonObject { put("label", k.label); put("cool_until", k.coolUntil); put("fails", k.fails); put("last_status", k.lastStatus); put("last_probe", k.lastProbe) }) } })
    }
}
