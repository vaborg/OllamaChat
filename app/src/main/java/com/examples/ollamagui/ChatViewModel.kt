package com.examples.ollamagui

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the ViewModel tells the current Activity. Null between an Activity
 *  being destroyed and its replacement attaching (rotation, dark mode, …). */
interface ChatUi {
    fun messageChanged(index: Int)
    fun statusChanged(text: String)
    fun busyChanged(busy: Boolean)
}

/** Chat state and the running request. Survives configuration changes, so a
 *  rotation keeps the transcript and the reply keeps streaming. When the screen
 *  is closed for good, onCleared() aborts the HTTP call. */
class ChatViewModel : ViewModel() {

    val client = OllamaClient()
    val messages = ArrayList<ChatMessage>()
    val pendingImages = ArrayList<String>()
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
    }
}
