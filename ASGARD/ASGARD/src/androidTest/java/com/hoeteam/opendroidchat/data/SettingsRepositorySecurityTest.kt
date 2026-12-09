package com.hoeteam.opendroidchat.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SettingsRepositorySecurityTest {
    private lateinit var context: Context
    private val gson = Gson()
    private val modelKey = stringPreferencesKey("llm_models_list")
    private val mcpKey = stringPreferencesKey("mcp_servers_list")

    @Before
    fun setUp() {
        runBlocking {
            context = InstrumentationRegistry.getInstrumentation().targetContext
            context.dataStore.edit { preferences ->
                preferences.remove(modelKey)
                preferences.remove(mcpKey)
            }
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            context.dataStore.edit { preferences ->
                preferences.remove(modelKey)
                preferences.remove(mcpKey)
            }
        }
    }

    @Test
    fun failedModelKeyDecryptCannotEraseCiphertextWhenAnotherModelIsEdited() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "existing-secret")
        val existing = model(id = "existing-model", apiKey = originalCiphertext)
        writeRaw(modelKey, gson.toJson(listOf(existing)))

        val repository = SettingsRepository(context, FakeApiKeyCipher(failDecrypt = true))
        val loaded = repository.allModelsFlow.first().single()
        assertEquals("", loaded.apiKey)
        assertTrue(loaded.apiKeyUnavailable)

        repository.addOrUpdateModel(
            model(id = "new-model", apiKey = "new-secret")
        )

        val raw = readRaw(modelKey)
        val stored = gson.fromJson<List<LlmModel>>(
            raw,
            object : TypeToken<List<LlmModel>>() {}.type
        )
        assertEquals(originalCiphertext, stored.first { it.id == "existing-model" }.apiKey)
        assertTrue(stored.first { it.id == "new-model" }.apiKey.startsWith("encrypted:"))
        assertFalse(raw.contains("apiKeyUnavailable"))
    }

    @Test
    fun failedMcpKeyDecryptCannotEraseCiphertextWhenServerIsToggled() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "mcp-secret")
        val server = McpServer(
            id = "mcp-server",
            name = "Test MCP",
            url = "https://example.invalid/mcp",
            apiKey = originalCiphertext
        )
        writeRaw(mcpKey, gson.toJson(listOf(server)))

        val repository = SettingsRepository(context, FakeApiKeyCipher(failDecrypt = true))
        val loaded = repository.mcpServersFlow.first().single()
        assertEquals("", loaded.apiKey)
        assertTrue(loaded.apiKeyUnavailable)

        repository.setMcpServerEnabled(server.id, false)

        val stored = gson.fromJson<List<McpServer>>(
            readRaw(mcpKey),
            object : TypeToken<List<McpServer>>() {}.type
        ).single()
        assertEquals(originalCiphertext, stored.apiKey)
        assertFalse(stored.enabled)
    }

    @Test
    fun unrelatedModelEditDoesNotReencryptAnExistingKey() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "keep-existing-key")
        writeRaw(
            modelKey,
            gson.toJson(listOf(model(id = "existing", apiKey = originalCiphertext)))
        )

        val repository = SettingsRepository(context, FakeApiKeyCipher(failEncrypt = true))
        val loaded = repository.allModelsFlow.first().single()
        repository.addOrUpdateModel(loaded.copy(name = "Renamed model"))

        val stored = gson.fromJson<List<LlmModel>>(
            readRaw(modelKey),
            object : TypeToken<List<LlmModel>>() {}.type
        ).single()
        assertEquals(originalCiphertext, stored.apiKey)
        assertEquals("Renamed model", stored.name)
    }

    @Test
    fun mcpToggleDoesNotReencryptAnExistingKey() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "keep-existing-mcp-key")
        val server = McpServer(
            id = "existing-mcp",
            name = "Existing MCP",
            url = "https://example.invalid/mcp",
            apiKey = originalCiphertext
        )
        writeRaw(mcpKey, gson.toJson(listOf(server)))

        val repository = SettingsRepository(context, FakeApiKeyCipher(failEncrypt = true))
        repository.mcpServersFlow.first()
        repository.setMcpServerEnabled(server.id, false)

        val stored = gson.fromJson<List<McpServer>>(
            readRaw(mcpKey),
            object : TypeToken<List<McpServer>>() {}.type
        ).single()
        assertEquals(originalCiphertext, stored.apiKey)
        assertFalse(stored.enabled)
    }

    @Test
    fun encryptionFailureAbortsWholeModelListTransaction() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "keep-this-secret")
        writeRaw(
            modelKey,
            gson.toJson(listOf(model(id = "original", apiKey = originalCiphertext)))
        )
        val before = readRaw(modelKey)

        val repository = SettingsRepository(context, FakeApiKeyCipher(failEncrypt = true))
        val failure = runCatching {
            repository.addOrUpdateModel(model(id = "new", apiKey = "cannot-encrypt"))
        }

        assertTrue("Encryption failure must fail the save", failure.isFailure)
        assertEquals("DataStore must keep the previous JSON intact", before, readRaw(modelKey))
    }

    @Test
    fun encryptionFailureAbortsWholeMcpListTransaction() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "keep-this-mcp-secret")
        writeRaw(
            mcpKey,
            gson.toJson(
                listOf(
                    McpServer(
                        id = "original",
                        name = "Existing",
                        url = "https://example.invalid/mcp",
                        apiKey = originalCiphertext
                    )
                )
            )
        )
        val before = readRaw(mcpKey)

        val repository = SettingsRepository(context, FakeApiKeyCipher(failEncrypt = true))
        val failure = runCatching {
            repository.addOrUpdateMcpServer(
                McpServer(
                    id = "new",
                    name = "New",
                    url = "https://example.invalid/new",
                    apiKey = "cannot-encrypt"
                )
            )
        }

        assertTrue("Encryption failure must fail the save", failure.isFailure)
        assertEquals("DataStore must keep the previous JSON intact", before, readRaw(mcpKey))
    }

    @Test
    fun userCanStillExplicitlyClearASuccessfullyDecryptedMcpKey() = runBlocking {
        val writer = FakeApiKeyCipher()
        val server = McpServer(
            id = "clearable",
            name = "Clearable",
            url = "https://example.invalid/mcp",
            apiKey = encrypted(writer, "clear-me")
        )
        writeRaw(mcpKey, gson.toJson(listOf(server)))

        val repository = SettingsRepository(context, FakeApiKeyCipher())
        val loaded = repository.mcpServersFlow.first().single()
        assertFalse(loaded.apiKeyUnavailable)
        assertEquals("clear-me", loaded.apiKey)

        repository.addOrUpdateMcpServer(loaded.copy(apiKey = ""))

        val stored = gson.fromJson<List<McpServer>>(
            readRaw(mcpKey),
            object : TypeToken<List<McpServer>>() {}.type
        ).single()
        assertEquals("", stored.apiKey)
    }

    @Test
    fun failedModelKeyDecryptCannotEraseCiphertextWhenThatSameModelIsRenamed() = runBlocking {
        val writer = FakeApiKeyCipher()
        val originalCiphertext = encrypted(writer, "rename-safe-secret")
        writeRaw(modelKey, gson.toJson(listOf(model(id = "rename-me", apiKey = originalCiphertext))))

        val repository = SettingsRepository(context, FakeApiKeyCipher(failDecrypt = true))
        val loaded = repository.allModelsFlow.first().single()
        assertTrue(loaded.apiKeyUnavailable)

        repository.addOrUpdateModel(loaded.copy(name = "Renamed without touching key"))

        val stored = gson.fromJson<List<LlmModel>>(
            readRaw(modelKey),
            object : TypeToken<List<LlmModel>>() {}.type
        ).single()
        assertEquals("Renamed without touching key", stored.name)
        assertEquals("The original unreadable ciphertext must survive an unrelated edit", originalCiphertext, stored.apiKey)
    }

    @Test
    fun cancellationDuringMcpKeyDecryptionIsPropagated() = runBlocking {
        val writer = FakeApiKeyCipher()
        val server = McpServer(
            id = "cancelled-mcp",
            name = "Cancellation test",
            url = "https://example.invalid/mcp",
            apiKey = encrypted(writer, "mcp-secret")
        )
        writeRaw(mcpKey, gson.toJson(listOf(server)))

        val repository = SettingsRepository(
            context,
            FakeApiKeyCipher(cancelDecrypt = true)
        )
        val failure = runCatching { repository.mcpServersFlow.first() }

        assertTrue(
            "MCP key decryption must propagate coroutine cancellation",
            failure.exceptionOrNull() is CancellationException
        )
    }

    @Test
    fun decryptDoesNotGenerateReplacementWhenKeystoreAliasIsMissing() {
        val alias = "asitdo-test-${UUID.randomUUID()}"
        val util = KeyStoreEncryptionUtil(alias)
        try {
            val oldCiphertext = util.encrypt("old-key")
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.deleteEntry(alias)
            assertFalse(store.containsAlias(alias))

            val failure = runCatching { util.decrypt(oldCiphertext) }
            assertTrue("Decrypt must fail when the original alias is missing", failure.isFailure)

            val reloaded = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse("Decrypt must not create a replacement alias", reloaded.containsAlias(alias))

            // Explicitly entering/saving a new key is allowed to create a fresh alias.
            val newCiphertext = util.encrypt("new-key")
            assertEquals("new-key", util.decrypt(newCiphertext))
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(alias)) deleteEntry(alias)
            }
        }
    }

    private suspend fun writeRaw(key: Preferences.Key<String>, value: String) {
        context.dataStore.edit { it[key] = value }
    }

    private suspend fun readRaw(key: Preferences.Key<String>): String =
        context.dataStore.data.first()[key].orEmpty()

    private fun encrypted(cipher: ApiKeyCipher, plainText: String): String =
        "encrypted:${cipher.encrypt(plainText).toStorageString()}"

    private fun model(id: String, apiKey: String) = LlmModel(
        id = id,
        name = id,
        provider = LlmProvider.DeepSeek,
        apiKey = apiKey,
        modelName = "deepseek-chat",
        systemPrompt = ""
    )

    private class FakeApiKeyCipher(
        private val failDecrypt: Boolean = false,
        private val failEncrypt: Boolean = false,
        private val cancelDecrypt: Boolean = false
    ) : ApiKeyCipher {
        override fun encrypt(plainText: String): CiphertextWrapper {
            check(!failEncrypt) { "Injected API key encryption failure" }
            return CiphertextWrapper(
                ciphertext = "test:$plainText".toByteArray(Charsets.UTF_8),
                iv = byteArrayOf(1, 2, 3, 4)
            )
        }

        override fun decrypt(wrapper: CiphertextWrapper): String {
            if (cancelDecrypt) {
                throw CancellationException("Injected API key decryption cancellation")
            }
            check(!failDecrypt) { "Injected API key decryption failure" }
            val encoded = String(wrapper.ciphertext, Charsets.UTF_8)
            check(encoded.startsWith("test:")) { "Unexpected test ciphertext" }
            return encoded.removePrefix("test:")
        }
    }
}
