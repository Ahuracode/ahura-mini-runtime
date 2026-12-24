# Pi compatibility

Reference: `https://github.com/Ahuracode/pi`, studied at commit
`19a8124adb82c6f4f1b8a4665a8e2fe6110ee825` (see also `dsh-go`
`https://github.com/ccch1mneyyy/dsh-go`, architecture reference only).

## Can Pi run inside this runtime? No.

Facts from the Pi repository:

- Pi is TypeScript/ESM for **Node.js ≥ 22.19 or Bun**; its "single binary" builds are made
  with `bun build --compile` (which embeds a JS runtime and Bun's own binary).
- This runtime ships **no** JavaScript engine, no Node, no Bun, and no way to execute
  JavaScript. The core APK contains BusyBox + ash and a JNI spawn helper only.
- Embedding Pi would mean shipping a JS runtime plus its native addons (tens of MB, Node
  ABI, network stack for model providers), which contradicts the "minimal runtime, no
  Node" requirement and the W^X rule (it would have to be more native libs, not a script
  tree in the workspace).

So Pi is **not embedded**, and the app says so: `RuntimeManager.agentBackend` is an
`UnavailableAgentBackend("pi", PiCompatibility.DEFAULT_UNAVAILABLE_NOTE)`, and
`AgentBackend.isAvailable()` returns `false`.

## What is provided instead

### 1. `AgentBackend` seam (`agent/.../AgentBackend.kt`)

```kotlin
interface AgentBackend {
    val id: String
    fun isAvailable(): Boolean
    val tools: List<ToolSpec>
    fun systemPrompt(): String
    fun runTurn(host: AgentHost, userMessage: String, listener: (AgentEvent) -> Unit): Boolean
}
```

`AgentEvent` covers text deltas, tool start/end and turn end. The app never depends on a
terminal UI: anything that can implement `AgentBackend` (a cloud model client, an on-device
LLM, a future Pi port with a JS engine as an optional module) can be attached without
changing the executor or the UI. An implementation that is not available must return
`false` from `isAvailable()` and `runTurn` must report an error event instead of pretending.

### 2. Pi-style tools (`AgentRuntime`)

Pi's coding tools have specific names and output conventions. `AgentRuntime` mirrors them
on top of `GuardedRuntimeExecutor` (`agentExecutor`, source `agent` in the log):

| Tool | Arguments | Behaviour that follows Pi |
|---|---|---|
| `bash` | `command`, `timeout` (seconds, optional) | Runs `sh -c command` in the workspace; timeout in seconds; on success appends nothing, on failure appends `Command exited with code N`; output is tail-truncated to 2000 lines / 50 KB and the full output is saved under `workspace/.ahura/tool-output/` with a note `[Showing lines A-B of T. Full output: <path>]`; timeout/cancel gives an error outcome |
| `read` | `path`, `offset`, `limit` (1-based lines) | Returns lines without the final newline; default/limit truncation to 2000 lines or 50 KB (whichever comes first, on a line boundary, or a single line cut at 50 KB); continuation note `[N more lines in file. Use offset=K to continue.]` or `[Showing lines A-B of T (2000 lines or 50KB limit). Use offset=K to continue.]`; errors for missing file or path outside the workspace |
| `write` | `path`, `content` | Creates parent folders, writes UTF-8, returns `Successfully wrote to <path>` |
| `edit` | `path`, `edits: [{oldText, newText}]` | Each `oldText` must match exactly once (0 → error, >1 → error, file left unchanged); all edits validated before writing; returns `Successfully replaced N block(s) in <path>.` |
| `ls` | `path` (optional) | Sorted entries, folders get a trailing `/`, dotfiles included, confined to the workspace |
| `grep` | `pattern`, `path` (optional), `ignoreCase` (optional) | Searches regular files under the workspace (skipping `.git`, `.bin`, `.tmp`, `.ahura`), output `path:line:text`, capped |
| `find` | `pattern` (glob on file name), `path` (optional) | Sorted file paths relative to the workspace, capped |

Differences from Pi that remain:

- No `grep -C` context lines, no `grep --files-with-matches`, no `find` glob on paths.
- `read` does not support image/PDF reading; text files only.
- `edit` does not normalise CRLF or fuzzy-match; exact match only.
- Tool output is capped at 2000 lines / 50 KB like Pi, but byte counting differs slightly
  (UTF-8 bytes, never cuts a character).
- Pi's own tool-name aliases (`read`, `bash`, ...) are present; Pi's extension/skill/MCP
  systems are not.

### 3. `PiCompatibility` facts

`PI_REPOSITORY`, `PI_STUDIED_COMMIT`, `PI_RUNTIME`, `PI_REASON_NOT_EMBEDDED` and
`DEFAULT_UNAVAILABLE_NOTE` are constants in `AgentBackend.kt` (readable from the UI and
tests), with the commit short hash kept as a literal so the note is stable.

## What an agent host must do

1. Implement `AgentBackend` (model calls, prompt caching, turn loop) and hand it the tool
   specs from `AgentRuntime.tools` and `AgentRuntime.systemPrompt`.
2. When the model calls a tool, run `agent.callTool(name, arguments)` (or the model API's
   tool-call format translated to the `ToolOutcome` fields `text`, `details`, `isError`).
3. `runTurn` returns `false` from `UnavailableAgentBackend` so the host can show
   `PiCompatibility.DEFAULT_UNAVAILABLE_NOTE` instead of failing silently.
4. Confirm dialog: `RuntimeManager.confirmationHandler` is used by `uiExecutor` and
   `agentExecutor`. A host without UI should leave it null → destructive commands are
   refused with exit 126.
