# Providers: Ollama, Gemini, Claude — design

## Intent
Use models from Google (Gemini) and Anthropic (Claude) in the same app, not only
Ollama. The user picks a provider in ⋮ → Config; everything else keeps working
the same way: API key, model dropdown + ↻, streaming replies, Think, History,
images, Web search, Copy/Save, SendG/LoadG summaries.

## Goals
- Config gets **Provider: Ollama / Gemini / Claude**.
- One API key **per provider**, all kept (switching provider doesn't lose keys).
- Model dropdown + ↻ list the current provider's models; the chosen model is
  remembered **per provider**.
- Streaming chat, Think, History, images, loaded summary (system) work with all three.
- **Web** uses each provider's own search: Ollama `web_search`/`web_fetch`
  tools (today), Gemini Google Search grounding, Claude server-side `web_search`.
- SendG/LoadG unchanged; the summary is written by the current provider.

## Non-goals / anti-goals
- No mixing providers in one request (e.g. Claude chat + Gemini summary).
- No OpenAI or other providers; no Vertex/Bedrock; no Claude/Gemini file uploads.
- Never store any API key unencrypted (existing SecureStore rule).
- Ollama behaviour must not change (regression = failure).

## Approaches (decided: 1)
1. **Claude via the official Anthropic Java SDK (`com.anthropic:anthropic-java`),
   Gemini via REST over the existing OkHttp** — chosen: typed, maintained Claude
   client; Google's Java SDK is server-oriented (Android → Firebase), REST is small.
   Cost: +2–4 MB APK, Android compatibility proven only by CI/device.
2. Both over raw HTTP — no deps, but hand-maintained Claude streaming.
3. Both via official SDKs — heavier, Google SDK not Android-oriented.

## Design

### Settings
- `GenParams.provider`: `"ollama" | "gemini" | "claude"` (default `ollama`).
- Keys: existing `apiKey` (Ollama) + `geminiKey` + `claudeKey`; model per
  provider (`model` becomes the current provider's model; stored as
  `model_ollama`, `model_gemini`, `model_claude`, migrating the old `model`
  key to `model_ollama`).
- Config dialog: **Provider** spinner first. **API key** field shows/edits the
  selected provider's key (switching the spinner swaps the field). **Host** and
  **Endpoint** shown only for Ollama.
- Parameters dialog unchanged; fields a provider doesn't use are ignored
  (README table says which).

### Provider layer
`interface ChatProvider` (new) with
`listModels(params): List<String>`, `stream(params, history, userText, images): Flow<Ev>`,
`complete(params, system, prompt): String`, `cancel()`, `isCancelled`.
Implementations: `OllamaClient` (existing behaviour, adapted to the interface),
`GeminiClient` (REST), `ClaudeClient` (SDK). The ViewModel picks one by
`params.provider`. The existing `Ev` events (Think/Content/Activity/Done/Err)
are the common output, so the UI doesn't change.

### Images
Attachments keep their MIME type: `ChatMessage.images` / `pendingImages` become
`List<ImageData(mime, base64)>`; MIME from `ContentResolver.getType`, default
`image/jpeg`. Ollama still sends only the base64.

### Mapping per provider
| | Ollama | Gemini (REST) | Claude (SDK) |
|---|---|---|---|
| Endpoint | today | `POST https://generativelanguage.googleapis.com/v1beta/models/{model}:streamGenerateContent?alt=sse`, header `x-goog-api-key` | `client.messages().createStreaming(...)` |
| Models | `/api/tags` | `GET /v1beta/models` → names with `generateContent` in `supportedGenerationMethods`, `models/` stripped | `client.models().list()` |
| History roles | user/assistant | `user` / `model` in `contents` | user/assistant |
| Summary (system) | system message | `systemInstruction` | `system` |
| Images | `images` | `inlineData {mimeType, data}` part | base64 image block (JPEG/PNG/GIF/WebP) |
| Think on | `think: true` | `thinkingConfig.includeThoughts: true` → parts with `thought: true` | adaptive thinking with `display: summarized` → thinking deltas |
| Think off | omitted | includeThoughts false | thinking not sent (models think anyway; nothing shown) |
| temperature/top_p/seed | sent | `temperature`/`topP`/`seed` | **not sent** (current Claude models reject them) |
| num_predict | sent | `maxOutputTokens` | `max_tokens` (empty → 32000) |
| num_ctx / keep_alive / Host / Endpoint | sent | ignored | ignored |
| Web | today's tool loop | `tools: [{"google_search": {}}]`; activity lines from `groundingMetadata.webSearchQueries`; sources list appended | server tool `web_search_20260318`; activity line per `server_tool_use` query; `pause_turn` resumed (≤ 3) |
| Errors | today | HTTP code + `error.message`; `promptFeedback.blockReason` | SDK exceptions → `[Error] …`; `stop_reason: refusal` → `[Error] refused (<category>)` |

Claude requests also send the **server-side refusal fallback**
(`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`) for models
that support it (Fable 5.2/5.1, Opus 5.5/5, Sonnet 5.5), per Anthropic's
guidance; it is noted in the README.

**Presets** when a model list can't be loaded — Gemini: `gemini-3.8-flash`,
`gemini-3.6-flash`, `gemini-3.1-pro-preview`; Claude: `claude-opus-5-5`,
`claude-sonnet-5-5`, `claude-haiku-5-5`, `claude-fable-5-2`.

### Calls made after the builder check (author's calls, check them)
- **Images for Claude/Gemini**: at send time, an image that is not
  JPEG/PNG/GIF/WebP (e.g. HEIC) or is larger than 3.5 MB is re-encoded to JPEG
  (quality 85) with the long side ≤ 1568 px; the converted copy is what the
  message keeps, so History resends a safe image. Ollama attachments are
  untouched.
- **Switching provider keeps the open chat**: earlier turns are resent as plain
  text (plus images, converted as above when needed); a loaded summary stays.
- **Web sources** (Gemini grounding chunks, Claude search results) go into the
  activity lines (`🔗 <title> — <url>`), not into the reply text — so they are
  shown but not resent to the model and not fed to SendG; same look for both.

### Summaries
`ChatViewModel.sendSummary` uses the current provider's `complete()`. The
GitHub dialog's **Summary model** is stored per provider (empty = current chat
model); its dropdown lists the current provider's models.

### Errors the user sees
Missing key → status `"<Provider> needs an API key (Config)"`. HTTP 401/403 →
`[Error] HTTP 401: <message>`; README troubleshooting rows per provider.

## Constraints
- New dependency: `com.anthropic:anthropic-java` (version from Anthropic's docs,
  3.19.0 at time of writing); may need `packaging { resources.excludes }` for
  duplicate `META-INF` files. No other new deps.
- minSdk 30, JDK 17, AGP 8.2.2 / Gradle 8.2 unchanged (CI pins them).
- **SDK fallback allowed (user decision)**: if the Anthropic SDK compiles but
  fails on a device, or grows the APK by more than ~5 MB, Claude switches to
  plain HTTP over OkHttp; the user is told why. So the Claude request/response
  mapping is kept apart from the SDK calls (pure, JVM-tested functions).
- No local build: CI compiles and runs unit tests; device test for streaming.
- Gemini REST details not fully confirmed from docs (alt=sse, header name,
  `google_search` vs `googleSearch`); verify on first device run.

## Left to the builder
Exact class split inside the SDK calls, UI copy, how sources are formatted,
unit-test split (pure request/response mapping must be JVM-testable).
