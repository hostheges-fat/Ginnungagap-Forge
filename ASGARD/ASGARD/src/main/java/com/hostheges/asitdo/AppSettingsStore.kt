package com.hostheges.asitdo

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.asitdoSettings by preferencesDataStore(name = "asitdo_settings")

data class AppSettings(
    val baseUrl: String = "https://api.deepseek.com",
    val defaultModel: String = "deepseek-flash",
    val systemPrompt: String = "",
    val maxOutputTokens: Int = 4096,
    val temperature: Float = 1.0f,
    val themeMode: String = "system"
)

class AppSettingsStore(private val context: Context) {
    private object Keys {
        val baseUrl = stringPreferencesKey("base_url")
        val defaultModel = stringPreferencesKey("default_model")
        val systemPrompt = stringPreferencesKey("system_prompt")
        val maxOutputTokens = intPreferencesKey("max_output_tokens")
        val temperature = floatPreferencesKey("temperature")
        val themeMode = stringPreferencesKey("theme_mode")
        val chatDraft = stringPreferencesKey("chat_draft_default")
    }

    val settings: Flow<AppSettings> = context.asitdoSettings.data.map { prefs ->
        AppSettings(
            baseUrl = prefs[Keys.baseUrl] ?: "https://api.deepseek.com",
            defaultModel = prefs[Keys.defaultModel] ?: "deepseek-flash",
            systemPrompt = prefs[Keys.systemPrompt] ?: "",
            maxOutputTokens = prefs[Keys.maxOutputTokens] ?: 4096,
            temperature = prefs[Keys.temperature] ?: 1.0f,
            themeMode = prefs[Keys.themeMode] ?: "system"
        )
    }

    val chatDraft: Flow<String> = context.asitdoSettings.data.map { it[Keys.chatDraft].orEmpty() }

    suspend fun updateChatDraft(value: String) {
        context.asitdoSettings.edit { it[Keys.chatDraft] = value }
    }

    suspend fun updateBaseUrl(value: String) {
        context.asitdoSettings.edit { it[Keys.baseUrl] = value.trim().trimEnd('/') }
    }

    suspend fun updateDefaultModel(value: String) {
        context.asitdoSettings.edit { it[Keys.defaultModel] = value }
    }

    suspend fun updateSystemPrompt(value: String) {
        context.asitdoSettings.edit { it[Keys.systemPrompt] = value }
    }

    suspend fun updateMaxOutputTokens(value: Int) {
        context.asitdoSettings.edit { it[Keys.maxOutputTokens] = value.coerceIn(1, 393216) }
    }

    suspend fun updateTemperature(value: Float) {
        context.asitdoSettings.edit { it[Keys.temperature] = value.coerceIn(0f, 2f) }
    }

    suspend fun updateThemeMode(value: String) {
        context.asitdoSettings.edit { it[Keys.themeMode] = value }
    }
}
