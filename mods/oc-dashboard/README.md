# oc-dashboard

A Claude Code mod: a pane beside the chat showing what every worker thread of the daemon (`ocd-kt`) is doing, grouped as OpenCode (Kilo and Zen), ChatGPT and Antigravity. Each line is one thread: its item, its current action (or how long it has been quiet) and the file it is on. Display only. `/oc` opens it.

It reads `http://127.0.0.1:4777/status`. To load it in any session: `claude --plugin-dir <this folder>`, or add the folder to `CLAUDE_CODE_PLUGIN_DIRS`.
