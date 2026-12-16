package com.examples.ollamagui

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/** Small persisted store. The API key is sensitive, so values are kept in an
 *  EncryptedSharedPreferences file backed by the Android keystore. If the
 *  keystore is unavailable for any reason, it falls back to a plain file so the
 *  app still runs, but the API key is then never written to disk (it lasts
 *  until the app is closed) and [isEncrypted] reports false so the UI can warn. */
object SecureStore {

    private const val FILE = "ollamagui_secure"
    private const val DEFAULT_HOST = "https://ollama.com"

    const val KEY_API = "api_key"
    const val KEY_HOST = "host"
    const val KEY_MODEL = "model"
    const val KEY_ENDPOINT = "endpoint"
    const val KEY_STREAM = "stream"
    const val KEY_THINK = "think"
    const val KEY_HISTORY = "history"
    const val KEY_WEB = "web"
    const val KEY_TEMP = "temperature"
    const val KEY_TOP_P = "top_p"
    const val KEY_NUM_CTX = "num_ctx"
    const val KEY_NUM_PREDICT = "num_predict"
    const val KEY_SEED = "seed"
    const val KEY_KEEP_ALIVE = "keep_alive"
    const val KEY_PROVIDER = "provider"
    const val KEY_GEMINI = "gemini_key"
    const val KEY_CLAUDE = "claude_key"
    const val KEY_GH_LOGIN = "gh_login"
    const val KEY_GH_TOKEN = "gh_token"
    const val KEY_GH_REPO = "gh_repo"
    const val KEY_GH_MODEL = "gh_model"

    private const val PLAIN_FILE = FILE + "_plain"

    @Volatile
    private var cached: SharedPreferences? = null

    @Volatile
    private var encrypted = true

    private fun prefs(ctx: Context): SharedPreferences {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: createPrefs(ctx.applicationContext).also { cached = it }
        }
    }

    private fun createPrefs(ctx: Context): SharedPreferences = try {
        val master = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        val p = EncryptedSharedPreferences.create(
            FILE,
            master,
            ctx,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        encrypted = true
        // Drop a plain copy left by an earlier fallback (older versions stored the key there).
        ctx.deleteSharedPreferences(PLAIN_FILE)
        p
    } catch (e: Exception) {
        encrypted = false
        ctx.getSharedPreferences(PLAIN_FILE, Context.MODE_PRIVATE)
    }

    /** False when the keystore failed and settings live in a plain file. */
    fun isEncrypted(ctx: Context): Boolean {
        prefs(ctx)
        return encrypted
    }

    fun get(ctx: Context, key: String, def: String = ""): String =
        prefs(ctx).getString(key, def) ?: def

    fun put(ctx: Context, key: String, value: String) {
        prefs(ctx).edit().putString(key, value).apply()
    }

    private val SECRET_KEYS = listOf(KEY_API, KEY_GEMINI, KEY_CLAUDE)

    fun load(ctx: Context, target: GenParams) {
        val p = prefs(ctx)
        loadFrom(p, target)
        // Plain fallback: never leave a key on disk (an older version may have written it).
        if (!encrypted && SECRET_KEYS.any { p.contains(it) }) {
            val e = p.edit()
            SECRET_KEYS.forEach { e.remove(it) }
            e.apply()
        }
    }

    fun save(ctx: Context, params: GenParams) {
        val p = prefs(ctx)
        saveTo(p, params, includeKey = encrypted)
    }

    /** Remember [model] as [p]'s chosen model. */
    fun saveModel(ctx: Context, p: Provider, model: String) {
        prefs(ctx).edit().putString(modelKey(p), model).apply()
    }

    fun modelFor(ctx: Context, p: Provider): String = modelFor(prefs(ctx), p)

    private fun modelKey(p: Provider) = "model_" + p.id
    private fun ghModelKey(p: Provider) = "gh_model_" + p.id

    /** [p]'s saved model; for Ollama, falls back to the pre-provider "model" key. */
    internal fun modelFor(p: SharedPreferences, provider: Provider): String =
        p.getString(modelKey(provider), null)
            ?: (if (provider == Provider.OLLAMA) p.getString(KEY_MODEL, null) else null)
            ?: ""

    fun loadGitHub(ctx: Context, provider: Provider): GitHubConfig {
        val p = prefs(ctx)
        val cfg = GitHubConfig()
        loadGitHubFrom(p, cfg, provider)
        if (!encrypted && p.contains(KEY_GH_TOKEN)) p.edit().remove(KEY_GH_TOKEN).apply()
        return cfg
    }

    fun saveGitHub(ctx: Context, provider: Provider, cfg: GitHubConfig) {
        val p = prefs(ctx)
        saveGitHubTo(p, cfg, provider, includeToken = encrypted)
    }

    /** Login/token/repo are shared; the summary model is per provider. */
    internal fun loadGitHubFrom(p: SharedPreferences, cfg: GitHubConfig, provider: Provider) {
        cfg.login = p.getString(KEY_GH_LOGIN, cfg.login) ?: cfg.login
        cfg.token = p.getString(KEY_GH_TOKEN, cfg.token) ?: cfg.token
        cfg.repo = p.getString(KEY_GH_REPO, cfg.repo) ?: cfg.repo
        cfg.model = p.getString(ghModelKey(provider), null)
            ?: (if (provider == Provider.OLLAMA) p.getString(KEY_GH_MODEL, null) else null)
            ?: cfg.model
    }

    internal fun saveGitHubTo(
        p: SharedPreferences,
        cfg: GitHubConfig,
        provider: Provider,
        includeToken: Boolean = true
    ) {
        val e = p.edit()
        if (includeToken) e.putString(KEY_GH_TOKEN, cfg.token) else e.remove(KEY_GH_TOKEN)
        e.putString(KEY_GH_LOGIN, cfg.login)
            .putString(KEY_GH_REPO, cfg.repo)
            .putString(ghModelKey(provider), cfg.model)
            .apply()
    }

    internal fun loadFrom(p: SharedPreferences, target: GenParams) {
        target.apiKey = p.getString(KEY_API, target.apiKey) ?: target.apiKey
        target.geminiKey = p.getString(KEY_GEMINI, target.geminiKey) ?: target.geminiKey
        target.claudeKey = p.getString(KEY_CLAUDE, target.claudeKey) ?: target.claudeKey
        target.provider = Provider.of(p.getString(KEY_PROVIDER, target.provider) ?: target.provider).id
        target.host = (p.getString(KEY_HOST, target.host) ?: target.host)
            .trim()
            .ifEmpty { DEFAULT_HOST }
        target.model = modelFor(p, target.activeProvider)
        val ep = p.getString(KEY_ENDPOINT, target.endpoint) ?: target.endpoint
        target.endpoint = if (ep == "/api/generate") "/api/generate" else "/api/chat"
        target.stream = p.getBoolean(KEY_STREAM, target.stream)
        target.think = p.getBoolean(KEY_THINK, target.think)
        target.history = p.getBoolean(KEY_HISTORY, target.history)
        target.web = p.getBoolean(KEY_WEB, target.web)
        target.temperature = p.getString(KEY_TEMP, target.temperature) ?: target.temperature
        target.topP = p.getString(KEY_TOP_P, target.topP) ?: target.topP
        target.numCtx = p.getString(KEY_NUM_CTX, target.numCtx) ?: target.numCtx
        target.numPredict = p.getString(KEY_NUM_PREDICT, target.numPredict) ?: target.numPredict
        target.seed = p.getString(KEY_SEED, target.seed) ?: target.seed
        target.keepAlive = p.getString(KEY_KEEP_ALIVE, target.keepAlive) ?: target.keepAlive
    }

    internal fun saveTo(p: SharedPreferences, params: GenParams, includeKey: Boolean = true) {
        val e = p.edit()
        if (includeKey) {
            e.putString(KEY_API, params.apiKey)
                .putString(KEY_GEMINI, params.geminiKey)
                .putString(KEY_CLAUDE, params.claudeKey)
        } else {
            SECRET_KEYS.forEach { e.remove(it) }
        }
        e
            .putString(KEY_PROVIDER, params.provider)
            .putString(KEY_HOST, params.host)
            .putString(modelKey(params.activeProvider), params.model)
            .putString(KEY_ENDPOINT, params.endpoint)
            .putBoolean(KEY_STREAM, params.stream)
            .putBoolean(KEY_THINK, params.think)
            .putBoolean(KEY_HISTORY, params.history)
            .putBoolean(KEY_WEB, params.web)
            .putString(KEY_TEMP, params.temperature)
            .putString(KEY_TOP_P, params.topP)
            .putString(KEY_NUM_CTX, params.numCtx)
            .putString(KEY_NUM_PREDICT, params.numPredict)
            .putString(KEY_SEED, params.seed)
            .putString(KEY_KEEP_ALIVE, params.keepAlive)
            .apply()
    }
}
