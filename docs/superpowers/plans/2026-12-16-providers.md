# Providers (Ollama / Gemini / Claude) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the user pick Ollama, Gemini or Claude in Config, with per-provider keys and models, while chat, Think, History, images, Web and SendG/LoadG keep working.

**Architecture:** A `ChatProvider` interface with three implementations (`OllamaClient`, `GeminiClient` over REST, `ClaudeClient` over the Anthropic Java SDK). Each provider's request/response mapping is a pure, JVM-tested object (`GeminiMapping`, `ClaudeMapping`); the clients only do I/O. All providers emit the existing `Ev` events, so the UI is unchanged.

**Tech Stack:** Kotlin, OkHttp 4.12, org.json, coroutines Flow, `com.anthropic:anthropic-java:3.19.0`, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-16-providers-design.md`

## Global Constraints

- Only new dependency: `com.anthropic:anthropic-java:3.19.0`.
- SDK fallback allowed: if the SDK fails on device or adds > ~5 MB, replace `ClaudeClient` I/O with OkHttp; `ClaudeMapping` stays.
- No API key stored unencrypted (SecureStore `includeKey = encrypted` rule for every key).
- Ollama behaviour must not change; existing tests keep passing.
- Claude: never send temperature/top_p/seed; `max_tokens` = num_predict or `32000`; web tool `web_search_20260318`; `pause_turn` resumed at most 3 times; refusal fallback (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`) for `claude-fable-5-2`, `claude-fable-5-1`, `claude-opus-5-5`, `claude-opus-5`, `claude-sonnet-5-5`.
- Gemini: `https://generativelanguage.googleapis.com/v1beta/models/{model}:streamGenerateContent?alt=sse`, header `x-goog-api-key`; web = `tools: [{"google_search": {}}]`.
- Presets — Gemini: `gemini-3.8-flash`, `gemini-3.6-flash`, `gemini-3.1-pro-preview`; Claude: `claude-opus-5-5`, `claude-sonnet-5-5`, `claude-haiku-5-5`, `claude-fable-5-2`.
- Images for Gemini/Claude: convert to JPEG q85, long side ≤ 1568 px when MIME ∉ {jpeg, png, gif, webp} or size > 3.5 MB; Ollama untouched.
- Web sources shown as activity lines `🔗 <title> — <url>`; searches as `🔎 searching: <query>`.
- No local Gradle: "run tests" = `gradle testDebugUnitTest` in CI after push.

## Review Focus

- A HEIC or 8 MB phone photo sent to Claude/Gemini → converted, request succeeds. Test in Task 1.
- Switching to Gemini mid-chat whose history has a failed (empty) assistant turn and a loaded summary → valid alternating `contents` + `systemInstruction`. Test in Task 4.
- Settings saved by the previous version (no provider keys) → load as Ollama with the same model and summary model. Test in Task 2.
- Gemini stream repeats the same search query / source in several chunks → each shown once. Test in Task 4.
- Claude with num_predict empty or "abc" → `max_tokens` 32000. Test in Task 5.

---

### Task 1: Images keep their MIME type; conversion rule

**Files:**
- Modify: `Models.kt`, `OllamaClient.kt` (`buildBody`), `Summary.kt` (`transcript`), `ChatAdapter.kt`, `MainActivity.kt` (pickImage)
- Create: `ImagePrep.kt` (pure rule), `ImageConvert.kt` (Android Bitmap conversion)
- Test: `ImagePrepTest.kt`; update `OllamaClientTest.kt`, `SummaryTest.kt`

**Interfaces:**
- Produces: `data class ImageData(val mime: String, val base64: String)`; `ChatMessage.images: List<ImageData>` (now `var`); `vm.pendingImages: ArrayList<ImageData>`;
  `object ImagePrep { val ACCEPTED: Set<String>; const val MAX_BYTES = 3_500_000; const val MAX_SIDE = 1568; fun needsConversion(mime: String, sizeBytes: Int): Boolean; fun targetSize(w: Int, h: Int): Pair<Int, Int> }`;
  `object ImageConvert { fun toSafe(img: ImageData): ImageData }` (decode base64 → Bitmap, scale to `targetSize`, JPEG q85; returns input if no conversion needed or decoding fails).

- [ ] **Step 1: Tests**

```kotlin
@Test fun needsConversion_rules() {
    assertTrue(ImagePrep.needsConversion("image/heic", 100))
    assertTrue(ImagePrep.needsConversion("image/jpeg", 4_000_000))
    assertFalse(ImagePrep.needsConversion("image/png", 1000))
    assertFalse(ImagePrep.needsConversion("IMAGE/WEBP", 1000))
}
@Test fun targetSize_keepsAspectWithinMaxSide() {
    assertEquals(1568 to 1176, ImagePrep.targetSize(4032, 3024))
    assertEquals(1176 to 1568, ImagePrep.targetSize(3024, 4032))
    assertEquals(800 to 600, ImagePrep.targetSize(800, 600))
}
```
Update existing tests: `images = listOf("AAA")` → `listOf(ImageData("image/png", "AAA"))`; Ollama body still has `"images":["AAA"]`.
- [ ] **Step 2: Implement.** pickImage stores `ImageData(contentResolver.getType(uri) ?: "image/jpeg", base64)`. Ollama `buildBody` maps `images` to their `base64`. Size check uses decoded byte length (`base64.length * 3 / 4`).
- [ ] **Step 3: Commit** `Keep image MIME types; add image conversion rule`

### Task 2: Provider setting, per-provider keys and models

**Files:** Create `Provider.kt`; modify `Models.kt`, `SecureStore.kt`; test `SecureStoreTest.kt`, `ProviderTest.kt`

**Interfaces:**
- Produces: `enum class Provider(val id: String, val label: String, val presets: List<String>) { OLLAMA, GEMINI, CLAUDE; companion object { fun of(id: String): Provider } }` (unknown → OLLAMA; Ollama presets = the existing `cloudPresets`).
  `GenParams` gains `provider: String = "ollama"`, `geminiKey: String = ""`, `claudeKey: String = ""`, `fun keyFor(p: Provider): String`, `val activeProvider: Provider get()`, `val activeKey: String get()`.
  SecureStore keys `provider`, `gemini_key`, `claude_key`, `model_ollama|model_gemini|model_claude`, `gh_model_ollama|gemini|claude`; `fun saveModel(ctx, p: Provider, model: String)`; `fun loadGitHub(ctx, p: Provider): GitHubConfig`; `fun saveGitHub(ctx, p: Provider, cfg)`; `internal fun modelFor(prefs, p): String`.

- [ ] **Step 1: Tests**

```kotlin
@Test fun legacySettings_loadAsOllamaWithSameModel() {
    val p = FakeSharedPreferences()
    p.edit().putString("model", "gpt-oss:120b").putString(SecureStore.KEY_GH_MODEL, "gpt-oss:20b").apply()
    val g = GenParams(); SecureStore.loadFrom(p, g)
    assertEquals("ollama", g.provider); assertEquals("gpt-oss:120b", g.model)
    val gh = GitHubConfig(); SecureStore.loadGitHubFrom(p, gh, Provider.OLLAMA); assertEquals("gpt-oss:20b", gh.model)
}
@Test fun providers_keepOwnKeysAndModels() {
    val p = FakeSharedPreferences()
    SecureStore.saveTo(p, GenParams(provider = "claude", model = "claude-opus-5-5", apiKey = "o", geminiKey = "g", claudeKey = "c"))
    val g = GenParams(); SecureStore.loadFrom(p, g)
    assertEquals("claude-opus-5-5", g.model); assertEquals("c", g.activeKey); assertEquals("g", g.geminiKey)
    assertEquals("", SecureStore.modelFor(p, Provider.GEMINI))
}
@Test fun saveWithoutKey_dropsAllThreeKeys() { /* saveTo(includeKey=false) → none of api_key/gemini_key/claude_key present */ }
@Test fun provider_ofUnknownIsOllama() { assertEquals(Provider.OLLAMA, Provider.of("x")) }
```
`loadGitHubFrom(p, cfg, provider)` replaces the old two-arg form; existing GitHub round-trip test passes `Provider.OLLAMA`.
- [ ] **Step 2: Implement.** `loadFrom`: `model = model_<provider>`, falling back to legacy `model` for Ollama. `saveTo` writes `model_<provider>` (never the legacy key). GitHub `model` read from `gh_model_<provider>`, legacy `gh_model` for Ollama.
- [ ] **Step 3: Commit** `Add provider setting with per-provider keys and models`

### Task 3: ChatProvider interface; Ollama behind it; ViewModel routes by provider

**Files:** Create `ChatProvider.kt`; modify `OllamaClient.kt`, `ChatViewModel.kt`, `MainActivity.kt` (send/stop/loadModels)

**Interfaces:**
- Produces:
```kotlin
interface ChatProvider {
    fun listModels(params: GenParams): List<String>                // blocking
    fun stream(params: GenParams, history: List<ChatMessage>, userText: String, images: List<ImageData>): Flow<Ev>
    fun complete(params: GenParams, system: String, prompt: String): String   // blocking
    fun cancel()
    val isCancelled: Boolean
}
```
  `ChatViewModel.providerFor(p: Provider): ChatProvider`; `startStream(params, history, userText, images, assistant, idx)`; `fun prepareImages(p: Provider)` (Task 1 conversion over `messages` + `pendingImages` on Dispatchers.IO, skipped for Ollama). Missing key for Gemini/Claude → status `"<label> needs an API key (Config)"`, nothing sent. Stop cancels the active provider.
- [ ] **Step 1: Implement.** `OllamaClient : ChatProvider`; its `stream(params, history, text, images)` = existing `stream(params, buildBody(...))` (keep the body-based one `internal`). Existing `OllamaClientTest` must pass unchanged apart from Task 1 types.
- [ ] **Step 2: Commit** `Route chat through a ChatProvider interface`

### Task 4: Gemini

**Files:** Create `GeminiMapping.kt`, `GeminiClient.kt`; test `GeminiMappingTest.kt`

**Interfaces:**
- Produces: `object GeminiMapping { fun requestBody(params, history, userText, images): String; fun completeBody(params, system, prompt): String; fun parseChunk(json: String, st: GeminiState): List<Ev>; fun parseModels(json: String): Pair<List<String>, String?>; fun errorText(code: Int, body: String): String }`, `class GeminiState { var thinkOpen; val queries: MutableSet<String>; val sources: MutableSet<String> }`, `class GeminiClient(http: OkHttpClient) : ChatProvider`.
- [ ] **Step 1: Tests**

```kotlin
@Test fun requestBody_rolesSystemImagesConfigAndWeb() {
    val h = listOf(ChatMessage("system", content = "# S"), ChatMessage("user", content = "hi", images = listOf(ImageData("image/png", "AAA"))),
        ChatMessage("assistant", content = ""), ChatMessage("assistant", content = "hello"))
    val o = JSONObject(GeminiMapping.requestBody(GenParams(provider = "gemini", model = "g", temperature = "0.5", numPredict = "100", think = true, web = true), h, "next", emptyList()))
    val c = o.getJSONArray("contents")
    assertEquals(listOf("user", "model", "user"), (0 until c.length()).map { c.getJSONObject(it).getString("role") })
    assertEquals("AAA", c.getJSONObject(0).getJSONArray("parts").getJSONObject(1).getJSONObject("inlineData").getString("data"))
    assertEquals("# S", o.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
    val gc = o.getJSONObject("generationConfig")
    assertEquals(0.5, gc.getDouble("temperature"), 0.0); assertEquals(100, gc.getInt("maxOutputTokens"))
    assertTrue(gc.getJSONObject("thinkingConfig").getBoolean("includeThoughts"))
    assertTrue(o.getJSONArray("tools").getJSONObject(0).has("google_search"))
}
@Test fun parseChunk_thoughtTextQueriesSourcesOnce() {
    val st = GeminiState()
    val chunk = """{"candidates":[{"content":{"parts":[{"text":"hm","thought":true},{"text":"Hi"}]},
      "groundingMetadata":{"webSearchQueries":["q1"],"groundingChunks":[{"web":{"uri":"https://a.b","title":"A"}}]}}]}"""
    val ev1 = GeminiMapping.parseChunk(chunk, st); val ev2 = GeminiMapping.parseChunk(chunk, st)
    assertTrue(ev1.contains(Ev.Think("hm"))); assertTrue(ev1.contains(Ev.Content("Hi")))
    assertTrue(ev1.contains(Ev.Activity("🔎 searching: q1"))); assertTrue(ev1.contains(Ev.Activity("🔗 A — https://a.b")))
    assertFalse(ev2.any { it is Ev.Activity })
}
@Test fun parseChunk_blockedPromptIsError() {
    val ev = GeminiMapping.parseChunk("""{"promptFeedback":{"blockReason":"SAFETY"}}""", GeminiState())
    assertTrue(ev.single() is Ev.Err)
}
@Test fun parseModels_onlyGenerateContentStripped() {
    val (names, next) = GeminiMapping.parseModels("""{"models":[{"name":"models/gemini-3.8-flash","supportedGenerationMethods":["generateContent"]},
      {"name":"models/embed","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"t"}""")
    assertEquals(listOf("gemini-3.8-flash"), names); assertEquals("t", next)
}
```
- [ ] **Step 2: Implement.** Roles: user → `user`, assistant → `model`; skip empty assistant turns; merge consecutive same-role turns into one content (parts concatenated); system messages → `systemInstruction`. Think events follow Ollama's ThinkStart/Think/ThinkEnd order. SSE: read lines, handle `data: ` lines. `listModels` follows `nextPageToken` (max 5 pages). `complete` = non-stream `:generateContent`, non-thought text parts joined. Errors: `[Error]`-ready text `HTTP <code>: <error.message>`.
- [ ] **Step 3: Commit** `Add Gemini provider`

### Task 5: Claude

**Files:** Modify `app/build.gradle` (dependency, packaging excludes if CI needs them); create `ClaudeMapping.kt`, `ClaudeClient.kt`; test `ClaudeMappingTest.kt`

**Interfaces:**
- Produces: `object ClaudeMapping { const val DEFAULT_MAX_TOKENS = 32000L; fun maxTokens(params): Long; fun supportsFallback(model: String): Boolean; fun turns(history, userText, images): List<ClaudeTurn>; fun systemText(history): String?; fun refusalText(category: String?): String }`, `data class ClaudeTurn(val role: String, val text: String, val images: List<ImageData>)`, `class ClaudeStreamState` with `fun onBlockStart(type: String, toolName: String?, inputJson: String?): List<Ev>`, `fun onTextDelta(t: String): List<Ev>`, `fun onThinkingDelta(t: String): List<Ev>`, `fun onSearchResult(title: String, url: String): List<Ev>`, `fun onBlockStop(): List<Ev>`; `class ClaudeClient : ChatProvider`.
- [ ] **Step 1: Tests**

```kotlin
@Test fun maxTokens_defaultsWhenEmptyOrBad() {
    assertEquals(32000L, ClaudeMapping.maxTokens(GenParams(numPredict = "")))
    assertEquals(32000L, ClaudeMapping.maxTokens(GenParams(numPredict = "abc")))
    assertEquals(500L, ClaudeMapping.maxTokens(GenParams(numPredict = "500")))
}
@Test fun supportsFallback_list() {
    assertTrue(ClaudeMapping.supportsFallback("claude-opus-5-5")); assertFalse(ClaudeMapping.supportsFallback("claude-haiku-5-5"))
}
@Test fun turns_skipEmptyAssistantAndSystem_mergeSameRole() {
    val t = ClaudeMapping.turns(listOf(ChatMessage("system", content = "# S"), ChatMessage("user", content = "a"),
        ChatMessage("assistant", content = ""), ChatMessage("user", content = "b")), "c", emptyList())
    assertEquals(1, t.size); assertEquals("a\n\nb\n\nc", t[0].text)
    assertEquals("# S", ClaudeMapping.systemText(listOf(ChatMessage("system", content = "# S"))))
}
@Test fun streamState_searchActivityAndThinkingOrder() {
    val s = ClaudeStreamState()
    assertEquals(listOf(Ev.Activity("🔎 searching: kotlin")), s.onBlockStart("server_tool_use", "web_search", """{"query":"kotlin"}"""))
    assertEquals(listOf(Ev.Activity("🔗 K — https://k.org")), s.onSearchResult("K", "https://k.org"))
    s.onBlockStart("thinking", null, null)
    assertEquals(listOf(Ev.ThinkStart, Ev.Think("x")), s.onThinkingDelta("x"))
    assertEquals(listOf(Ev.ThinkEnd), s.onBlockStop())
}
```
- [ ] **Step 2: Implement `ClaudeClient`** with `AnthropicOkHttpClient.builder().apiKey(key).build()` (rebuilt when the key changes). Use the **beta** messages endpoint so fallbacks can be set: `.fallbacksDefault()` + `.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)` only when `supportsFallback(model)`. Think on → adaptive thinking `display = SUMMARIZED`; off → no `thinking`. Web → web search tool `20260318`. `system` from `systemText`. Stream with `createStreaming`; keep the `StreamResponse` so `cancel()` closes it; feed events into `ClaudeStreamState`; accumulate the message for `pause_turn` (append it as an assistant turn and resend, ≤ 3). `stop_reason == refusal` → `Ev.Err(refusalText(category))`. `listModels` = `client.models().list()` ids. `complete` = non-streaming create, `max_tokens` 16000, text blocks joined. SDK type names come from the SDK; a wrong name is fixed from the CI compiler error.
- [ ] **Step 3: Commit** `Add Claude provider`

### Task 6: Config UI, model list per provider, GitHub summary model, README

**Files:** Modify `MainActivity.kt` (showConfig, loadModels, setupModelInput, showGitHub, send/sendSummary), `README.md`

- [ ] **Step 1: Config dialog.** Provider `Spinner` first (Ollama, Gemini, Claude). API key field shows the selected provider's key; switching the spinner stores the edited key in a local copy and shows the other. Host + Endpoint rows `GONE` unless Ollama. OK: save params; if provider changed, `model` = `SecureStore.modelFor(provider)`, reload models, keep the chat.
- [ ] **Step 2: Models.** `loadModels` uses `vm.providerFor(provider).listModels(params)`; empty → `provider.presets`. Selecting/typing a model saves via `SecureStore.saveModel`.
- [ ] **Step 3: GitHub dialog** Summary model reads/writes the current provider's (`loadGitHub(ctx, provider)` / `saveGitHub(ctx, provider, cfg)`), hint `"empty = current <label> model"`.
- [ ] **Step 4: README** (Russian): provider section (where to get a Gemini key — Google AI Studio; Claude key — Claude Console, billed per use, not covered by claude.ai plans), Parameters table column "used by", Web per provider, refusal fallback note for Claude, troubleshooting rows (`<Provider> needs an API key`, HTTP 401/403/429 per provider).
- [ ] **Step 5: Commit** `Add provider choice to Config`; push; CI green; device test: one chat + Web + Think + image + SendG per provider.
