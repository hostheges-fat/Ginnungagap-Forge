package com.hoeteam.opendroidchat.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hostheges.asitdo.ApiKeyStore
import com.hostheges.asitdo.AppSettingsStore
import kotlinx.coroutines.flow.first
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AsitdoLegacyMigratorTest {
    @Test
    fun importsLegacyApiKeySettingsAndTranscriptWithoutDeletingSource() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        resetLegacyFixture(context)

        val legacyKey = "as-it-do-test-api-key"
        val keyStore = ApiKeyStore(context)
        keyStore.save(legacyKey)

        val oldSettings = AppSettingsStore(context)
        oldSettings.updateBaseUrl("https://api.deepseek.com")
        oldSettings.updateDefaultModel("deepseek-chat")
        oldSettings.updateSystemPrompt("Legacy system prompt")
        oldSettings.updateMaxOutputTokens(8192)
        oldSettings.updateTemperature(0.7f)

        val dbFile = context.getDatabasePath("asitdo.db")
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.execSQL(
            """
            CREATE TABLE conversations (
                id TEXT NOT NULL PRIMARY KEY,
                title TEXT NOT NULL,
                isPinned INTEGER NOT NULL,
                createdAt INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL,
                modelId TEXT NOT NULL,
                thinkingEnabled INTEGER NOT NULL,
                reasoningEffort TEXT,
                systemPrompt TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER NOT NULL PRIMARY KEY,
                conversationId TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                reasoningContent TEXT NOT NULL,
                modelId TEXT,
                reasoningEffort TEXT,
                promptTokens INTEGER,
                completionTokens INTEGER,
                status TEXT NOT NULL,
                createdAt INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.insertOrThrow(
            "conversations",
            null,
            ContentValues().apply {
                put("id", "legacy-thread-1")
                put("title", "Legacy DeepSeek thread")
                put("isPinned", 1)
                put("createdAt", 1000L)
                put("updatedAt", 3000L)
                put("modelId", "legacy-deepseek-model")
                put("thinkingEnabled", 1)
                put("reasoningEffort", "high")
                put("systemPrompt", "Conversation-level system prompt")
            }
        )
        db.insertOrThrow(
            "messages",
            null,
            ContentValues().apply {
                put("id", 101L)
                put("conversationId", "legacy-thread-1")
                put("role", "user")
                put("content", "Hello Asitdo")
                put("reasoningContent", "")
                put("status", "complete")
                put("createdAt", 1000L)
            }
        )
        db.insertOrThrow(
            "messages",
            null,
            ContentValues().apply {
                put("id", 102L)
                put("conversationId", "legacy-thread-1")
                put("role", "assistant")
                put("content", "Hello from the migrated client.")
                put("reasoningContent", "I should answer clearly.")
                put("modelId", "legacy-deepseek-model")
                put("reasoningEffort", "high")
                put("promptTokens", 12)
                put("completionTokens", 24)
                put("status", "stopped")
                put("createdAt", 2000L)
            }
        )
        db.close()

        val settingsRepository = SettingsRepository(context)
        val report = AsitdoLegacyMigrator(context, settingsRepository).migrate()

        assertFalse(report.alreadyCompleted)
        assertEquals(1, report.conversationsImported)
        assertEquals(2, report.messagesImported)
        assertTrue(report.apiKeyImported)

        val migratedConversation = ConversationRepository(context).load("legacy-thread-1")
        assertNotNull(migratedConversation)
        assertEquals(2, migratedConversation!!.messages.size)
        assertEquals("Hello Asitdo", migratedConversation.messages[0].text)
        val assistantMessage = migratedConversation.messages[1]
        assertEquals("Hello from the migrated client.", assistantMessage.text)
        assertEquals("I should answer clearly.", assistantMessage.reasoningText)
        assertEquals("stopped", assistantMessage.legacyStatus)
        assertEquals(12, assistantMessage.promptTokens)
        assertEquals(24, assistantMessage.completionTokens)
        assertEquals("high", assistantMessage.legacyReasoningEffort)
        assertTrue(migratedConversation.legacyIsPinned)
        assertEquals("Conversation-level system prompt", migratedConversation.legacySystemPrompt)

        // The old key remains readable, and the new client has its own encrypted copy.
        assertEquals(legacyKey, keyStore.read())
        val importedModel = settingsRepository.allModelsFlow.first()
            .first { it.id == "asitdo-deepseek-primary" }
        assertEquals(legacyKey, importedModel.apiKey)
        assertEquals(8192, importedModel.maxOutputTokens)
        assertEquals(0.7, importedModel.temperature!!, 0.0001)

        // The source database is deliberately retained as the rollback copy.
        assertTrue(dbFile.exists())
        val secondRun = AsitdoLegacyMigrator(context, settingsRepository).migrate()
        assertTrue(secondRun.alreadyCompleted)

        // An existing but incompatible Room database must never be mistaken for empty history.
        val migrationPreferences = context.getSharedPreferences("asitdo_migration", 0)
        assertTrue(migrationPreferences.getBoolean("opendroidchat_migration_v1", false))
        assertTrue(migrationPreferences.edit().remove("opendroidchat_migration_v1").commit())

        val incompatibleDb = SQLiteDatabase.openDatabase(
            dbFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READWRITE
        )
        incompatibleDb.execSQL("DROP TABLE messages")
        incompatibleDb.close()

        val rejected = try {
            AsitdoLegacyMigrator(context, settingsRepository).migrate()
            false
        } catch (_: IllegalStateException) {
            true
        }
        assertTrue("A missing legacy messages table must reject migration", rejected)
        assertFalse(
            "A failed import must remain retryable",
            migrationPreferences.getBoolean("opendroidchat_migration_v1", false)
        )
        assertTrue("The legacy Room file must remain available for recovery", dbFile.exists())
    }

    @Test
    fun destinationApiKeyEncryptionFailureLeavesMigrationRetryableAndPreservesLegacyKey() = runBlocking {
        assertMigrationCanRetryAfterCredentialFailure(failEncrypt = true, failDecrypt = false)
    }

    @Test
    fun destinationApiKeyReadBackFailureLeavesMigrationRetryableAndPreservesLegacyKey() = runBlocking {
        assertMigrationCanRetryAfterCredentialFailure(failEncrypt = false, failDecrypt = true)
    }

    private suspend fun assertMigrationCanRetryAfterCredentialFailure(
        failEncrypt: Boolean,
        failDecrypt: Boolean
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        resetLegacyFixture(context)

        val legacyKey = "asitdo-migration-${UUID.randomUUID()}"
        ApiKeyStore(context).save(legacyKey)
        val oldSettings = AppSettingsStore(context)
        oldSettings.updateBaseUrl("https://api.deepseek.com")
        oldSettings.updateDefaultModel("deepseek-chat")
        oldSettings.updateSystemPrompt("Retryable migration test")
        oldSettings.updateMaxOutputTokens(4096)
        oldSettings.updateTemperature(0.6f)
        val legacyDatabase = createEmptyLegacyDatabase(context)

        val failingRepository = SettingsRepository(
            context,
            MigrationTestCipher(failEncrypt = failEncrypt, failDecrypt = failDecrypt)
        )
        val migrationFailure = runCatching {
            AsitdoLegacyMigrator(context, failingRepository).migrate()
        }

        assertTrue("Injected destination credential failure must abort migration", migrationFailure.isFailure)
        val marker = context.getSharedPreferences("asitdo_migration", 0)
        assertFalse(
            "A failed destination key write/read-back must not mark migration complete",
            marker.getBoolean("opendroidchat_migration_v1", false)
        )
        assertEquals(
            "The source API Key must remain decryptable after destination failure",
            legacyKey,
            ApiKeyStore(context).read()
        )
        assertTrue("The legacy database must remain available for retry", legacyDatabase.exists())

        if (failDecrypt) {
            val failedModel = failingRepository.allModelsFlow.first()
                .single { it.id == "asitdo-deepseek-primary" }
            assertTrue(
                "Failed destination read-back must remain distinguishable from an empty key",
                failedModel.apiKeyUnavailable
            )
        }

        val retryRepository = SettingsRepository(context)
        val retryReport = AsitdoLegacyMigrator(context, retryRepository).migrate()
        assertFalse(retryReport.alreadyCompleted)
        assertTrue(retryReport.apiKeyImported)

        val restoredModel = retryRepository.allModelsFlow.first()
            .single { it.id == "asitdo-deepseek-primary" }
        assertEquals("A clean retry must recover the original API Key", legacyKey, restoredModel.apiKey)
        assertFalse(restoredModel.apiKeyUnavailable)
        assertTrue(marker.getBoolean("opendroidchat_migration_v1", false))
        assertTrue("The original database remains as a rollback copy", legacyDatabase.exists())
    }

    private suspend fun resetLegacyFixture(context: android.content.Context) {
        context.getSharedPreferences("asitdo_migration", 0).edit().clear().commit()
        context.getSharedPreferences("asitdo_secure_settings", 0).edit().clear().commit()
        context.getSharedPreferences("settings", 0).edit().clear().commit()
        context.getSharedPreferences("asitdo_settings", 0).edit().clear().commit()
        context.deleteDatabase("asitdo.db")
        context.getDir("conversations", 0).deleteRecursively()
        context.filesDir.resolve("conversations").deleteRecursively()
        context.dataStore.edit { preferences ->
            preferences.remove(stringPreferencesKey("llm_models_list"))
            preferences.remove(stringPreferencesKey("mcp_servers_list"))
            preferences.remove(stringPreferencesKey("current_model_id"))
            preferences.remove(stringPreferencesKey("active_conversation_id"))
        }
    }

    private fun createEmptyLegacyDatabase(context: android.content.Context): java.io.File {
        val databaseFile = context.getDatabasePath("asitdo.db")
        databaseFile.parentFile?.mkdirs()
        val database = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        database.execSQL(
            """
            CREATE TABLE conversations (
                id TEXT NOT NULL PRIMARY KEY,
                title TEXT NOT NULL,
                isPinned INTEGER NOT NULL,
                createdAt INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL,
                modelId TEXT NOT NULL,
                thinkingEnabled INTEGER NOT NULL,
                reasoningEffort TEXT,
                systemPrompt TEXT NOT NULL
            )
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER NOT NULL PRIMARY KEY,
                conversationId TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                reasoningContent TEXT NOT NULL,
                modelId TEXT,
                reasoningEffort TEXT,
                promptTokens INTEGER,
                completionTokens INTEGER,
                status TEXT NOT NULL,
                createdAt INTEGER NOT NULL
            )
            """.trimIndent()
        )
        database.close()
        return databaseFile
    }

    private class MigrationTestCipher(
        private val failEncrypt: Boolean,
        private val failDecrypt: Boolean
    ) : ApiKeyCipher {
        override fun encrypt(plainText: String): CiphertextWrapper {
            check(!failEncrypt) { "Injected migration destination encryption failure" }
            return CiphertextWrapper(
                ciphertext = "migration-test:$plainText".toByteArray(Charsets.UTF_8),
                iv = byteArrayOf(2, 4, 6, 8)
            )
        }

        override fun decrypt(wrapper: CiphertextWrapper): String {
            check(!failDecrypt) { "Injected migration destination read-back failure" }
            val encoded = String(wrapper.ciphertext, Charsets.UTF_8)
            check(encoded.startsWith("migration-test:"))
            return encoded.removePrefix("migration-test:")
        }
    }

}
