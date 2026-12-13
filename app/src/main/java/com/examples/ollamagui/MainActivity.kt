package com.examples.ollamagui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Filter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.examples.ollamagui.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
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
    // host). The field stays editable, so pick from the dropdown or type any
    // current name from the Ollama cloud models page.
    private val cloudPresets = listOf(
        "gpt-oss:120b",
        "gpt-oss:20b",
        "qwen3-vl:235b-cloud",
        "glm-5:cloud",
        "deepseek-v3.1:671b-cloud"
    )
    private var modelChoices: List<String> = cloudPresets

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

        // restore all persisted settings
        SecureStore.load(this, params)

        setupModelInput()
        if (params.model.isNotEmpty()) binding.modelInput.setText(params.model, false)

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
            R.id.action_parameters -> showParameters()
            R.id.action_config -> showConfig()
            R.id.action_attach -> pickImage.launch("image/*")
            R.id.action_new -> newChat()
            R.id.action_copy -> copyReply()
            R.id.action_save -> saveChat()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---- model dropdown ----------------------------------------------------

    private fun setupModelInput() {
        modelChoices = cloudPresets
        binding.modelInput.setAdapter(UnfilteredAdapter(this, modelChoices))
        binding.modelInput.setOnItemClickListener { _, _, position, _ ->
            val selected = modelChoices.getOrNull(position).orEmpty()
            if (selected.isNotEmpty()) {
                params.model = selected
                SecureStore.put(this, SecureStore.KEY_MODEL, params.model)
            }
        }
    }

    private fun loadModels() {
        setStatus("Loading models\u2026")
        lifecycleScope.launch {
            val list = try {
                withContext(Dispatchers.IO) { client.listModels(params.host, params.apiKey) }
            } catch (e: Exception) {
                emptyList()
            }
            modelChoices = if (list.isEmpty()) cloudPresets else list
            val currentText = binding.modelInput.text?.toString().orEmpty()
            binding.modelInput.setAdapter(UnfilteredAdapter(this@MainActivity, modelChoices))
            if (binding.modelInput.text?.toString().orEmpty() != currentText) {
                binding.modelInput.setText(currentText, false)
            }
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
        val model = binding.modelInput.text?.toString()?.trim().orEmpty()
        if (model.isEmpty()) {
            setStatus("Enter a model name")
            return
        }

        params.model = model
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
                // Snapshot: Parameters/Config dialogs may edit `params` while a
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

    // ---- parameters dialog (switches + sampling knobs) ---------------------

    private fun showParameters() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val streamSw = switchRow("Stream", params.stream)
        val thinkSw = switchRow("Think", params.think)
        val historySw = switchRow("History", params.history)
        val webSw = switchRow("Web", params.web)
        root.addView(streamSw)
        root.addView(thinkSw)
        root.addView(historySw)
        root.addView(webSw)

        root.addView(View(this).apply {
            setBackgroundColor(0x338B949E)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(4)
            }
        })

        val decimalType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val signedIntType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
        val uintType = InputType.TYPE_CLASS_NUMBER

        val temp = paramField(params.temperature, decimalType)
        val topP = paramField(params.topP, decimalType)
        val ctx = paramField(params.numCtx, uintType)
        val npred = paramField(params.numPredict, signedIntType)
        val seed = paramField(params.seed, signedIntType)
        val keep = paramField(params.keepAlive, InputType.TYPE_CLASS_TEXT)

        root.addView(labeled("temperature", temp))
        root.addView(labeled("top_p", topP))
        root.addView(labeled("num_ctx", ctx))
        root.addView(labeled("num_predict", npred))
        root.addView(labeled("seed", seed))
        root.addView(labeled("keep_alive (e.g. 5m)", keep))

        val scroll = ScrollView(this).apply { addView(root) }

        MaterialAlertDialogBuilder(this)
            .setTitle("Parameters")
            .setView(scroll)
            .setPositiveButton("OK") { _, _ ->
                params.stream = streamSw.isChecked
                params.think = thinkSw.isChecked
                params.history = historySw.isChecked
                params.web = webSw.isChecked
                params.temperature = temp.text.toString().trim()
                params.topP = topP.text.toString().trim()
                params.numCtx = ctx.text.toString().trim()
                params.numPredict = npred.text.toString().trim()
                params.seed = seed.text.toString().trim()
                params.keepAlive = keep.text.toString().trim()
                SecureStore.save(this, params)
                setStatus("Parameters saved")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- config dialog (host, API key, endpoint) ---------------------------

    private fun showConfig() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val hostField = EditText(this).apply {
            setText(params.host)
            hint = "https://ollama.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        root.addView(labeled("Host", hostField))

        val keyField = EditText(this).apply {
            setText(params.apiKey)
            hint = "Bearer key for cloud (ollama.com)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        root.addView(labeled("API key", keyField))

        val endpoint = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("/api/chat", "/api/generate")
            )
            setSelection(if (params.endpoint == "/api/generate") 1 else 0)
        }
        root.addView(labeled("Endpoint", endpoint))

        val scroll = ScrollView(this).apply { addView(root) }

        MaterialAlertDialogBuilder(this)
            .setTitle("Config")
            .setView(scroll)
            .setPositiveButton("OK") { _, _ ->
                val oldHost = params.host
                val oldKey = params.apiKey
                params.host = hostField.text.toString().trim().ifEmpty { "https://ollama.com" }
                params.apiKey = keyField.text.toString().trim()
                params.endpoint =
                    if (endpoint.selectedItemPosition == 1) "/api/generate" else "/api/chat"
                SecureStore.save(this, params)
                if (params.host != oldHost || params.apiKey != oldKey) {
                    loadModels()
                } else {
                    setStatus("Config saved")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun switchRow(label: String, checked: Boolean): SwitchMaterial =
        SwitchMaterial(this).apply {
            text = label
            isChecked = checked
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            minHeight = dp(44)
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

    private fun paramField(initial: String, type: Int): EditText =
        EditText(this).apply {
            setText(initial)
            inputType = type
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

    /** Adapter that always exposes the full model list in the dropdown,
     *  even when a model name is already present in the editable field. */
    private class UnfilteredAdapter(
        ctx: Context,
        private val items: List<String>
    ) : ArrayAdapter<String>(ctx, android.R.layout.simple_list_item_1, items) {
        private val noFilter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults =
                FilterResults().apply {
                    values = items
                    count = items.size
                }

            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                notifyDataSetChanged()
            }
        }

        override fun getFilter(): Filter = noFilter
    }

    companion object {
        private const val WEB_NEEDS_CHAT = "Web search needs /api/chat (Config)"
    }
}
