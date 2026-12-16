# GitHub Summaries (SendG / LoadG) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Push a model-written Markdown summary of the chat to a GitHub repo (then clear the chat), and load the newest summary back as background for the next chat.

**Architecture:** Pure helpers (`Summary.kt`) build the prompt/transcript and parse the reply; `GitHubClient.kt` talks to the GitHub REST API over OkHttp; `ChatViewModel` runs SendG/LoadG so rotation doesn't interrupt them; a loaded summary is a `ChatMessage` with role `system`.

**Tech Stack:** Kotlin, OkHttp 4.12, org.json, java.util.Base64 / java.time (minSdk 30), JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-16-github-summary-design.md`

## Global Constraints

- No new Gradle dependencies.
- Summaries go to `summaries/YYYY-MM-DD_HHMMSS_<title-slug>.md` on the repo's default branch.
- Commit message = the title: at most 3 words; fallback `Chat summary update`.
- GitHub token saved only when SecureStore is encrypted (same rule as the Ollama key).
- Never clear the chat unless the GitHub PUT succeeded.
- Button labels exactly `SendG` and `LoadG`; menu item `GitHub…`.
- GitHub requests send `Authorization: Bearer <token>`, `Accept: application/vnd.github+json`, `X-GitHub-Api-Version: 2022-11-28`.
- No local Gradle/SDK: "run tests" means `gradle testDebugUnitTest` in CI after push; locally, re-read the code instead.

## Review Focus

- Title in Cyrillic (user writes Russian) → slug keeps the letters, not empty. Test in Task 1.
- Model ignores the format (no `TITLE:` line, or `**TITLE:** …`, or `# Title`) → still a title and a body. Test in Task 1.
- Repo typed as `name`, `owner/name`, or a pasted `https://github.com/owner/name(.git)` → resolves to `owner/name`. Test in Task 2.
- `summaries/` holds non-`.md` files or none → newest ignores them / "No summaries yet". Test in Task 1.
- History off, or `/api/generate` → a loaded summary is still sent. Test in Task 3.

---

### Task 1: Summary helpers

**Files:**
- Create: `app/src/main/java/com/examples/ollamagui/Summary.kt`
- Test: `app/src/test/java/com/examples/ollamagui/SummaryTest.kt`

**Interfaces:**
- Produces (`object Summary`):
  - `const val DIR = "summaries"`, `const val FALLBACK_TITLE = "Chat summary update"`
  - `data class Parsed(val title: String, val body: String)`
  - `fun transcript(messages: List<ChatMessage>): String`
  - `fun prompt(transcript: String): String`
  - `fun parse(reply: String): Parsed`
  - `fun cleanTitle(raw: String): String`
  - `fun slug(title: String): String`
  - `fun fileName(title: String, now: java.time.LocalDateTime): String`
  - `fun fileContent(title: String, model: String, now: java.time.LocalDateTime, body: String): String`
  - `fun newest(names: List<String>): String?`
  - `fun titleOf(markdown: String): String`

- [ ] **Step 1: Write failing tests** (`SummaryTest`)

```kotlin
@Test fun parse_titleLineAndBody() {
    val p = Summary.parse("TITLE: Web Search Fixes\n\n## Results\n- done")
    assertEquals("Web Search Fixes", p.title); assertEquals("## Results\n- done", p.body)
}
@Test fun parse_boldOrHeadingTitle() {
    assertEquals("Fix Login Bug", Summary.parse("**TITLE:** Fix Login Bug\nbody").title)
    assertEquals("Fix Login Bug", Summary.parse("# Title: Fix Login Bug\nbody").title)
}
@Test fun parse_noTitleLine_usesFallbackAndWholeText() {
    val p = Summary.parse("just text"); assertEquals(Summary.FALLBACK_TITLE, p.title); assertEquals("just text", p.body)
}
@Test fun cleanTitle_keepsThreeWordsStripsPunctuation() {
    assertEquals("Android app fixes", Summary.cleanTitle("\"Android app fixes, and more!\""))
    assertEquals(Summary.FALLBACK_TITLE, Summary.cleanTitle("  !!! "))
}
@Test fun slug_latinAndCyrillic() {
    assertEquals("web-search-fixes", Summary.slug("Web Search Fixes"))
    assertEquals("поиск-в-сети", Summary.slug("Поиск в сети"))
    assertEquals("summary", Summary.slug("!!!"))
}
@Test fun fileName_format() {
    assertEquals("2026-12-16_153005_web-search-fixes.md",
        Summary.fileName("Web Search Fixes", LocalDateTime.of(2026, 12, 16, 15, 30, 5)))
}
@Test fun newest_picksGreatestMdName() {
    assertEquals("2026-12-16_090000_b.md",
        Summary.newest(listOf("2026-12-01_120000_a.md", "README.txt", "2026-12-16_090000_b.md")))
    assertNull(Summary.newest(listOf("notes.txt"))); assertNull(Summary.newest(emptyList()))
}
@Test fun transcript_skipsThinkingErrorsKeepsSummaryAndImageNote() {
    val t = Summary.transcript(listOf(
        ChatMessage("system", content = "# Old\nfacts"),
        ChatMessage("user", content = "look", images = listOf("AAA")),
        ChatMessage("assistant", content = "a cat", thinking = "hmm", error = "[Error] x")))
    assertTrue(t.contains("facts")); assertTrue(t.contains("look")); assertTrue(t.contains("[1 image(s)]"))
    assertTrue(t.contains("a cat")); assertFalse(t.contains("hmm")); assertFalse(t.contains("[Error]")); assertFalse(t.contains("AAA"))
}
@Test fun fileContent_hasHeadingMetaAndBody() {
    val c = Summary.fileContent("Web Search Fixes", "gpt-oss:120b", LocalDateTime.of(2026, 12, 16, 15, 30, 5), "body")
    assertTrue(c.startsWith("# Web Search Fixes\n")); assertTrue(c.contains("gpt-oss:120b")); assertTrue(c.endsWith("body\n"))
}
@Test fun titleOf_firstHeading() {
    assertEquals("Web Search Fixes", Summary.titleOf("# Web Search Fixes\n\n_meta_"))
    assertEquals("Summary", Summary.titleOf("no heading"))
}
```

- [ ] **Step 2: Implement `Summary`.** Notes: `parse` finds the first line whose text, after stripping `#`, `*`, spaces, starts with `title:` (case-insensitive); body = remaining lines trimmed. `cleanTitle` keeps `\p{L}\p{N}`, space and `-`, takes the first 3 words. `slug` lowercases with `Locale.ROOT`, runs of non-`[\p{L}\p{N}]` → `-`, trims `-`, empty → `summary`. Transcript labels: `Earlier summary:`, `User:`, `Assistant:`; blocks separated by a blank line; skip messages with no text and no images. Prompt asks for line 1 `TITLE: <exactly three words>`, then Markdown sections: key results, decisions, important facts, open questions, next steps; same language as the conversation; then the transcript. `fileContent` = `# <title>\n\n_<yyyy-MM-dd HH:mm> · model <model>_\n\n<body>\n`.
- [ ] **Step 3: Commit** `git commit -m "Add summary helpers"`

### Task 2: GitHub client and stored GitHub settings

**Files:**
- Create: `app/src/main/java/com/examples/ollamagui/GitHubClient.kt`
- Modify: `Models.kt` (add `GitHubConfig`), `SecureStore.kt`
- Test: `app/src/test/java/com/examples/ollamagui/GitHubClientTest.kt`, `SecureStoreTest.kt`

**Interfaces:**
- Produces:
  - `data class GitHubConfig(var login: String = "", var token: String = "", var repo: String = "", var model: String = "")`
  - `class GitHubException(val code: Int, message: String) : IOException(message)`
  - `class GitHubClient(http: OkHttpClient)` with blocking calls (run on IO):
    `listRepos(token: String): List<String>` (`GET /user/repos?per_page=100&sort=updated`, `full_name`s),
    `putFile(cfg: GitHubConfig, path: String, content: String, message: String)`,
    `listDir(cfg: GitHubConfig, dir: String): List<String>` (file names; 404 → empty list),
    `readFile(cfg: GitHubConfig, path: String): String` (`Accept: application/vnd.github.raw`).
  - Companion (pure): `fun fullRepo(login: String, repo: String): String?`, `fun putBody(content: String, message: String): String`, `fun errorText(code: Int): String`.
  - `SecureStore.loadGitHub(ctx): GitHubConfig`, `SecureStore.saveGitHub(ctx, cfg)`, `internal fun loadGitHubFrom(p, cfg)`, `internal fun saveGitHubTo(p, cfg, includeToken: Boolean = true)`; keys `gh_login`, `gh_token`, `gh_repo`, `gh_model`.

- [ ] **Step 1: Write failing tests**

```kotlin
@Test fun fullRepo_forms() {
    assertEquals("me/notes", GitHubClient.fullRepo("me", "notes"))
    assertEquals("org/notes", GitHubClient.fullRepo("me", "org/notes"))
    assertEquals("org/notes", GitHubClient.fullRepo("me", " https://github.com/org/notes.git "))
    assertNull(GitHubClient.fullRepo("", "notes")); assertNull(GitHubClient.fullRepo("me", ""))
}
@Test fun putBody_base64Utf8AndMessage() {
    val o = JSONObject(GitHubClient.putBody("Привет", "Fix Login Bug"))
    assertEquals("Fix Login Bug", o.getString("message"))
    assertEquals("Привет", String(Base64.getDecoder().decode(o.getString("content")), Charsets.UTF_8))
}
@Test fun errorText_known() {
    assertTrue(GitHubClient.errorText(401).contains("token"))
    assertTrue(GitHubClient.errorText(404).contains("not found"))
}
// SecureStoreTest
@Test fun github_roundTripAndTokenOmitted() {
    val p = FakeSharedPreferences(); val c = GitHubConfig("me", "tok", "me/notes", "gpt-oss:20b")
    SecureStore.saveGitHubTo(p, c); val d = GitHubConfig(); SecureStore.loadGitHubFrom(p, d); assertEquals(c, d)
    SecureStore.saveGitHubTo(p, c, includeToken = false); assertFalse(p.contains(SecureStore.KEY_GH_TOKEN))
}
```

- [ ] **Step 2: Implement.** `putFile`/`listDir`/`readFile` throw `GitHubException(code, errorText(code))` on non-2xx (`errorText`: 401 "GitHub: bad or expired token", 403 "GitHub: token has no write access to this repo", 404 "GitHub: repo not found or no access", 422 "GitHub: file already exists", else "GitHub: HTTP <code>"). Path segments URL-encoded (`HttpUrl.Builder.addPathSegments`). `SecureStore.saveGitHub` passes `includeToken = encrypted`; `loadGitHub` removes a plain-stored token like `load` does for the API key. Timeouts: reuse the 30 s read / 60 s call settings of `webHttp`.
- [ ] **Step 3: Commit** `git commit -m "Add GitHub client and settings"`

### Task 3: Loaded summary as a system message

**Files:**
- Modify: `OllamaClient.kt` (`buildBody`, new `complete`), `ChatAdapter.kt`, `MainActivity.saveChat`
- Test: `OllamaClientTest.kt`

**Interfaces:**
- Produces: `ChatMessage(role = "system", content = <file markdown>)` is the loaded-summary block; `OllamaClient.complete(params: GenParams, prompt: String): String` (blocking; non-streaming `/api/chat`, `think` false, no tools, one user message; returns `message.content`; throws `IOException("HTTP <code>: <error>")`; cancellable by `cancel()`).

- [ ] **Step 1: Write failing tests**

```kotlin
@Test fun systemSummary_sentFirstEvenWithHistoryOff() {
    val h = listOf(ChatMessage("system", content = "# S\nfacts"), ChatMessage("user", content = "old"))
    val msgs = JSONObject(OllamaClient().buildBody(params.copy(history = false), h, "new", emptyList())).getJSONArray("messages")
    assertEquals(2, msgs.length()); assertEquals("system", msgs.getJSONObject(0).getString("role"))
}
@Test fun systemSummary_generateEndpointUsesSystemField() {
    val h = listOf(ChatMessage("system", content = "# S\nfacts"))
    val o = JSONObject(OllamaClient().buildBody(params.copy(endpoint = "/api/generate"), h, "q", emptyList()))
    assertEquals("# S\nfacts", o.getString("system"))
}
```

- [ ] **Step 2: Implement.** In `buildBody`, system messages are always added first (chat) / joined into `system` (generate); the history loop skips them. Adapter: for `system` the role label is `📄 Summary: <Summary.titleOf(content)>` (▸/▾ like thinking, tap toggles `expanded`), content shown only when expanded; activity/think views hidden. `saveChat` labels it `Summary:`.
- [ ] **Step 3: Commit** `git commit -m "Send loaded summary as system message"`

### Task 4: SendG / LoadG in the ViewModel

**Files:** Modify `ChatViewModel.kt`

**Interfaces:**
- Consumes: Tasks 1–3.
- Produces: `ChatUi.chatReplaced()` (Activity: `adapter.notifyDataSetChanged()` + scroll); `ChatViewModel.github: GitHubClient`; `fun sendSummary(params: GenParams, gh: GitHubConfig)`; `fun loadSummary(gh: GitHubConfig)`.

- [ ] **Step 1: Implement `sendSummary`.** Guard: busy → return; no user/assistant text → status `Nothing to summarize`; `fullRepo` null or token blank → `Set up GitHub (⋮ → GitHub…)`. `setBusy(true)`, status `Summarizing…`; on IO: `client.complete(params.copy(model = gh.model.ifBlank { params.model }, stream = false, think = false), Summary.prompt(Summary.transcript(messages)))` → `parse` → status `Saving to GitHub…` → `putFile(cfg, "summaries/" + fileName, fileContent, title)`. Success: clear `messages` + `pendingImages`, `chatReplaced()`, status `Saved <fileName>`. Failure: status = exception message (or `Stopped` if cancelled); chat untouched. `finally setBusy(false)`.
- [ ] **Step 2: Implement `loadSummary`.** Same guards (except empty chat). Status `Loading summary…`; `listDir` → `newest` (null → `No summaries yet`) → `readFile`; replace `messages` with one `ChatMessage("system", content = md)`, clear `pendingImages`, `chatReplaced()`, status `Loaded <name>`.
- [ ] **Step 3: Commit** `git commit -m "Add SendG and LoadG actions"`

### Task 5: UI — top row, GitHub dialog, README

**Files:** Modify `res/layout/activity_main.xml`, `res/menu/main_menu.xml`, `MainActivity.kt`, `README.md`

- [ ] **Step 1: Layout.** Top row: `sendGBtn` (`SendG`), `loadGBtn` (`LoadG`) — outlined, `textSize 12sp`, `minWidth 0`, small horizontal padding — then a weight-1 spacer, then `modelLayout` at fixed `180dp`, then `refreshBtn` (unchanged ids).
- [ ] **Step 2: Menu + dialog.** `action_github` "GitHub…" after Config. Dialog (built in code like Config): Login, Token (`textPassword`), Repo (`MaterialAutoCompleteTextView` + ↻ that runs `listRepos` and fills it; status on error), Summary model (`AutoCompleteTextView` with `modelChoices`, hint "empty = current model"). OK → `SecureStore.saveGitHub`, status `GitHub saved`.
- [ ] **Step 3: Buttons.** SendG → `vm.sendSummary(paramsWithCurrentModel, gh)`. LoadG → if chat has messages, confirm "Replace current chat?" then `vm.loadSummary(gh)`. `busyChanged` also disables SendG/LoadG.
- [ ] **Step 4: README** (Russian): GitHub section — creating a fine-grained token (Repository access: only the repo; Permissions: Contents → Read and write), the dialog fields, SendG/LoadG behaviour, `summaries/` layout; troubleshooting rows for the four GitHub errors; new buttons in the main-screen table.
- [ ] **Step 5: Commit** `git commit -m "Add GitHub dialog and SendG/LoadG buttons"`; push; CI must show `testDebugUnitTest` and `assembleDebug` green.
