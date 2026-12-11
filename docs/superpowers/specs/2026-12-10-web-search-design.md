# Web search for models + clickable links — design

Date: 2026-12-10

## Intent
Let the chat model go to the internet when a question needs it (current events,
recent releases, facts it doesn't know), and answer from what it found. For
ordinary questions it answers directly. Links in the chat must be tappable and
open in the phone's browser.

## Goals
- A **Web** switch next to Stream / Think / History. When on, the model *may*
  search and read pages; the model decides when.
- The user can see when the model went online: a small activity line in the
  reply, e.g. `🔎 searching: kotlin 2.2 release date`, `🌐 reading: https://…`.
- URLs in replies (and in thinking text) are clickable and open the browser.

## Non-goals
- No in-app browser, no search-results UI of its own.
- No support for `/api/generate` (tools exist only on `/api/chat`).
- No other search provider.

## Anti-goals
- Searching on every message (slow, wasteful) — the model chooses.
- Breaking long-press text selection in the chat.
- Endless tool loops.

## Approaches considered
1. **Model calls tools (chosen).** Send `web_search` / `web_fetch` tool
   definitions in `/api/chat`; when the reply contains `tool_calls`, the app
   runs them against Ollama's web API and continues the conversation.
   Needs a tool-capable model (gpt-oss, qwen3, …) and `/api/chat`.
2. Always search first and paste results into the prompt — works with any model
   but searches even for "hi"; rejected.
3. Third-party search (Brave, SearXNG) — extra account/server, no gain; rejected.

User picked 1.

## Design
- **Ollama web API**: `POST https://ollama.com/api/web_search`
  `{query, max_results}` and `POST https://ollama.com/api/web_fetch` `{url}`,
  with `Authorization: Bearer <API key>` (the key already stored in Options).
  Always ollama.com, even when chatting with a local host.
- **Tool loop** (in `OllamaClient`): stream as today; collect any
  `message.tool_calls`. If there were tool calls: append the assistant message
  (with its tool_calls) and one `{"role":"tool","tool_name":…,"content":…}`
  per call to the request's messages, emit an activity event, and POST again.
  Stop after at most 5 tool rounds (then a final request without tools).
- **UI**: `Ev.Activity(text)` events; `ChatMessage.activity` holds those lines,
  shown in a small grey line above the reply content.
- **Links**: content and thinking TextViews get URL linkification; tapping a
  link opens it with `ACTION_VIEW`. Text stays selectable by long-press.

## Builder's calls (Claude's, correctable)
- Web switch defaults **off** and, like the other switches, is not persisted.
- Tool results are cut to ~8,000 characters each so they fit the context.
- Searches return 5 results.
- Only the final answer goes into chat history for later turns; the
  intermediate tool messages are not re-sent on the next question.
- Activity lines are not sent back to the model and are included in
  "Save chat".
- Errors: no API key → the tool returns an error text to the model and the
  status bar says "Web search needs an API key (Options)". Model without tool
  support → Ollama's error is shown as usual (turn Web off). Web on with
  `/api/generate` → status note, request sent without tools.
- Markdown links `[title](https://…)`: the URL part becomes tappable (no
  markdown rendering added).
