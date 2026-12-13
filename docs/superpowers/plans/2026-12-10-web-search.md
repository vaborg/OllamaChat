# Web Search + Clickable Links Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the chat model search/read the web via Ollama tool calls when a question needs it, and make URLs in the chat tappable.

**Architecture:** Pure JSON logic (tool definitions, tool-call parsing, result formatting) lives in a new `WebTools.kt` with JVM unit tests. `OllamaClient` gains web API calls and a bounded tool loop around the existing streaming code, emitting a new `Ev.Activity`. `MainActivity`/`ChatAdapter` add the Web switch, the activity line and link handling.

**Tech Stack:** Kotlin, Android (minSdk 30), OkHttp 4.12, org.json, coroutines Flow, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-10-web-search-design.md`

## Global Constraints

- No local Gradle/Android SDK: builds and tests run only in GitHub Actions (`.github/workflows/android.yml`, Gradle 8.2, AGP 8.2.2 pinned — do not bump).
- Web API: `POST https://ollama.com/api/web_search` `{query, max_results}` and `POST https://ollama.com/api/web_fetch` `{url}`, header `Authorization: Bearer <apiKey>`; always ollama.com regardless of chat host.
- Tool names exactly `web_search` (param `query`) and `web_fetch` (param `url`).
- Max 5 tool rounds; then one final request without tools.
- Tool results truncated to 8000 chars; `max_results` = 5.
- Web switch default off, not persisted. Tools only with `/api/chat`.
- Activity lines: `🔎 searching: <query>` and `🌐 reading: <url>`.
- No-key status text: `Web search needs an API key (Options)`.
- No new runtime dependencies.

## Review Focus

- Model returns tool_calls whose `arguments` is a JSON string instead of an object (some servers do) — parse both.
- Streaming chunk carries tool_calls with empty content and `done:false` — calls must still be collected, not lost.
- Model keeps calling tools forever — after 5 rounds, finish with a request without `tools`.
- Stop pressed during a web_search/web_fetch call — the HTTP call must be cancelled and the flow end with "Stopped".
- URL at end of sentence / inside markdown `[t](url)` — trailing `)`, `.`, `,` must not be part of the link.

---

### Task 1: WebTools pure logic + unit-test setup in CI

**Files:**
- Create: `app/src/main/java/com/examples/ollamagui/WebTools.kt`
- Create: `app/src/test/java/com/examples/ollamagui/WebToolsTest.kt`
- Modify: `app/build.gradle` (dependencies)
- Modify: `.github/workflows/android.yml` (add test step)

**Interfaces:**
- Produces:
  - `data class ToolCall(val name: String, val args: JSONObject)`
  - `object WebTools`:
    - `const val MAX_ROUNDS = 5`, `const val MAX_CHARS = 8000`, `const val MAX_RESULTS = 5`
    - `fun toolsJson(): JSONArray` — two `{"type":"function","function":{name,description,parameters}}` entries.
    - `fun parseToolCalls(message: JSONObject?): List<ToolCall>` — reads `message.tool_calls[].function.{name,arguments}`; `arguments` may be object or JSON string.
    - `fun formatSearch(body: String): String` — from `{"results":[{title,url,content}]}` to text blocks `title\nurl\ncontent`, joined by blank line, truncated.
    - `fun formatFetch(body: String): String` — `title\n\ncontent`, truncated.
    - `fun truncate(s: String): String` — cut to `MAX_CHARS`.
    - `fun activityLine(call: ToolCall): String` — `🔎 searching: q` / `🌐 reading: url` / `🔧 <name>` otherwise.
    - `fun findUrls(text: String): List<IntRange>` — http(s) URL spans, trailing `)].,;:!?'"` stripped.

- [ ] **Step 1: Add test deps** `testImplementation 'junit:junit:4.13.2'` and `testImplementation 'org.json:json:20240303'` (Android's org.json is a stub on the JVM).
- [ ] **Step 2: Write failing tests** in `WebToolsTest`:
  - `toolsJson_hasBothTools`: names == `["web_search","web_fetch"]`, required params `query` / `url`.
  - `parseToolCalls_objectArgs`: `{"tool_calls":[{"function":{"name":"web_search","arguments":{"query":"kotlin"}}}]}` → one call, `args.getString("query") == "kotlin"`.
  - `parseToolCalls_stringArgs`: same with `"arguments":"{\"query\":\"kotlin\"}"`.
  - `parseToolCalls_none`: `{"content":"hi"}` and `null` → empty.
  - `formatSearch_joinsResults`: two results → contains both titles and urls.
  - `truncate_capsLength`: 9000 chars → length 8000.
  - `activityLine_searchAndFetch`: exact strings `🔎 searching: kotlin`, `🌐 reading: https://a.b`.
  - `findUrls_stripsTrailingPunct`: `"see https://a.b/c). and [x](https://d.e)"` → substrings `https://a.b/c` and `https://d.e`.
- [ ] **Step 3: Implement `WebTools.kt`.**
- [ ] **Step 4: Add CI step** `gradle testDebugUnitTest --no-daemon --stacktrace` before "Build debug APK".
- [ ] **Step 5: Commit** `feat: WebTools for Ollama web search tool calls`.

### Task 2: OllamaClient web API + tool loop

**Files:**
- Modify: `app/src/main/java/com/examples/ollamagui/OllamaClient.kt`
- Modify: `app/src/main/java/com/examples/ollamagui/Models.kt`

**Interfaces:**
- Consumes: `WebTools.*`, `ToolCall` (Task 1).
- Produces:
  - `GenParams.web: Boolean = false`
  - `ChatMessage.activity: String = ""` (newline-separated lines)
  - `Ev.Activity(val text: String)`
  - `OllamaClient.stream(params, body)` unchanged signature; when `params.web && params.endpoint == "/api/chat"` it runs the tool loop.
  - `buildBody(...)` adds `"tools": WebTools.toolsJson()` under the same condition.

- [ ] **Step 1: Add fields** above to `Models.kt` and `Ev`.
- [ ] **Step 2: `buildBody`** adds tools when enabled.
- [ ] **Step 3: Collect tool calls while streaming.** `handleLine` also returns tool calls found in `message.tool_calls` (accumulate into a list per round; don't break the thinking/content handling).
- [ ] **Step 4: Tool loop in `stream`:** per round POST the current body; after the response ends, if no tool calls → `Done`. Otherwise append to the body's `messages`: `{"role":"assistant","content":<round content>,"tool_calls":<raw array>}` then, per call, emit `Ev.Activity(WebTools.activityLine(call))`, run it, append `{"role":"tool","tool_name":name,"content":result}`; repeat. On round `MAX_ROUNDS`, remove `tools` from the body. Separate round content with `"\n\n"` only if the earlier round produced content.
- [ ] **Step 5: `runTool(call, apiKey): String`** — POST to the web API with `auth(apiKey)`; blank key → return `"Error: no Ollama API key configured"` and emit `Ev.Activity("Web search needs an API key (Options)")`; HTTP errors → `"Error: HTTP <code>"`; unknown tool → `"Error: unknown tool <name>"`. Track the call in `activeCall` so Stop cancels it.
- [ ] **Step 6: Push branch, CI green** (compiles + Task 1 tests).
- [ ] **Step 7: Commit** `feat: tool loop for web_search/web_fetch`.

### Task 3: UI — Web switch, activity line, clickable links

**Files:**
- Modify: `app/src/main/res/layout/activity_main.xml` (add `webSwitch` after `historySwitch`, text "Web"; give historySwitch `layout_marginEnd="12dp"`)
- Modify: `app/src/main/res/layout/item_message.xml` (add `activityText` TextView above `contentText`, 12sp, `#8B949E`, gone by default)
- Modify: `app/src/main/java/com/examples/ollamagui/MainActivity.kt`
- Modify: `app/src/main/java/com/examples/ollamagui/ChatAdapter.kt`

**Interfaces:**
- Consumes: `GenParams.web`, `ChatMessage.activity`, `Ev.Activity`, `WebTools.findUrls`.

- [ ] **Step 1: MainActivity** — `params.web = binding.webSwitch.isChecked` in `send()`; if web on and endpoint is `/api/generate` → status `Web search needs /api/chat (Options)`; handle `Ev.Activity` by appending the line to `assistant.activity` (and, for the no-key text, also `setStatus`); `saveChat()` writes activity lines before the content.
- [ ] **Step 2: ChatAdapter** — show/hide `activityText`; set content and thinking via `linkify(text): CharSequence` that wraps `WebTools.findUrls` spans in `URLSpan`; set `movementMethod = LinkMovementMethod.getInstance()` while keeping `setTextIsSelectable(true)` (set selectable first, then movement method). `URLSpan` opens with `ACTION_VIEW`; catch `ActivityNotFoundException` silently.
- [ ] **Step 3: Push, CI green; manual check on phone** — Web on, `gpt-oss:20b` on ollama.com with key, ask "what is today's top news?" → activity lines appear, answer has tappable links opening the browser; Web off → no searches; long-press still selects text.
- [ ] **Step 4: Commit** `feat: Web switch and clickable links in chat`.
