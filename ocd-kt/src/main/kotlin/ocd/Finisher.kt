package ocd

import kotlinx.coroutines.*
import java.nio.charset.CodingErrorAction

sealed interface FinishVerdict {
    val line: String
    data object Close : FinishVerdict { override val line get() = "VERDICT close" }
    data object Resolve : FinishVerdict { override val line get() = "VERDICT resolve" }
    data class Retry(val problem: String) : FinishVerdict { override val line get() = "VERDICT retry: $problem" }
    /** nothing to judge: no report, or the gate gave no verdict */
    data class Unjudged(val why: String) : FinishVerdict { override val line get() = "VERDICT none: $why" }
}

/** What a program decides when a whole-function unit finishes (replaces tools/ctx/finish.py): a failing gate writes its output into a hint; unresolved callees are registered;
 *  a leftover `CLOSES? NO` with a passing gate is recorded as proven so the tick accepts it. */
object Finisher {
    private val CLOSES = Regex("CLOSES\\?\\s*(YES|NO)", RegexOption.IGNORE_CASE)
    private val UNRESOLVED = Regex("## UNRESOLVED CALL\\s*\\n([\\s\\S]*?)(?:\\n## |\\nCLOSES\\?|\\z)", RegexOption.IGNORE_CASE)
    private val SPACE = Regex("\\s+")
    private val TRAILING_NO = Regex("(?d)CLOSES\\?\\s*NO[^\\n]*\\s*$")
    const val PROVEN = "CLOSES? YES (auto: gate OK, liftcheck OK, no unresolved call; tools/ctx/finish.py)\n"

    /** does the report name callees it could not resolve */
    fun hasUnresolved(text: String): Boolean {
        val body = UNRESOLVED.find(text)?.groupValues?.get(1)?.trim() ?: return false
        if (body.isEmpty()) return false
        val words = body.split(SPACE).map { it.lowercase() }
        return !(words[0] == "none" || words[0] == "=none" || (words[0] == "=" && words.getOrNull(1) == "none"))
    }
    /** the report with its trailing `CLOSES? NO` replaced by the proven verdict; null when there is nothing to replace */
    fun proven(text: String): String? {
        if (!CLOSES.containsMatchIn(text) || "LIFTCHECK OK" !in text) return null
        val trimmed = text.trimEnd() + "\n"
        return if (TRAILING_NO.containsMatchIn(trimmed)) TRAILING_NO.replace(trimmed) { PROVEN } else null
    }

    suspend fun run(id: String): FinishVerdict = Ticker.locked(id) {
        val report = UnitReport.file(id)
        if (!report.isFile) return@locked FinishVerdict.Unjudged("progress file not found: ${report.name}")
        val text = TextFile.read(report, CodingErrorAction.REPLACE)
        val gate = Gate.run("0x" + id.substringAfter('.'))
        when (val r = gate.result) {
            is GateResult.Crashed -> FinishVerdict.Unjudged(r.detail)
            is GateResult.Failed -> {
                TextFile.write(java.io.File(Cfg.PROG, "hints/$id.txt"), (gate.stdout + gate.stderr).trim() + "\n")
                FinishVerdict.Retry(r.line.substringAfter(": "))
            }
            is GateResult.Passed -> if (hasUnresolved(text)) {
                // the resolver registers the callees and rewrites the checklist through its own tools
                Checklist.exclusive { withContext(Dispatchers.IO) { py("tools/resolve_unresolved.py", id) } }
                FinishVerdict.Resolve
            } else {
                proven(text)?.let { TextFile.write(report, it) }
                FinishVerdict.Close
            }
        }
    }
}
