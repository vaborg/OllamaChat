# GitHub summaries (SendG / LoadG) — design

## Intent
Wrap up a conversation as a Markdown summary of its important results, save it
to a GitHub repo and start clean; later pull the latest summary back in so the
next conversation continues from it.

## Goals
- **SendG**: the chosen model summarizes the chat window → Markdown file pushed
  to GitHub, commit message = 3-word title → chat window cleared.
- **LoadG**: fetch the newest summary → start a chat with it as background.
- **⋮ → GitHub…** dialog: login, token, repo, summary model.
- Compact top row: `[SendG] [LoadG]   [ model ▾ ] [↻]`, model box + ↻ right-aligned.

## Non-goals / anti-goals
- No git clone/sync, no branches, no editing/deleting summaries in the app.
- Never clear the chat unless GitHub confirmed the save.
- Never store the GitHub token unencrypted (same rule as the Ollama key).

## Approaches
1. **GitHub REST API over the existing OkHttp** — *chosen*: no new dependency,
   three calls (put file, list folder, read file).
2. JGit library — real git, but several MB and far more than needed.
3. Android share sheet to the GitHub app — no token, but no auto push, no LoadG.

## Design
**Storage in the repo** (decided): one new file per SendG in `summaries/`,
named `YYYY-MM-DD_HHMMSS_<title-slug>.md`, on the repo's default branch.
LoadG takes the file with the greatest name. File content:
```
# <Title>

_<date time> · model <summary model>_

<summary markdown>
```

**GitHub dialog** (⋮ → GitHub…): Login (GitHub user name), Token (fine-grained
personal access token, *Contents: Read and write* on the repo), Repo (editable
dropdown `owner/name`; ↻ fills it from `GET /user/repos`; a bare `name` means
`<login>/name`), Summary model (editable dropdown of the chat model list; empty =
the current chat model). Saved via SecureStore; token only when encryption works.

**SendG**: disabled while a reply streams; empty chat → "Nothing to summarize".
Transcript = user/assistant text of the window (plus a loaded summary, so
summaries accumulate); thinking, web activity and errors left out; images noted
as "[N image(s)]". One non-streaming `/api/chat` call (think off, no tools) to
the Ollama host with a prompt asking for:
```
TITLE: <exactly three words>
<markdown: key results, decisions, facts, open questions, next steps>
```
The title is cleaned to 3 words (fallback "Chat summary update"). Then
`PUT /repos/{repo}/contents/summaries/<file>` with base64 content and the
title as commit message. On success: clear chat, status "Saved <file>".
On any failure: status shows the error, chat untouched.

**LoadG**: disabled while streaming. `GET /repos/{repo}/contents/summaries`,
newest `.md` by name, then read it (raw). If the chat is not empty, ask
"Replace current chat?". The chat then holds one block **📄 Summary: <title>**
(tap to expand), role `system`: sent to the model as a system message in every
request (even with History off; as `system` on `/api/generate`), never as a
user turn.

**Errors** (status line): no token/repo → "Set up GitHub (⋮ → GitHub…)";
401 → bad token; 404 → repo not found or no access; no `summaries/` → "No
summaries yet".

**Code layout**: `GitHubClient.kt` (HTTP), `Summary.kt` (pure helpers: prompt,
transcript, title/body parsing, slug, file name, newest pick, PUT body) with
JVM unit tests; dialog + buttons in `MainActivity`; work runs in
`ChatViewModel` so rotation doesn't interrupt it. README: GitHub section in
Russian, including how to create the token.

## Left to the builder
Exact prompt wording, dialog layout details, button styling.
