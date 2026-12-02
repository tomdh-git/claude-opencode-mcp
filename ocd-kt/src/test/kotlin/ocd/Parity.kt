package ocd

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.LocalDate
import kotlin.system.exitProcess

/** The Kotlin side of parity/parity.py: prints what the daemon decides, for comparison with the python scripts.
 *    dump <out.json>      every pure decision over OCD_REPO (reads only)
 *    pass                 one tick pass over OCD_REPO (writes: only ever point it at a sandbox)
 *    finish <id> ...      the finish handler for these items (writes: sandbox only)
 *    gate <arg> ...       the gate through Gate.run, with its classification */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "dump" -> dump(File(args[1]))
        "pass" -> { sandboxOnly(); println(runBlocking { Ticker.pass(asked = true) }.text) }
        "finish" -> { sandboxOnly(); runBlocking { for (id in args.drop(1)) println("$id ${Finisher.run(id).line}") } }
        "gate" -> runBlocking { for (a in args.drop(1)) println("$a ${Gate.run(a).result}") }
        else -> { println("usage: dump <out> | pass | finish <id>... | gate <arg>..."); exitProcess(2) }
    }
    exitProcess(0)
}

private fun sandboxOnly() = require(File(Cfg.REPO, ".parity-sandbox").isFile) { "refusing to write: ${Cfg.REPO} is not a parity sandbox" }

private fun sha(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

private fun dump(out: File) {
    val text = Checklist.text()
    val allOpen = text.replace(Regex("(?md)^- \\[x\\] "), "- [ ] ")
    val ids = Checklist.openIn(allOpen)
    val reports = (Cfg.PROG.listFiles { f -> f.name.startsWith("oc_U-E") && f.name.endsWith(".md") } ?: emptyArray())
    val sizes = Checklist.sizesIn(TextFile.read(File(Cfg.REPO, "docs/data/native_functions.tsv")))
    out.writeText(buildJsonObject {
        put("closes", buildJsonObject { for (f in reports) { val c = UnitReport.closes(TextFile.read(f, CodingErrorAction.IGNORE)); put(f.name, buildJsonArray { add(c.verdict?.name); add(c.done) }) } })
        put("finish", buildJsonObject { for (f in reports) { val t = TextFile.read(f, CodingErrorAction.REPLACE); put(f.name, buildJsonArray { add(Finisher.hasUnresolved(t)); add(Finisher.proven(t)?.let(::sha)) }) } })
        put("stamps", buildJsonObject {
            for (id in ids) {
                val rva = when (val i = ItemId.parse(id)) { is ItemId.Lift -> i.rva; is ItemId.Chunk -> i.rva; else -> continue }
                val f = UnitReport.file(id); if (f.exists()) put(id, NativeSources.stamp(f, rva))
            }
        })
        put("plans", buildJsonObject { for (id in ids) (ItemId.parse(id) as? ItemId.Plan)?.let { put(id, ChunkPlan.ok(allOpen, it)) } })
        put("density", buildJsonObject { for (id in ids) if (ItemId.parse(id) is ItemId.Chunk) Checklist.rangeIn(allOpen, id, "range")?.let { put(id, NativeSources.densityFail(it)) } })
        put("open", JsonArray(Checklist.openIn(text).map { JsonPrimitive(it) }))
        put("ticks", buildJsonObject { for (id in Checklist.openIn(text)) put(id, Checklist.tickIn(text, id, "DONE 2000-01-01 oc_U-E$id.md gate OK")?.let(::sha)) })
        put("statusNote", Checklist.statusIn(text, sizes, "parity note", LocalDate.now())?.text)
        put("statusPlain", Checklist.statusIn(text, sizes, null, LocalDate.now())?.text)
        put("statusAllOpen", Checklist.statusIn(allOpen, sizes, "", LocalDate.now())?.line)
        put("needsHint", Ticker.needsHint())
        put("build", Ticker.buildLine())
    }.toString())
}
