package com.hoeteam.opendroidchat.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.security.KeyStore
import com.hoeteam.opendroidchat.data.LlmProvider
import com.hoeteam.opendroidchat.data.LlmModel
import com.hoeteam.opendroidchat.data.Message
import com.hoeteam.opendroidchat.data.Sender
import com.hostheges.asitdo.ApiKeyStore
import com.hostheges.asitdo.AppSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * One-time, read-only importer for the previous Asitdo Room database and secure settings.
 *
 * The old database and the original Keystore alias are deliberately never deleted or modified.
 * A completion marker is written only after every imported conversation has been saved.
 */
class AsitdoLegacyMigrator(
    private val context: Context,
    private val settingsRepository: SettingsRepository = SettingsRepository.get(context)
) {
    suspend fun migrate(): MigrationReport = withContext(Dispatchers.IO) {
        val marker = context.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)
        if (marker.getBoolean(MIGRATION_COMPLETE, false)) {
            return@withContext MigrationReport(alreadyCompleted = true)
        }

        val legacySettings = AppSettingsStore(context).settings.first()
        val legacyKeyStore = ApiKeyStore(context)
        val oldKeyExists = legacyKeyStore.hasKey()
        // ApiKeyStore.read() can create a replacement key if its alias is missing.
        // Check the existing alias first so a broken/missing Keystore entry is never silently replaced.
        val androidKeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val legacyAliasExists = androidKeyStore.containsAlias(LEGACY_API_KEY_ALIAS)
        check(!oldKeyExists || legacyAliasExists) {
            "The original Asitdo Android Keystore alias is missing; refusing to generate a replacement."
        }
        val legacyApiKey = if (oldKeyExists) legacyKeyStore.read() else null

        // Do not claim migration succeeded if the old ciphertext exists but cannot be decrypted.
        // The original key record and Room database remain untouched, so a later retry is safe.
        check(!oldKeyExists || !legacyApiKey.isNullOrBlank()) {
            "The existing Asitdo API key could not be decrypted; the original key was left untouched."
        }

        val settings = settingsRepository
        // Existing users have already used Asitdo; do not show the upstream first-run legal gate
        // or check for upstream OpenDroidChat updates from this forked client.
        settings.setLegalAccepted(true)
        settings.setAutoUpdateCheck(false)
        val stableModelId = LEGACY_MODEL_ID
        // Preserve model settings even when the user had not saved an API key yet.
        // The key is an independent secret and is only migrated when the old entry decrypts.
        val importedModel = LlmModel(
            id = stableModelId,
            name = "DeepSeek",
            provider = LlmProvider.DeepSeek,
            apiKey = legacyApiKey.orEmpty(),
            modelName = legacySettings.defaultModel.ifBlank { "deepseek-flash" },
            systemPrompt = legacySettings.systemPrompt,
            customApiUrl = legacySettings.baseUrl.trim().ifBlank { "https://api.deepseek.com" },
            useStream = true,
            enableThinking = true,
            reasoningEffort = "high",
            maxOutputTokens = legacySettings.maxOutputTokens,
            temperature = legacySettings.temperature.toDouble()
        )
        settings.addOrUpdateModel(importedModel)
        if (!legacyApiKey.isNullOrBlank()) {
            val persistedModel = settings.allModelsFlow.first()
                .firstOrNull { it.id == stableModelId }
            check(
                persistedModel != null &&
                    !persistedModel.apiKeyUnavailable &&
                    persistedModel.apiKey == legacyApiKey
            ) {
                "The migrated API key could not be decrypted from the new SettingsRepository; migration remains retryable."
            }
        }
        settings.setCurrentModel(stableModelId)
        when (legacySettings.themeMode.lowercase()) {
            "dark" -> settings.setDarkTheme(true)
            "light" -> settings.setDarkTheme(false)
            // "system" is the default behavior of the new app; do not force a theme.
        }

        val conversations = readLegacyRoomConversations(context, stableModelId, legacySettings.defaultModel)
        val repository = ConversationRepository(context)
        conversations.forEach { repository.save(it) }
        repository.refresh()
        verifyImportedConversations(repository, conversations)

        val newest = conversations.maxByOrNull { it.updatedAt }
        if (newest != null) {
            settings.setActiveConversationId(newest.id)
            settings.setResumeLastConversation(true)
        }

        check(
            marker.edit()
                .putBoolean(MIGRATION_COMPLETE, true)
                .putLong("completed_at", System.currentTimeMillis())
                .putInt("conversation_count", conversations.size)
                .putInt("message_count", conversations.sumOf { it.messages.size })
                .putBoolean("api_key_imported", !legacyApiKey.isNullOrBlank())
                .commit()
        ) { "Could not persist the Asitdo migration completion marker." }

        MigrationReport(
            alreadyCompleted = false,
            conversationsImported = conversations.size,
            messagesImported = conversations.sumOf { it.messages.size },
            apiKeyImported = !legacyApiKey.isNullOrBlank()
        )
    }

    /**
     * Validate the target archive before declaring migration complete. A failed check leaves
     * the original Room database and KeyStore entry untouched and the migration retryable.
     */
    private suspend fun verifyImportedConversations(
        repository: ConversationRepository,
        expected: List<Conversation>
    ) {
        expected.forEach { source ->
            val imported = checkNotNull(repository.load(source.id)) {
                "Imported conversation ${source.id} cannot be read back."
            }
            check(imported.id == source.id && imported.title == source.title) {
                "Conversation identity changed during migration: ${source.id}"
            }
            check(imported.createdAt == source.createdAt && imported.updatedAt == source.updatedAt) {
                "Conversation timestamps changed during migration: ${source.id}"
            }
            check(
                imported.legacyIsPinned == source.legacyIsPinned &&
                    imported.legacyModelId == source.legacyModelId &&
                    imported.legacyThinkingEnabled == source.legacyThinkingEnabled &&
                    imported.legacyReasoningEffort == source.legacyReasoningEffort &&
                    imported.legacySystemPrompt == source.legacySystemPrompt
            ) { "Conversation settings changed during migration: ${source.id}" }
            check(imported.messages.size == source.messages.size) {
                "Message count changed during migration: ${source.id}"
            }

            source.messages.zip(imported.messages).forEachIndexed { index, pair ->
                val before = pair.first
                val after = pair.second
                check(
                    before.id == after.id &&
                        before.text == after.text &&
                        before.sender == after.sender &&
                        before.timestamp == after.timestamp &&
                        before.reasoningText == after.reasoningText &&
                        before.isError == after.isError &&
                        before.legacyStatus == after.legacyStatus &&
                        before.legacyModelId == after.legacyModelId &&
                        before.legacyReasoningEffort == after.legacyReasoningEffort &&
                        before.promptTokens == after.promptTokens &&
                        before.completionTokens == after.completionTokens &&
                        after.selectedFile == null &&
                        after.segments.isEmpty() &&
                        !after.isStreaming &&
                        !after.isThinkingStreaming
                ) {
                    "Message data or order changed during migration: conversation=${source.id}, index=$index, messageId=${before.id}"
                }
            }
        }
    }

    private fun readLegacyRoomConversations(
        context: Context,
        migratedModelId: String,
        migratedModelName: String
    ): List<Conversation> {
        val databaseFile = context.getDatabasePath(LEGACY_DATABASE_NAME)
        if (!databaseFile.exists()) return emptyList()

        val db = SQLiteDatabase.openDatabase(
            databaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        return db.use { database ->
            check(hasTable(database, "conversations") && hasTable(database, "messages")) {
                "The legacy Asitdo database is missing the conversations or messages table; refusing to mark migration complete."
            }
            val results = mutableListOf<Conversation>()
                database.rawQuery(
                    """
                    SELECT id, title, isPinned, createdAt, updatedAt, modelId,
                           thinkingEnabled, reasoningEffort, systemPrompt
                    FROM conversations
                    ORDER BY createdAt, id
                    """.trimIndent(),
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val oldId = cursor.stringOrNull("id") ?: continue
                        val messages = readMessages(database, oldId)
                        results += Conversation(
                            id = oldId,
                            title = cursor.stringOrNull("title").orEmpty(),
                            createdAt = cursor.longOr("createdAt", 0L),
                            updatedAt = cursor.longOr("updatedAt", 0L),
                            modelId = migratedModelId.takeIf { it.isNotBlank() },
                            modelName = migratedModelName,
                            messages = messages,
                            legacyIsPinned = cursor.intOr("isPinned", 0) != 0,
                            legacyModelId = cursor.stringOrNull("modelId"),
                            legacyThinkingEnabled = cursor.intOr("thinkingEnabled", 0) != 0,
                            legacyReasoningEffort = cursor.stringOrNull("reasoningEffort"),
                            legacySystemPrompt = cursor.stringOrNull("systemPrompt")
                        )
                    }
                }
            results
        }
    }

    private fun readMessages(database: SQLiteDatabase, conversationId: String): List<Message> {
        val results = mutableListOf<Message>()
        database.rawQuery(
            """
            SELECT id, role, content, reasoningContent, modelId, reasoningEffort,
                   promptTokens, completionTokens, status, createdAt
            FROM messages
            WHERE conversationId = ?
            ORDER BY createdAt, id
            """.trimIndent(),
            arrayOf(conversationId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val status = cursor.stringOrNull("status") ?: "complete"
                results += Message(
                    id = cursor.longOr("id", System.currentTimeMillis()),
                    text = cursor.stringOrNull("content").orEmpty(),
                    sender = if (cursor.stringOrNull("role").equals("user", ignoreCase = true)) {
                        Sender.USER
                    } else {
                        Sender.LLM
                    },
                    timestamp = cursor.longOr("createdAt", 0L),
                    reasoningText = cursor.stringOrNull("reasoningContent")?.takeIf { it.isNotBlank() },
                    isError = status in setOf("failed", "interrupted", "streaming"),
                    legacyStatus = status,
                    legacyModelId = cursor.stringOrNull("modelId"),
                    legacyReasoningEffort = cursor.stringOrNull("reasoningEffort"),
                    promptTokens = cursor.intNullable("promptTokens"),
                    completionTokens = cursor.intNullable("completionTokens")
                )
            }
        }
        return results
    }

    private fun hasTable(database: SQLiteDatabase, table: String): Boolean =
        database.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(table)
        ).use { it.moveToFirst() }

    private fun Cursor.stringOrNull(name: String): String? {
        val index = getColumnIndex(name)
        return if (index < 0 || isNull(index)) null else getString(index)
    }

    private fun Cursor.longOr(name: String, default: Long): Long {
        val index = getColumnIndex(name)
        return if (index < 0 || isNull(index)) default else getLong(index)
    }

    private fun Cursor.intOr(name: String, default: Int): Int {
        val index = getColumnIndex(name)
        return if (index < 0 || isNull(index)) default else getInt(index)
    }

    private fun Cursor.intNullable(name: String): Int? {
        val index = getColumnIndex(name)
        return if (index < 0 || isNull(index)) null else getInt(index)
    }

    data class MigrationReport(
        val alreadyCompleted: Boolean,
        val conversationsImported: Int = 0,
        val messagesImported: Int = 0,
        val apiKeyImported: Boolean = false
    )

    private companion object {
        const val LEGACY_DATABASE_NAME = "asitdo.db"
        const val MIGRATION_PREFS = "asitdo_migration"
        const val MIGRATION_COMPLETE = "opendroidchat_migration_v1"
        const val LEGACY_MODEL_ID = "asitdo-deepseek-primary"
        const val LEGACY_API_KEY_ALIAS = "asitdo_api_key_v1"
    }
}
