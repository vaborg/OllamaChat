package com.examples.ollamagui

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDateTime

/** What the ViewModel tells the current Activity. Null between an Activity
 *  being destroyed and its replacement attaching (rotation, dark mode, …). */
interface ChatUi {
    fun messageChanged(index: Int)
    fun statusChanged(text: String)
    fun busyChanged(busy: Boolean)
    fun chatReplaced()   // messages list cleared or swapped wholesale
}

/** Chat state and the running request. Survives configuration changes, so a
 *  rotation keeps the transcript and the reply keeps streaming. When the screen
 *  is closed for good, onCleared() aborts the HTTP call. */
class ChatViewModel : ViewModel() {

    val client = OllamaClient()
    val github = GitHubClient()
    val messages = ArrayList<ChatMessage>()
    val pendingImages = ArrayList<ImageData>()
    var pendingSaveText = ""

    var modelChoices: List<String> = emptyList()
    var modelsLoaded = false
    var warnedPlainStore = false

    var status = "Ready"
        private set
    var busy = false
        private set

    var ui: ChatUi? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null

    fun setStatus(s: String) {
        status = s
        ui?.statusChanged(s)
    }

    private fun setBusy(b: Boolean) {
        busy = b
        ui?.busyChanged(b)
    }

    /** Stream the reply into [assistant] (at [idx] in [messages]). */
    fun startStream(params: GenParams, body: String, assistant: ChatMessage, idx: Int) {
        setBusy(true)
        scope.launch {
            try {
                client.stream(params, body).collect { ev ->
                    when (ev) {
                        is Ev.ThinkStart -> assistant.expanded = true
                        is Ev.Think -> {
                            assistant.thinking += ev.text
                            scheduleRefresh(idx)
                        }
                        is Ev.ThinkEnd -> {
                            assistant.expanded = false
                            refreshNow(idx)
                        }
                        is Ev.Content -> {
                            assistant.content += ev.text
                            scheduleRefresh(idx)
                        }
                        is Ev.Activity -> {
                            assistant.activity +=
                                (if (assistant.activity.isEmpty()) "" else "\n") + ev.text
                            refreshNow(idx)
                            setStatus(ev.text)
                        }
                        is Ev.Done -> setStatus(ev.status)
                        is Ev.Err -> {
                            assistant.error +=
                                (if (assistant.error.isEmpty()) "" else "\n") +
                                        "[Error] ${ev.message}"
                            refreshNow(idx)
                            setStatus("Error")
                        }
                    }
                }
            } finally {
                assistant.streaming = false
                refreshNow(idx)
                setBusy(false)
            }
        }
    }

    // ---- GitHub summaries (SendG / LoadG) -----------------------------------

    /** Null if login/repo/token are missing (status already set). */
    private fun checkGitHub(gh: GitHubConfig): GitHubConfig? {
        if (gh.token.isBlank() || GitHubClient.fullRepo(gh.login, gh.repo) == null) {
            setStatus(GITHUB_SETUP)
            return null
        }
        return gh.copy()
    }

    /** Summarize the chat with the summary model, save it to GitHub as
     *  summaries/<time>_<title>.md (commit message = title) and, only once
     *  GitHub confirmed, clear the chat. */
    fun sendSummary(params: GenParams, gh: GitHubConfig) {
        if (busy) return
        if (messages.none { it.content.isNotBlank() || it.images.isNotEmpty() }) {
            setStatus("Nothing to summarize")
            return
        }
        val cfg = checkGitHub(gh) ?: return
        val model = cfg.model.trim().ifEmpty { params.model }
        val prompt = Summary.prompt(Summary.transcript(messages))
        setBusy(true)
        setStatus("Summarizing…")
        scope.launch {
            var summarizing = true   // only this phase can be stopped with Stop
            try {
                val reply = withContext(Dispatchers.IO) {
                    client.complete(
                        params.copy(model = model, stream = false, think = false),
                        Summary.INSTRUCTIONS, prompt
                    )
                }
                summarizing = false
                val parsed = Summary.parse(reply)
                if (parsed.body.isBlank()) throw IOException("The model returned an empty summary")
                val now = LocalDateTime.now()
                val name = Summary.fileName(parsed.title, now)
                setStatus("Saving to GitHub…")
                withContext(Dispatchers.IO) {
                    github.putFile(
                        cfg, "${Summary.DIR}/$name",
                        Summary.fileContent(parsed.title, model, now, parsed.body),
                        parsed.title
                    )
                }
                messages.clear()
                pendingImages.clear()
                ui?.chatReplaced()
                setStatus("Saved $name")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus(failText(e, stoppable = summarizing))
            } finally {
                setBusy(false)
            }
        }
    }

    /** Replace the chat with the newest summary from GitHub, as a system
     *  message (background for the next conversation). */
    fun loadSummary(gh: GitHubConfig) {
        if (busy) return
        val cfg = checkGitHub(gh) ?: return
        setBusy(true)
        setStatus("Loading summary…")
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val name = Summary.newest(github.listDir(cfg, Summary.DIR))
                    name?.let { it to github.readFile(cfg, "${Summary.DIR}/$it") }
                }
                if (loaded == null) {
                    setStatus("No summaries yet")
                } else {
                    messages.clear()
                    pendingImages.clear()
                    messages.add(ChatMessage("system", content = loaded.second))
                    ui?.chatReplaced()
                    setStatus("Loaded ${loaded.first}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus(failText(e))
            } finally {
                setBusy(false)
            }
        }
    }

    /** [stoppable]: the failure came from the Ollama call, which Stop can
     *  abort. Elsewhere a Stop pressed earlier must not mask a real error. */
    private fun failText(e: Exception, stoppable: Boolean = false): String =
        if (e is GitHubException) e.message ?: "GitHub error"
        else if (stoppable && e is IOException && client.isCancelled) "Stopped"
        else "Error: ${e.message ?: e.toString()}"

    /** Redraw at most every REFRESH_MS while tokens stream in: rebinding (and
     *  re-linkifying) the whole message on every token makes long replies lag. */
    private fun scheduleRefresh(idx: Int) {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            delay(REFRESH_MS)
            ui?.messageChanged(idx)
        }
    }

    private fun refreshNow(idx: Int) {
        refreshJob?.cancel()
        refreshJob = null
        ui?.messageChanged(idx)
    }

    override fun onCleared() {
        client.cancel()   // unblocks the OkHttp read; cancelling the coroutine alone would not
        scope.cancel()
        ui = null
    }

    companion object {
        private const val REFRESH_MS = 50L
        const val GITHUB_SETUP = "Set up GitHub (⋮ → GitHub…)"
    }
}
