package com.examples.ollamagui

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/** Small persisted store. The API key is sensitive, so values are kept in an
 *  EncryptedSharedPreferences file backed by the Android keystore. If the
 *  keystore is unavailable for any reason, it falls back to a plain file so the
 *  app still runs (the key is simply unencrypted in that case). */
object SecureStore {

    private const val FILE = "ollamagui_secure"

    const val KEY_API = "api_key"
    const val KEY_HOST = "host"
    const val KEY_MODEL = "model"

    private fun prefs(ctx: Context): SharedPreferences = try {
        val master = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            FILE,
            master,
            ctx,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        ctx.getSharedPreferences(FILE + "_plain", Context.MODE_PRIVATE)
    }

    fun get(ctx: Context, key: String, def: String = ""): String =
        prefs(ctx).getString(key, def) ?: def

    fun put(ctx: Context, key: String, value: String) {
        prefs(ctx).edit().putString(key, value).apply()
    }
}
