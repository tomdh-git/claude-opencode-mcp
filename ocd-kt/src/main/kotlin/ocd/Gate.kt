package ocd

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

sealed interface GateResult {
    data class Passed(val line: String) : GateResult
    data class Failed(val line: String) : GateResult
    /** the gate gave no verdict (crashed, killed, printed nothing): never cached, never turned into a hint, simply run again later */
    data class Crashed(val detail: String) : GateResult
}

data class GateRun(val result: GateResult, val stdout: String, val stderr: String)

/** The compile gate (tools/ctx/gate.py). Every gate run of the daemon goes through here: one run per item at a time (they share a log file) and a bounded number overall. */
object Gate {
    private val perItem = ConcurrentHashMap<String, Mutex>()
    private val slots = Semaphore(Cfg.GATE_PAR)

    suspend fun run(arg: String): GateRun = perItem.getOrPut(arg) { Mutex() }.withLock {
        slots.withPermit { withContext(Dispatchers.IO) { classify(exec(listOf("python", "tools/ctx/gate.py", arg), Cfg.GATE_TIMEOUT_MS)) } }
    }

    fun classify(p: ProcResult): GateRun {
        val last = p.out.trim().lines().last()
        val verdict = p.code != null && (last.startsWith("GATE OK") || last.startsWith("GATE FAIL"))
        val result = when {
            !verdict -> GateResult.Crashed("gate crashed (exit ${p.code ?: "none"}): " + p.err.trim().lines().takeLast(3).joinToString(" | "))
            p.code == 0 -> GateResult.Passed(last)
            else -> GateResult.Failed(last)
        }
        return GateRun(result, p.out, p.err)
    }
}

data class CachedGate(val key: String, val ok: Boolean, val line: String)

/** docs/progress/gate/tickcache.json: the last gate verdict per item and the file state it was measured on. Same format as before; the daemon is its only writer. */
object TickCache {
    private val file get() = File(Cfg.PROG, "gate/tickcache.json")

    private fun load(): MutableMap<String, JsonElement> {
        if (!file.exists()) return LinkedHashMap()
        return try { LinkedHashMap(JSON.parseToJsonElement(file.readText()).jsonObject) }
        catch (e: Exception) { Log.log("tickcache unreadable, kept as tickcache.bad.json:", e.toString().take(80)); runCatching { file.copyTo(File(file.parentFile, "tickcache.bad.json"), true) }; LinkedHashMap() }
    }
    @Synchronized fun get(id: String): CachedGate? {
        val a = load()[id] as? JsonArray ?: return null
        return runCatching { CachedGate(a[0].jsonPrimitive.content, a[1].jsonPrimitive.boolean, a[2].jsonPrimitive.content) }.getOrNull()
    }
    @Synchronized fun put(id: String, v: CachedGate) {
        val all = load(); all[id] = buildJsonArray { add(v.key); add(v.ok); add(v.line) }
        val text = JsonObject(all).toString()
        file.parentFile.mkdirs()
        val tmp = File(file.path + ".tmp"); tmp.writeText(text)
        try { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
        catch (_: Exception) { file.writeText(text); tmp.delete() }     // a reader holds the file open: write in place
    }
}
