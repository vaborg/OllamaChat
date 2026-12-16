package com.examples.ollamagui

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SecureStoreTest {

    @Test
    fun saveAndLoad_roundTripsAllFields() {
        val prefs = FakeSharedPreferences()
        val src = GenParams(
            host = "http://192.168.1.50:11434",
            model = "qwen3-vl:235b-cloud",
            apiKey = "secret-key-123",
            endpoint = "/api/generate",
            stream = false,
            think = true,
            history = false,
            web = true,
            temperature = "0.7",
            topP = "0.9",
            numCtx = "8192",
            numPredict = "1024",
            seed = "42",
            keepAlive = "10m"
        )

        SecureStore.saveTo(prefs, src)

        val dst = GenParams()
        SecureStore.loadFrom(prefs, dst)
        assertEquals(src, dst)
    }

    @Test
    fun load_defaultsWhenEmptyAndNormalizesBlankHost() {
        val prefs = FakeSharedPreferences()
        val emptyLoaded = GenParams()
        SecureStore.loadFrom(prefs, emptyLoaded)
        assertEquals(GenParams(), emptyLoaded)

        prefs.edit()
            .putString(SecureStore.KEY_HOST, "   ")
            .putString(SecureStore.KEY_ENDPOINT, "/unknown")
            .apply()

        val normalized = GenParams()
        SecureStore.loadFrom(prefs, normalized)
        assertEquals("https://ollama.com", normalized.host)
        assertEquals("/api/chat", normalized.endpoint)
    }

    @Test
    fun saveWithoutKey_removesStoredKeyButKeepsTheRest() {
        val prefs = FakeSharedPreferences()
        SecureStore.saveTo(prefs, GenParams(apiKey = "old-key", model = "a"))

        SecureStore.saveTo(prefs, GenParams(apiKey = "new-key", model = "b"), includeKey = false)

        assertFalse(prefs.contains(SecureStore.KEY_API))
        val loaded = GenParams()
        SecureStore.loadFrom(prefs, loaded)
        assertEquals("", loaded.apiKey)
        assertEquals("b", loaded.model)
    }

    @Test
    fun github_roundTripAndTokenOmitted() {
        val p = FakeSharedPreferences()
        val c = GitHubConfig("me", "tok", "me/notes", "gpt-oss:20b")
        SecureStore.saveGitHubTo(p, c, Provider.OLLAMA)
        val d = GitHubConfig()
        SecureStore.loadGitHubFrom(p, d, Provider.OLLAMA)
        assertEquals(c, d)

        SecureStore.saveGitHubTo(p, c, Provider.OLLAMA, includeToken = false)
        assertFalse(p.contains(SecureStore.KEY_GH_TOKEN))
    }

    @Test
    fun legacySettings_loadAsOllamaWithSameModel() {
        val p = FakeSharedPreferences()
        p.edit()
            .putString(SecureStore.KEY_MODEL, "gpt-oss:120b")
            .putString(SecureStore.KEY_GH_MODEL, "gpt-oss:20b")
            .apply()
        val g = GenParams()
        SecureStore.loadFrom(p, g)
        assertEquals("ollama", g.provider)
        assertEquals("gpt-oss:120b", g.model)
        val gh = GitHubConfig()
        SecureStore.loadGitHubFrom(p, gh, Provider.OLLAMA)
        assertEquals("gpt-oss:20b", gh.model)
    }

    @Test
    fun providers_keepOwnKeysAndModels() {
        val p = FakeSharedPreferences()
        SecureStore.saveTo(
            p,
            GenParams(
                provider = "claude", model = "claude-opus-5-5",
                apiKey = "o", geminiKey = "g", claudeKey = "c"
            )
        )
        val g = GenParams()
        SecureStore.loadFrom(p, g)
        assertEquals("claude-opus-5-5", g.model)
        assertEquals("c", g.activeKey)
        assertEquals("g", g.geminiKey)
        assertEquals("", SecureStore.modelFor(p, Provider.GEMINI))
    }

    @Test
    fun saveWithoutKey_dropsAllThreeKeys() {
        val p = FakeSharedPreferences()
        val src = GenParams(apiKey = "o", geminiKey = "g", claudeKey = "c")
        SecureStore.saveTo(p, src)
        SecureStore.saveTo(p, src, includeKey = false)
        assertFalse(p.contains(SecureStore.KEY_API))
        assertFalse(p.contains(SecureStore.KEY_GEMINI))
        assertFalse(p.contains(SecureStore.KEY_CLAUDE))
    }

    @Test
    fun provider_ofUnknownIsOllama() {
        assertEquals(Provider.OLLAMA, Provider.of("x"))
        assertEquals(Provider.GEMINI, Provider.of("gemini"))
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val data = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            if (data.containsKey(key)) data[key] as? String else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (data.containsKey(key)) data[key] as? MutableSet<String> else defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var cleared = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?
            ): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toMutableSet()
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removed.add(key)
            }

            override fun clear(): SharedPreferences.Editor = apply {
                cleared = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (cleared) data.clear()
                for (k in removed) data.remove(k)
                data.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }
}
