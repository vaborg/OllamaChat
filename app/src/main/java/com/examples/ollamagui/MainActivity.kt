package com.examples.ollamagui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.examples.ollamagui.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val client = OllamaClient()

    private val messages = ArrayList<ChatMessage>()
    private lateinit var adapter: ChatAdapter

    private val params = GenParams()
    private val pendingImages = ArrayList<String>()
    private var pendingSaveText = ""

    private var streamJob: Job? = null
    private var busy = false

    // Suggestions shown when /api/tags returns nothing (typical for the cloud
    // host). The field stays editable, so edit these or type any current name
    // from the Ollama cloud models page.
    private val cloudPresets = listOf(
        "gpt-oss:120b",
        "gpt-oss:20b",
        "qwen3-vl:235b-cloud",
        "glm-5:cloud",
        "deepseek-v3.1:671b-cloud"
    )

    // ---- activity-result launchers (registered before STARTED) -------------

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@registerForActivityResult
                pendingImages.add(Base64.encodeToString(bytes, Base64.NO_WRAP))
                setStatus("${pendingImages.size} image(s) attached")
            } catch (e: Exception) {
                setStatus("Attach failed: ${e.message}")
            }
        }

    private val createDoc =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(pendingSaveText.toByteArray())
                }
                setStatus("Chat saved")
            } catch (e: Exception) {
                setStatus("Save failed: ${e.message}")
            }
        }

    // ------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = ChatAdapter(messages)
        binding.chatList.layoutManager = LinearLayoutManager(this)
        binding.chatList.adapter = adapter

        // restore persisted settings
        params.apiKey = SecureStore.get(this, SecureStore.KEY_API, params.apiKey)
        params.host = SecureStore.get(this, SecureStore.KEY_HOST, params.host)
        params.model = SecureStore.get(this, SecureStore.KEY_MODEL, params.model)

        binding.hostEdit.setText(params.host)
        binding.streamSwitch.isChecked = params.stream
        binding.thinkSwitch.isChecked = params.think
        binding.historySwitch.isChecked = params.history

        setupModelInput()
        if (params.model.isNotEmpty()) binding.modelInput.setText(params.model)

        binding.refreshBtn.setOnClickListener { loadModels() }
        binding.sendBtn.setOnClickListener { send() }
        binding.stopBtn.setOnClickListener { stop() }
        binding.stopBtn.isEnabled = false

        loadModels()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_options -> showOptions()
            R.id.action_attach -> pickImage.launch("image/*")
            R.id.action_new -> newChat()
            R.id.action_copy -> copyReply()
            R.id.action_save -> saveChat()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---- model field -------------------------------------------------------

    private fun setupModelInput() {
        binding.modelInput.threshold = 1
        binding.modelInput.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, cloudPresets)
        )
        binding.modelInput.setOnClickListener { binding.modelInput.showDropDown() }
    }

    private fun loadModels() {
        params.host = binding.hostEdit.text.toString().trim().ifEmpty { params.host }
        setStatus("Loading models\u2026")
        lifecycleScope.launch {
            val list = try {
                withContext(Dispatchers.IO) { client.listModels(params.host, params.apiKey) }
            } catch (e: Exception) {
                emptyList()
            }
            val suggestions = if (list.isEmpty()) cloudPresets else list
            binding.modelInput.setAdapter(
                ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, suggestions)
            )
            setStatus(
                if (list.isEmpty()) "No list from host \u2014 type a model (presets available)"
                else "${list.size} model(s)"
            )
        }
    }

    // ---- send / stream -----------------------------------------------------

    private fun send() {
        if (busy) return
        val text = binding.inputEdit.text.toString().trim()
        if (text.isEmpty() && pendingImages.isEmpty()) {
            setStatus("Type a message first")
            return
        }
        val model = binding.modelInput.text.toString().trim()
        if (model.isEmpty()) {
            setStatus("Enter a model name")
            return
        }

        params.host = binding.hostEdit.text.toString().trim().ifEmpty { params.host }
        params.model = model
        params.stream = binding.streamSwitch.isChecked
        params.think = binding.thinkSwitch.isChecked
        params.history = binding.historySwitch.isChecked
        params.web = binding.webSwitch.isChecked

        SecureStore.put(this, SecureStore.KEY_HOST, params.host)
        SecureStore.put(this, SecureStore.KEY_MODEL, params.model)

        val history = messages.toList()
        val images = pendingImages.toList()
        val body = client.buildBody(params, history, text, images)

        val shown = if (images.isEmpty()) text
        else (if (text.isEmpty()) "" else "$text\n") + "[${images.size} image(s) attached]"
        messages.add(ChatMessage("user", content = shown))
        val assistant = ChatMessage("assistant", streaming = true)
        if (params.web && params.endpoint != "/api/chat") {
            assistant.activity = WEB_NEEDS_CHAT   // sent without tools
        }
        messages.add(assistant)
        val idx = messages.size - 1          // stable while streaming (no other edits)
        adapter.notifyItemRangeInserted(idx - 1, 2)
        scrollToEnd()

        binding.inputEdit.setText("")
        pendingImages.clear()
        setBusy(true)

        streamJob = lifecycleScope.launch {
            try {
                // Snapshot: the Options dialog may edit `params` while a
                // multi-round web search is still running.
                client.stream(params.copy(), body).collect { ev ->
                    when (ev) {
                        is Ev.ThinkStart -> assistant.expanded = true
                        is Ev.Think -> {
                            assistant.thinking += ev.text
                            adapter.notifyItemChanged(idx)
                            scrollToEnd()
                        }
                        is Ev.ThinkEnd -> {
                            assistant.expanded = false
                            adapter.notifyItemChanged(idx)
                        }
                        is Ev.Content -> {
                            assistant.content += ev.text
                            adapter.notifyItemChanged(idx)
                            scrollToEnd()
                        }
                        is Ev.Activity -> {
                            assistant.activity +=
                                (if (assistant.activity.isEmpty()) "" else "\n") + ev.text
                            adapter.notifyItemChanged(idx)
                            setStatus(ev.text)
                            scrollToEnd()
                        }
                        is Ev.Done -> setStatus(ev.status)
                        is Ev.Err -> {
                            assistant.content +=
                                (if (assistant.content.isEmpty()) "" else "\n") +
                                        "[Error] ${ev.message}"
                            adapter.notifyItemChanged(idx)
                            setStatus("Error")
                        }
                    }
                }
            } finally {
                assistant.streaming = false
                adapter.notifyItemChanged(idx)
                setBusy(false)
            }
        }
    }

    private fun stop() {
        client.cancel()
        setStatus("Stopping\u2026")
    }

    // ---- menu actions ------------------------------------------------------

    private fun newChat() {
        if (busy) {
            setStatus("Stop the running request first")
            return
        }
        val n = messages.size
        messages.clear()
        pendingImages.clear()
        adapter.notifyItemRangeRemoved(0, n)
        setStatus("New chat")
    }

    private fun copyReply() {
        val last = messages.lastOrNull { it.role == "assistant" && it.content.isNotEmpty() }
        if (last == null) {
            setStatus("No reply yet")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("reply", last.content))
        setStatus("Reply copied")
    }

    private fun saveChat() {
        if (messages.isEmpty()) {
            setStatus("Nothing to save")
            return
        }
        val sb = StringBuilder()
        for (m in messages) {
            sb.append(if (m.role == "user") "You:\n" else "Assistant:\n")
            if (m.activity.isNotEmpty()) sb.append(m.activity).append("\n")
            if (m.thinking.isNotEmpty()) {
                sb.append("[thinking]\n").append(m.thinking).append("\n[/thinking]\n")
            }
            sb.append(m.content).append("\n\n")
        }
        pendingSaveText = sb.toString()
        createDoc.launch("chat.txt")
    }

    // ---- options dialog (API key, endpoint, sampling knobs) ----------------

    private fun showOptions() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val key = EditText(this).apply {
            setText(params.apiKey)
            hint = "Bearer key for cloud (ollama.com)"
            isSingleLine = true
        }
        root.addView(labeled("API key", key))

        val endpoint = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("/api/chat", "/api/generate")
            )
            setSelection(if (params.endpoint == "/api/generate") 1 else 0)
        }
        root.addView(labeled("Endpoint", endpoint))

        val temp = numberField(params.temperature)
        val topP = numberField(params.topP)
        val ctx = numberField(params.numCtx)
        val npred = numberField(params.numPredict)
        val seed = numberField(params.seed)
        val keep = numberField(params.keepAlive)
        root.addView(labeled("temperature", temp))
        root.addView(labeled("top_p", topP))
        root.addView(labeled("num_ctx", ctx))
        root.addView(labeled("num_predict", npred))
        root.addView(labeled("seed", seed))
        root.addView(labeled("keep_alive (e.g. 5m)", keep))

        val scroll = ScrollView(this).apply { addView(root) }

        AlertDialog.Builder(this)
            .setTitle("Options")
            .setView(scroll)
            .setPositiveButton("OK") { _, _ ->
                params.apiKey = key.text.toString().trim()
                SecureStore.put(this, SecureStore.KEY_API, params.apiKey)
                params.endpoint =
                    if (endpoint.selectedItemPosition == 1) "/api/generate" else "/api/chat"
                params.temperature = temp.text.toString()
                params.topP = topP.text.toString()
                params.numCtx = ctx.text.toString()
                params.numPredict = npred.text.toString()
                params.seed = seed.text.toString()
                params.keepAlive = keep.text.toString()
                setStatus("Options saved")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun labeled(label: String, view: View): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(this).apply { text = label })
        box.addView(view)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(8)
        box.layoutParams = lp
        return box
    }

    private fun numberField(initial: String): EditText =
        EditText(this).apply {
            setText(initial)
            isSingleLine = true
        }

    // ---- helpers -----------------------------------------------------------

    private fun setBusy(b: Boolean) {
        busy = b
        binding.sendBtn.isEnabled = !b
        binding.stopBtn.isEnabled = b
    }

    private fun setStatus(s: String) {
        binding.statusText.text = s
    }

    private fun scrollToEnd() {
        if (messages.isNotEmpty()) binding.chatList.scrollToPosition(messages.size - 1)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val WEB_NEEDS_CHAT = "Web search needs /api/chat (Options)"
    }
}
