package ocd

import kotlinx.serialization.json.*

/** A tool call in plain words for the dashboard: what the thread is doing and on which file. Works from the shape of the input, since not every event names its tool. */
object Doing {
    private val FILE = Regex("[A-Za-z0-9_./\\\\-]+\\.(?:cpp|hpp|h|md|py|txt|json|log|asm)\\b")

    /** (action, file name or "") */
    fun describe(input: JsonObject): Pair<String, String> {
        val command = input.str("command")
        val path = input.str("path") ?: input.str("filePath") ?: input.str("file_path")
        if (command != null) return verb(command) to file(command)
        if (path != null) return (if ("oldString" in input || "old_string" in input) "editing" else if ("content" in input) "writing" else "reading") to base(path)
        if ("pattern" in input) return "searching" to ""
        return "using a tool" to ""
    }
    fun verb(command: String): String {
        fun has(vararg p: String) = p.any { command.contains(it, ignoreCase = true) }
        return when {
            has("gate.py") -> "running the gate"
            has("pathcheck") -> "checking paths"
            has("cppsyntax") -> "compiling"
            has("Set-Content", "Add-Content", "cat >", "cat <<", ">>") -> "writing"
            has("rdis", "tools/sigs", "docs/listings", "docs\\listings") -> "reading disassembly"
            has("Get-Content", "Select-String", "cat ", "sed -n", "grep", "rg ", "head ", "tail ") -> "reading"
            else -> "running a command"
        }
    }
    /** the file a command is about: the lifted source if it names one, else the last file it names */
    fun file(command: String): String { val all = FILE.findAll(command).map { base(it.value) }.toList(); return all.lastOrNull { it.startsWith("sub_") } ?: all.lastOrNull() ?: "" }
    fun base(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')
}
