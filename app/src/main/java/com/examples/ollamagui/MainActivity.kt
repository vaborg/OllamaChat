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
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.Filter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.examples.ollamagui.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), ChatUi {

    private lateinit var binding: ActivityMainBinding

    // Transcript, attachments and the running request live in the ViewModel,
    // so they survive rotation / dark-mode switch / split-screen.
    private lateinit var vm: ChatViewModel
    private val messages get() = vm.messages
    private val pendingImages get() = vm.pendingImages
    private lateinit var adapter: ChatAdapter

    private val params = GenParams()

    // Suggestions shown when the provider's model list can't be loaded (e.g.
    // /api/tags is empty on the Ollama cloud host). The field stays editable,
    // so pick from the dropdown or type any current model name.
    private val presets: List<String> get() = params.activeProvider.presets
    private var modelChoices: List<String>
        get() = vm.modelChoices.ifEmpty { presets }
        set(v) {
            vm.modelChoices = v
        }

    // ---- activity-result launchers (registered before STARTED) -------------

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@registerForActivityResult
                val mime = contentResolver.getType(uri) ?: "image/jpeg"
                pendingImages.add(ImageData(mime, Base64.encodeToString(bytes, Base64.NO_WRAP)))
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
                    it.write(vm.pendingSaveText.toByteArray())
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

        vm = ViewModelProvider(this)[ChatViewModel::class.java]
        val fresh = !vm.modelsLoaded   // first start, not a recreation

        adapter = ChatAdapter(messages)
        binding.chatList.layoutManager = LinearLayoutManager(this)
        binding.chatList.adapter = adapter

        // restore all persisted settings
        SecureStore.load(this, params)
        if (params.model.isEmpty() && params.activeProvider != Provider.OLLAMA) {
            params.model = presets.first()
        }

        setupModelInput()
        if (params.model.isNotEmpty()) binding.modelInput.setText(params.model, false)

        binding.refreshBtn.setOnClickListener { loadModels() }
        binding.sendBtn.setOnClickListener { send() }
        binding.stopBtn.setOnClickListener { stop() }
        binding.sendGBtn.setOnClickListener { sendSummary() }
        binding.loadGBtn.setOnClickListener { loadSummary() }

        vm.ui = this
        busyChanged(vm.busy)
        statusChanged(vm.status)
        scrollToEnd()

        if (fresh) loadModels()

        if (!vm.warnedPlainStore && !SecureStore.isEncrypted(this)) {
            vm.warnedPlainStore = true
            Toast.makeText(
                this,
                "Secure storage unavailable: the API key will not be saved",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        if (vm.ui === this) vm.ui = null
        super.onDestroy()
    }

    // ---- ChatUi (called by the ViewModel) -----------------------------------

    override fun messageChanged(index: Int) {
        adapter.notifyItemChanged(index)
        scrollToEnd()
    }

    override fun statusChanged(text: String) {
        binding.statusText.text = text
    }

    override fun busyChanged(busy: Boolean) {
        binding.sendBtn.isEnabled = !busy
        binding.sendGBtn.isEnabled = !busy
        binding.loadGBtn.isEnabled = !busy
        binding.stopBtn.isEnabled = busy
    }

    // The whole list was cleared or replaced: a full refresh is the honest notify.
    override fun chatReplaced() {
        adapter.notifyDataSetChanged()
        scrollToEnd()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_parameters -> showParameters()
            R.id.action_config -> showConfig()
            R.id.action_github -> showGitHub()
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
        // modelChoices is the list already loaded (kept across rotation) or the presets
        binding.modelInput.setAdapter(UnfilteredAdapter(this, modelChoices))
        binding.modelInput.setOnItemClickListener { _, _, position, _ ->
            val selected = modelChoices.getOrNull(position).orEmpty()
            if (selected.isNotEmpty()) {
                params.model = selected
                SecureStore.saveModel(this, params.activeProvider, params.model)
            }
        }
    }

    private fun loadModels() {
        setStatus("Loading models\u2026")
        lifecycleScope.launch {
            val p = params.copy()
            var error: String? = null
            val list = if (vm.missingKeyText(p) != null) emptyList() else try {
                withContext(Dispatchers.IO) { vm.providerFor(p.activeProvider).listModels(p) }
            } catch (e: Exception) {
                error = e.message
                emptyList()
            }
            if (p.provider != params.provider) return@launch   // provider changed meanwhile
            modelChoices = if (list.isEmpty()) presets else list
            vm.modelsLoaded = true
            val currentText = binding.modelInput.text?.toString().orEmpty()
            binding.modelInput.setAdapter(UnfilteredAdapter(this@MainActivity, modelChoices))
            if (binding.modelInput.text?.toString().orEmpty() != currentText) {
                binding.modelInput.setText(currentText, false)
            }
            setStatus(
                vm.missingKeyText(p)
                    ?: if (list.isNotEmpty()) "${p.activeProvider.label}: ${list.size} model(s)"
                    else "No list from ${p.activeProvider.label}" +
                            (error?.let { " ($it)" } ?: "") + " \u2014 type a model (presets available)"
            )
        }
    }

    // ---- send / stream -----------------------------------------------------

    private fun send() {
        if (vm.busy) return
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

        vm.missingKeyText(params)?.let {
            setStatus(it)
            return
        }

        params.model = model
        SecureStore.saveModel(this, params.activeProvider, params.model)

        val history = messages.toList()
        val images = pendingImages.toList()

        // Images stay on the message so History can resend them; the adapter
        // shows the "[N image(s) attached]" note.
        val user = ChatMessage("user", content = text, images = images)
        messages.add(user)
        val assistant = ChatMessage("assistant", streaming = true)
        if (params.activeProvider == Provider.OLLAMA && params.web && params.endpoint != "/api/chat") {
            assistant.activity = WEB_NEEDS_CHAT   // sent without tools
        }
        messages.add(assistant)
        val idx = messages.size - 1          // stable while streaming (no other edits)
        adapter.notifyItemRangeInserted(idx - 1, 2)
        scrollToEnd()

        binding.inputEdit.setText("")
        pendingImages.clear()

        // Snapshot: Parameters/Config dialogs may edit `params` while a
        // multi-round web search is still running.
        vm.startStream(params.copy(), history, user, assistant, idx)
    }

    private fun stop() {
        vm.cancelAll()
        setStatus("Stopping\u2026")
    }

    // ---- menu actions ------------------------------------------------------

    private fun newChat() {
        if (vm.busy) {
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
            sb.append(
                when (m.role) {
                    "user" -> "You:\n"
                    "system" -> "Summary:\n"
                    else -> "Assistant:\n"
                }
            )
            if (m.activity.isNotEmpty()) sb.append(m.activity).append("\n")
            if (m.thinking.isNotEmpty()) {
                sb.append("[thinking]\n").append(m.thinking).append("\n[/thinking]\n")
            }
            sb.append(ChatAdapter.displayText(m)).append("\n\n")
        }
        vm.pendingSaveText = sb.toString()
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

    // ---- config dialog (provider, key, host, endpoint) ------------------------

    private fun showConfig() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val providers = Provider.values().toList()
        val providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                providers.map { it.label }
            )
            setSelection(providers.indexOf(params.activeProvider))
        }
        root.addView(labeled("Provider", providerSpinner))

        // Keys being edited, one per provider; the field shows the selected one.
        val keys = HashMap<Provider, String>().apply {
            providers.forEach { put(it, params.keyFor(it)) }
        }
        var shown = params.activeProvider
        val keyField = EditText(this).apply {
            setText(keys[shown])
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val keyRow = labeled("API key", keyField)
        root.addView(keyRow)

        val hostField = EditText(this).apply {
            setText(params.host)
            hint = "https://ollama.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        val hostRow = labeled("Host", hostField)
        root.addView(hostRow)

        val endpoint = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("/api/chat", "/api/generate")
            )
            setSelection(if (params.endpoint == "/api/generate") 1 else 0)
        }
        val endpointRow = labeled("Endpoint", endpoint)
        root.addView(endpointRow)

        fun showFor(p: Provider) {
            keyField.hint = when (p) {
                Provider.OLLAMA -> "Bearer key for cloud (ollama.com)"
                Provider.GEMINI -> "Gemini API key (Google AI Studio)"
                Provider.CLAUDE -> "Claude API key (Claude Console)"
            }
            val ollama = p == Provider.OLLAMA
            hostRow.visibility = if (ollama) View.VISIBLE else View.GONE
            endpointRow.visibility = if (ollama) View.VISIBLE else View.GONE
        }
        showFor(shown)
        providerSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val p = providers[pos]
                if (p == shown) return
                keys[shown] = keyField.text.toString().trim()
                shown = p
                keyField.setText(keys[p])
                showFor(p)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val scroll = ScrollView(this).apply { addView(root) }

        MaterialAlertDialogBuilder(this)
            .setTitle("Config")
            .setView(scroll)
            .setPositiveButton("OK") { _, _ ->
                keys[shown] = keyField.text.toString().trim()
                val old = params.copy()
                // keep the current provider's model typed in the box
                val typed = binding.modelInput.text?.toString()?.trim().orEmpty()
                if (typed.isNotEmpty()) SecureStore.saveModel(this, old.activeProvider, typed)

                params.provider = shown.id
                params.apiKey = keys[Provider.OLLAMA].orEmpty()
                params.geminiKey = keys[Provider.GEMINI].orEmpty()
                params.claudeKey = keys[Provider.CLAUDE].orEmpty()
                params.host = hostField.text.toString().trim().ifEmpty { "https://ollama.com" }
                params.endpoint =
                    if (endpoint.selectedItemPosition == 1) "/api/generate" else "/api/chat"

                val switched = params.provider != old.provider
                if (switched) {
                    params.model = SecureStore.modelFor(this, shown)
                        .ifEmpty { if (shown == Provider.OLLAMA) "" else presets.first() }
                    binding.modelInput.setText(params.model, false)
                    vm.modelChoices = emptyList()
                    binding.modelInput.setAdapter(UnfilteredAdapter(this, modelChoices))
                }
                SecureStore.save(this, params)
                if (switched || params.host != old.host || params.activeKey != old.activeKey) {
                    loadModels()
                } else {
                    setStatus("Config saved")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- GitHub summaries ----------------------------------------------------

    private fun sendSummary() {
        val gh = SecureStore.loadGitHub(this, params.activeProvider)
        val model = binding.modelInput.text?.toString()?.trim().orEmpty()
        if (gh.model.isBlank() && model.isEmpty()) {
            setStatus("Enter a model name")
            return
        }
        vm.sendSummary(params.copy(model = model), gh)
    }

    private fun loadSummary() {
        val gh = SecureStore.loadGitHub(this, params.activeProvider)
        if (messages.isEmpty()) {
            vm.loadSummary(gh)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Load last summary")
            .setMessage("Replace current chat?")
            .setPositiveButton("Replace") { _, _ -> vm.loadSummary(gh) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGitHub() {
        val gh = SecureStore.loadGitHub(this, params.activeProvider)
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val loginField = EditText(this).apply {
            setText(gh.login)
            hint = "GitHub user name"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        root.addView(labeled("Login", loginField))

        val tokenField = EditText(this).apply {
            setText(gh.token)
            hint = "Fine-grained token (Contents: read & write)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        root.addView(labeled("Token", tokenField))

        val repoField = AutoCompleteTextView(this).apply {
            setText(gh.repo)
            hint = "owner/repo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            threshold = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val repoRefresh = android.widget.Button(this).apply {
            text = "↻"
            contentDescription = "Load repos"
            setOnClickListener {
                val token = tokenField.text.toString().trim()
                if (token.isEmpty()) {
                    toast("Enter the token first")
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    try {
                        val repos = withContext(Dispatchers.IO) { vm.github.listRepos(token) }
                        repoField.setAdapter(UnfilteredAdapter(this@MainActivity, repos))
                        if (repos.isEmpty()) toast("No repos visible to this token")
                        else repoField.showDropDown()
                    } catch (e: Exception) {
                        toast(e.message ?: e.toString())
                    }
                }
            }
        }
        val repoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            // full width, so the weighted repo field gets the space left of ↻
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(repoField)
            addView(repoRefresh)
        }
        root.addView(labeled("Repo", repoRow))

        val modelField = AutoCompleteTextView(this).apply {
            setText(gh.model)
            hint = "empty = current model"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            setAdapter(UnfilteredAdapter(this@MainActivity, modelChoices))
            setOnClickListener { showDropDown() }
        }
        root.addView(labeled("Summary model (${params.activeProvider.label})", modelField))

        val scroll = ScrollView(this).apply { addView(root) }

        MaterialAlertDialogBuilder(this)
            .setTitle("GitHub")
            .setView(scroll)
            .setPositiveButton("OK") { _, _ ->
                SecureStore.saveGitHub(
                    this,
                    params.activeProvider,
                    GitHubConfig(
                        login = loginField.text.toString().trim(),
                        token = tokenField.text.toString().trim(),
                        repo = repoField.text.toString().trim(),
                        model = modelField.text.toString().trim()
                    )
                )
                setStatus("GitHub saved")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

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

    private fun setStatus(s: String) = vm.setStatus(s)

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
