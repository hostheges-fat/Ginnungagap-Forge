/*
OpenDroidChat Settings Repository
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import androidx.datastore.preferences.core.booleanPreferencesKey

// DataStore 实例 (在 Context 扩展属性中定义)
val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * 设置仓库的进程级单例。
 *
 * DataStore 本身是单例，但每次 new SettingsRepository 都会新建
 * KeyStoreEncryptionUtil（读取 Android Keystore 很慢），并且各自持有一份
 * JSON 缓存。MainActivity、各个 ViewModel、设置页过去都各自 new 一份，
 * 冷启动时会重复初始化解密组件，拖慢启动与首次渲染。
 */
object SettingsRepositoryProvider {
    @Volatile
    private var instance: SettingsRepository? = null

    fun get(context: Context): SettingsRepository =
        instance ?: synchronized(this) {
            instance ?: SettingsRepository(context.applicationContext).also { instance = it }
        }
}

class SettingsRepository internal constructor(
    context: Context,
    private val encryptionUtil: ApiKeyCipher
) {

    constructor(context: Context, unused: Unit = Unit) :
        this(context.applicationContext, KeyStoreEncryptionUtil())

    /** 统一的获取入口：优先使用进程级单例 */
    companion object {
        fun get(context: Context): SettingsRepository = SettingsRepositoryProvider.get(context)
    }

    private val appContext: Context = context.applicationContext

    private val dataStore = context.dataStore

     private object PreferencesKeys {
        val MODELS_LIST = stringPreferencesKey("llm_models_list")
        val CURRENT_MODEL_ID = stringPreferencesKey("current_model_id")
        val DARK_THEME_ENABLED = booleanPreferencesKey("dark_theme_enabled")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val FONT_SCALE = floatPreferencesKey("font_scale")
        val AUTO_UPDATE_CHECK = booleanPreferencesKey("auto_update_check")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val MCP_SERVERS_LIST = stringPreferencesKey("mcp_servers_list")
        val ACTIVE_CONVERSATION_ID = stringPreferencesKey("active_conversation_id")
        val RESUME_LAST_CONVERSATION = booleanPreferencesKey("resume_last_conversation")
        val STREAM_REFRESH_MODE = stringPreferencesKey("stream_refresh_mode")
        val LEGAL_ACCEPTED = booleanPreferencesKey("legal_accepted")
    }

    private val gson = Gson()
    private val listType = object : TypeToken<List<LlmModel>>() {}.type
    private val mcpServerListType = object : TypeToken<List<McpServer>>() {}.type

    // 内存缓存：缓存解密后的模型列表，避免重复解析 JSON 和解密 API Key
    @Volatile
    private var cachedDecryptedModels: List<LlmModel>? = null

    // 内存缓存：当前的模型 ID（用于快速判断是否变化）
    @Volatile
    private var lastRawJson: String? = null

    // 内存缓存：MCP 服务器列表（同样用于避免重复解密）
    @Volatile
    private var lastMcpJson: String? = null

    @Volatile
    private var cachedMcpServers: List<McpServer>? = null

    // 1. 模型列表 Flow (READ: 从 DataStore 读取后 -> 解密 API Key)
    //    增加内存缓存，避免重复解密
    //
    //    distinctUntilChanged 是关键：DataStore 每次写入（包括只改了一个无关的
    //    布尔开关）都会重新发送整份 Preferences。如果下游不去重，所有依赖的
    //    Flow 都会重发数据、重新解密与反序列化，表现为全局卡顿。
    val allModelsFlow: Flow<List<LlmModel>> = dataStore.data.map { preferences ->
        val jsonString = preferences[PreferencesKeys.MODELS_LIST] ?: "[]"

        // 如果 JSON 未变化且已有缓存，直接返回缓存结果
        if (jsonString == lastRawJson && cachedDecryptedModels != null) {
            return@map cachedDecryptedModels!!
        }

        // Parse raw JSON, then update the cache key only after decryption completes.
        // 从 JSON 字符串解析出包含加密/占位符 key 的 LlmModel 列表
        val modelsToDecrypt = gson.fromJson<List<LlmModel>>(jsonString, listType) ?: emptyList()

        // A decryption failure must remain distinguishable from an intentionally empty key.
        // This runtime-only state lets write paths preserve the original raw value atomically.
        val decryptedModels = modelsToDecrypt.map { model ->
            val storedApiKey = model.apiKey.orEmpty()
            when {
                storedApiKey.isBlank() -> model.copy(
                    apiKey = "",
                    apiKeyUnavailable = false,
                    apiKeyStorageSnapshot = storedApiKey,
                    apiKeyDecryptedSnapshot = ""
                )
                storedApiKey.startsWith("encrypted:") -> {
                    try {
                        val wrapper = storedApiKey.substringAfter("encrypted:").toCiphertextWrapper()
                        val decryptedKey = encryptionUtil.decrypt(wrapper)
                        model.copy(
                            apiKey = decryptedKey,
                            apiKeyUnavailable = false,
                            apiKeyStorageSnapshot = storedApiKey,
                            apiKeyDecryptedSnapshot = decryptedKey
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        model.copy(
                            apiKey = "",
                            apiKeyUnavailable = true,
                            apiKeyStorageSnapshot = storedApiKey,
                            apiKeyDecryptedSnapshot = null
                        )
                    }
                }
                else -> model.copy(
                    apiKey = "",
                    apiKeyUnavailable = true,
                    apiKeyStorageSnapshot = storedApiKey,
                    apiKeyDecryptedSnapshot = null
                )
            }
        }

        lastRawJson = jsonString
        // 写入内存缓存
        cachedDecryptedModels = decryptedModels
        decryptedModels
    }.distinctUntilChanged()

    /** 当前模型 ID，单独暴露给 combine 使用，避免重复 map */
    private val currentModelIdFlow: Flow<String?> = dataStore.data.map { preferences ->
        preferences[PreferencesKeys.CURRENT_MODEL_ID]
    }.distinctUntilChanged()

    // 2. 当前选中的模型 Flow (使用缓存优化)
    val currentModelFlow: Flow<LlmModel?> = combine(
        allModelsFlow,
        currentModelIdFlow
    ) { models, currentId ->
        if (models.isEmpty()) {
            null
        } else {
            models.find { it.id == currentId } ?: models.firstOrNull()
        }
    }.distinctUntilChanged()

    // 3. 设置当前使用的模型 ID
    suspend fun setCurrentModel(modelId: String) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.CURRENT_MODEL_ID] = modelId
        }
    }

    // ==================== 外观设置 ====================

    /**
     * Old installs that explicitly saved the boolean preference keep that choice.
     * Installs without the old key start in SYSTEM mode, which follows Android.
     */
    val themeModeFlow: Flow<ThemeMode> = dataStore.data.map { preferences ->
        ThemeMode.fromPreferences(
            storageKey = preferences[PreferencesKeys.THEME_MODE],
            legacyDarkThemeEnabled = preferences[PreferencesKeys.DARK_THEME_ENABLED]
        )
    }.distinctUntilChanged()

    val fontScaleFlow: Flow<Float> = dataStore.data.map { preferences ->
        FontScale.normalize(preferences[PreferencesKeys.FONT_SCALE] ?: FontScale.DEFAULT)
    }.distinctUntilChanged()

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.THEME_MODE] = mode.storageKey
            when (mode) {
                ThemeMode.SYSTEM -> preferences.remove(PreferencesKeys.DARK_THEME_ENABLED)
                ThemeMode.LIGHT -> preferences[PreferencesKeys.DARK_THEME_ENABLED] = false
                ThemeMode.DARK -> preferences[PreferencesKeys.DARK_THEME_ENABLED] = true
            }
        }
    }

    suspend fun setFontScale(scale: Float) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.FONT_SCALE] = FontScale.normalize(scale)
        }
    }

    // Compatibility API for older callers. The current settings UI uses themeModeFlow.
    val darkThemeFlow: Flow<Boolean> = themeModeFlow.map { it == ThemeMode.DARK }
    suspend fun setDarkTheme(isDark: Boolean) = setThemeMode(if (isDark) ThemeMode.DARK else ThemeMode.LIGHT)

    // ==================== 自动更新检查设置 ====================

    // 8. 自动更新检查开关 Flow（默认开启）
    val autoUpdateCheckFlow: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[PreferencesKeys.AUTO_UPDATE_CHECK] ?: false
    }.distinctUntilChanged()

    // 9. 设置自动更新检查
    suspend fun setAutoUpdateCheck(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_UPDATE_CHECK] = enabled
        }
    }

    // ==================== 应用语言设置 ====================

    // 10. 应用语言 Flow（默认空字符串表示跟随系统）
    val appLanguageFlow: Flow<String> = dataStore.data.map { preferences ->
        preferences[PreferencesKeys.APP_LANGUAGE] ?: ""
    }.distinctUntilChanged()

    // 11. 设置应用语言
    suspend fun setAppLanguage(languageCode: String) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.APP_LANGUAGE] = languageCode
        }
    }

    // ==================== MCP 服务器设置 ====================

    // 12. MCP 服务器列表 Flow (READ: 读取后解密 API Key)
    val mcpServersFlow: Flow<List<McpServer>> = dataStore.data.map { preferences ->
        // 与模型列表同理：JSON 没变就不再重复解密
        val jsonString = preferences[PreferencesKeys.MCP_SERVERS_LIST] ?: "[]"
        if (jsonString == lastMcpJson && cachedMcpServers != null) {
            return@map cachedMcpServers!!
        }
        val servers = gson.fromJson<List<McpServer>>(jsonString, mcpServerListType) ?: emptyList()
        val decryptedServers = servers.map { server ->
            val storedApiKey = server.apiKey.orEmpty()
            when {
                storedApiKey.isBlank() -> server.copy(
                    apiKey = "",
                    apiKeyUnavailable = false,
                    apiKeyStorageSnapshot = storedApiKey,
                    apiKeyDecryptedSnapshot = ""
                )
                storedApiKey.startsWith("encrypted:") -> {
                    try {
                        val wrapper = storedApiKey.substringAfter("encrypted:").toCiphertextWrapper()
                        val decryptedKey = encryptionUtil.decrypt(wrapper)
                        server.copy(
                            apiKey = decryptedKey,
                            apiKeyUnavailable = false,
                            apiKeyStorageSnapshot = storedApiKey,
                            apiKeyDecryptedSnapshot = decryptedKey
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        server.copy(
                            apiKey = "",
                            apiKeyUnavailable = true,
                            apiKeyStorageSnapshot = storedApiKey,
                            apiKeyDecryptedSnapshot = null
                        )
                    }
                }
                else -> server.copy(
                    apiKey = "",
                    apiKeyUnavailable = true,
                    apiKeyStorageSnapshot = storedApiKey,
                    apiKeyDecryptedSnapshot = null
                )
            }
        }
        lastMcpJson = jsonString
        cachedMcpServers = decryptedServers
        decryptedServers
    }.distinctUntilChanged()

    // 13. 添加或更新 MCP 服务器
    suspend fun addOrUpdateMcpServer(server: McpServer) {
        mcpServersFlow.firstOrNull()?.let { currentServers ->
            val updatedList = currentServers
                .filter { it.id != server.id }
                .toMutableList()
            updatedList.add(server)
            saveMcpServersList(updatedList)
        }
    }

    // 14. 删除 MCP 服务器
    suspend fun deleteMcpServer(server: McpServer) {
        mcpServersFlow.firstOrNull()?.let { currentServers ->
            val updatedList = currentServers.filter { it.id != server.id }
            saveMcpServersList(updatedList)
        }
    }

    // 15. 更新某个 MCP 服务器的启用状态
    suspend fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        mcpServersFlow.firstOrNull()?.let { currentServers ->
            val updatedList = currentServers.map { server ->
                if (server.id == serverId) server.copy(enabled = enabled) else server
            }
            saveMcpServersList(updatedList)
        }
    }

    // Persist the list atomically. A failed decrypt is not a user-requested clear:
    // preserve that item's original raw value from this same DataStore transaction.
    private suspend fun saveMcpServersList(servers: List<McpServer>) {
        withContext(Dispatchers.IO) {
            dataStore.edit { preferences ->
                val existing = gson.fromJson<List<McpServer>>(
                    preferences[PreferencesKeys.MCP_SERVERS_LIST] ?: "[]",
                    mcpServerListType
                ).orEmpty().associateBy { it.id }

                val serversToSave = servers.map { server ->
                    val storedKey = prepareApiKeyForStorage(
                        plainTextKey = server.apiKey.orEmpty(),
                        unavailable = server.apiKeyUnavailable,
                        previousRawKey = existing[server.id]?.apiKey,
                        originalStorageSnapshot = server.apiKeyStorageSnapshot,
                        originalPlainTextSnapshot = server.apiKeyDecryptedSnapshot
                    )
                    server.copy(apiKey = storedKey, apiKeyUnavailable = false)
                }
                preferences[PreferencesKeys.MCP_SERVERS_LIST] = gson.toJson(serversToSave)
            }
        }
    }

    // 4. 添加新模型 (或更新现有模型)
    suspend fun addOrUpdateModel(newModel: LlmModel) {
        // 先获取明文列表
        allModelsFlow.firstOrNull()?.let { currentModels ->
            val updatedList = currentModels
                // 确保要更新的模型传入的是未加密的明文 Key
                .filter { it.id != newModel.id }
                .toMutableList()
            updatedList.add(newModel)
            saveModelsList(updatedList)
        }
    }

    // 5. 删除模型
    suspend fun deleteModel(model: LlmModel) {
        allModelsFlow.firstOrNull()?.let { currentModels ->
            val updatedList = currentModels.filter { it.id != model.id }
            saveModelsList(updatedList)
        }
    }

    // Encryption errors abort the complete DataStore transaction; credentials are never blanked silently.
    private suspend fun saveModelsList(models: List<LlmModel>) {
        withContext(Dispatchers.IO) {
            dataStore.edit { preferences ->
                val existing = gson.fromJson<List<LlmModel>>(
                    preferences[PreferencesKeys.MODELS_LIST] ?: "[]",
                    listType
                ).orEmpty().associateBy { it.id }

                val modelsToSave = models.map { model ->
                    val storedKey = prepareApiKeyForStorage(
                        plainTextKey = model.apiKey.orEmpty(),
                        unavailable = model.apiKeyUnavailable,
                        previousRawKey = existing[model.id]?.apiKey,
                        originalStorageSnapshot = model.apiKeyStorageSnapshot,
                        originalPlainTextSnapshot = model.apiKeyDecryptedSnapshot
                    )
                    model.copy(apiKey = storedKey, apiKeyUnavailable = false)
                }
                preferences[PreferencesKeys.MODELS_LIST] = gson.toJson(modelsToSave)
            }
        }
    }

    /**
     * unavailable=true means decryption failed, not that the user cleared the credential.
     * An already-encrypted value may only be carried forward unchanged for the same record.
     */
    private fun prepareApiKeyForStorage(
        plainTextKey: String,
        unavailable: Boolean,
        previousRawKey: String?,
        originalStorageSnapshot: String?,
        originalPlainTextSnapshot: String?
    ): String {
        if (unavailable) {
            return checkNotNull(previousRawKey?.takeIf { it.isNotBlank() }) {
                "Cannot preserve an unavailable API key because its original stored value is missing."
            }
        }

        if (plainTextKey.isBlank()) return ""

        if (
            originalStorageSnapshot != null &&
            originalStorageSnapshot == previousRawKey &&
            originalPlainTextSnapshot == plainTextKey
        ) {
            return originalStorageSnapshot
        }

        if (plainTextKey.startsWith("encrypted:")) {
            check(plainTextKey == previousRawKey) {
                "Refusing to persist an encrypted API key that does not match the existing record."
            }
            return plainTextKey
        }

        // Do not catch encryption errors. Throwing inside DataStore.edit aborts the whole write.
        return "encrypted:${encryptionUtil.encrypt(plainTextKey).toStorageString()}"
    }

    // ==================== 历史对话 ====================

    // 16. 当前打开的会话 ID Flow（null 表示当前是未保存的新对话）
    //     记录它可以让应用在冷启动后自动恢复上次的对话
    val activeConversationIdFlow: Flow<String?> = dataStore.data.map { preferences ->
        preferences[PreferencesKeys.ACTIVE_CONVERSATION_ID]
    }.distinctUntilChanged()

    // 17. 记住/清除当前会话 ID
    suspend fun setActiveConversationId(conversationId: String?) {
        dataStore.edit { preferences ->
            if (conversationId.isNullOrBlank()) {
                preferences.remove(PreferencesKeys.ACTIVE_CONVERSATION_ID)
            } else {
                preferences[PreferencesKeys.ACTIVE_CONVERSATION_ID] = conversationId
            }
        }
    }

    // ==================== 启动行为 ====================

    // 18. 启动时是否恢复上次对话 Flow（默认 false：每次启动都从新对话开始）
    val resumeLastConversationFlow: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[PreferencesKeys.RESUME_LAST_CONVERSATION] ?: false
    }.distinctUntilChanged()

    // 19. 设置启动时是否恢复上次对话
    suspend fun setResumeLastConversation(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.RESUME_LAST_CONVERSATION] = enabled
        }
    }

    // ==================== Chat performance diagnostics ====================

    // The fastest option is the default and targets about 60 UI releases per second; it is not VSync.
    val streamRefreshModeFlow: Flow<StreamRefreshMode> = dataStore.data.map { preferences ->
        StreamRefreshMode.fromStorageKey(preferences[PreferencesKeys.STREAM_REFRESH_MODE])
    }.distinctUntilChanged()

    suspend fun setStreamRefreshMode(mode: StreamRefreshMode) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.STREAM_REFRESH_MODE] = mode.storageKey
        }
    }

    // ==================== 法律条款同意 ====================

    // 20. 是否已同意法律与隐私政策（缺失时视为未同意）
    val legalAcceptedFlow: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[PreferencesKeys.LEGAL_ACCEPTED] ?: false
    }.distinctUntilChanged()

    // 21. 记录用户已同意法律条款
    suspend fun setLegalAccepted(accepted: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.LEGAL_ACCEPTED] = accepted
        }
    }
}

