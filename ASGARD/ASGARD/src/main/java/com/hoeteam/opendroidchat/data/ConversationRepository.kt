/*
OpenDroidChat Conversation Repository
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.lang.reflect.Type

/**
 * Local conversation archive:
 * files/conversations/index.json       -> lightweight summary index
 * files/conversations/index.version    -> summary-index schema version
 * files/conversations/<id>.json        -> complete conversation
 */
class ConversationRepository(context: Context) {
    private val directory = File(context.applicationContext.filesDir, DIRECTORY_NAME)
    private val indexFile = File(directory, INDEX_FILE_NAME)
    private val indexVersionFile = File(directory, INDEX_VERSION_FILE_NAME)

    private val gson: Gson = GsonBuilder()
        .registerTypeAdapter(McpSegment::class.java, McpSegmentTypeAdapter())
        .create()

    private val conversationType: Type = object : TypeToken<Conversation>() {}.type
    private val summaryListType: Type = object : TypeToken<List<ConversationSummary>>() {}.type

    private val _conversations = MutableStateFlow<List<ConversationSummary>>(emptyList())
    val conversations: StateFlow<List<ConversationSummary>> = _conversations.asStateFlow()

    private val _historyState =
        MutableStateFlow<ConversationHistoryState>(ConversationHistoryState.Loading)
    val historyState: StateFlow<ConversationHistoryState> = _historyState.asStateFlow()

    private val mutex = Mutex()

    @Volatile
    private var indexLoaded = false

    suspend fun refresh() = withContext(Dispatchers.IO) {
        try {
            mutex.withLock { loadIndexLocked() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            _historyState.value = ConversationHistoryState.Failed
        }
    }

    suspend fun load(conversationId: String): Conversation? = withContext(Dispatchers.IO) {
        mutex.withLock { readConversation(conversationFile(conversationId)) }
    }

    suspend fun save(conversation: Conversation) = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadIndexLocked()
            ensureDirectory()
            val summary = conversation.toSummary()
            writeAtomically(conversationFile(conversation.id), gson.toJson(conversation))
            val updated = _conversations.value.filterNot { it.id == summary.id } + summary
            writeIndexLocked(sortSummaries(updated))
        }
    }

    suspend fun rename(conversationId: String, title: String) = withContext(Dispatchers.IO) {
        val normalizedTitle = title.trim()
        require(normalizedTitle.isNotEmpty()) { "Conversation title cannot be blank." }
        mutex.withLock {
            loadIndexLocked()
            val file = conversationFile(conversationId)
            val existing = readConversation(file) ?: return@withLock
            if (existing.title == normalizedTitle) return@withLock
            val updated = existing.copy(title = normalizedTitle)
            writeAtomically(file, gson.toJson(updated))
            val summaries = _conversations.value.filterNot { it.id == conversationId } + updated.toSummary()
            writeIndexLocked(sortSummaries(summaries))
        }
    }

    suspend fun setPinned(conversationId: String, isPinned: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadIndexLocked()
            val file = conversationFile(conversationId)
            val existing = readConversation(file) ?: return@withLock
            if (existing.legacyIsPinned == isPinned) return@withLock
            val updated = existing.copy(legacyIsPinned = isPinned)
            writeAtomically(file, gson.toJson(updated))
            val summaries = _conversations.value.filterNot { it.id == conversationId } + updated.toSummary()
            writeIndexLocked(sortSummaries(summaries))
        }
    }

    suspend fun delete(conversationId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadIndexLocked()
            conversationFile(conversationId).delete()
            writeIndexLocked(_conversations.value.filterNot { it.id == conversationId })
        }
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureDirectory()
            val files = directory.listFiles()
                ?: throw IOException("Unable to enumerate the conversation archive.")
            files.forEach { it.delete() }
            indexLoaded = true
            publish(emptyList())
        }
    }

    private fun loadIndexLocked() {
        if (indexLoaded) return
        ensureDirectory()
        val cached = readIndex()
        val cachedVersion = readIndexVersion()
        if (cached != null && cachedVersion == INDEX_SCHEMA_VERSION) {
            publish(sortSummaries(cached))
        } else {
            // The 0.7 summary index did not contain isPinned. Rebuild once from
            // full conversation files before accepting the new index schema.
            rebuildIndexLocked()
        }
        indexLoaded = true
    }

    private fun rebuildIndexLocked() {
        val files = directory.listFiles()
            ?: throw IOException("Unable to enumerate the conversation archive.")
        val summaries = files
            .filter { it.isFile && it.name.endsWith(FILE_SUFFIX) && it.name != INDEX_FILE_NAME }
            .mapNotNull { file -> readConversation(file)?.toSummary() }
        writeIndexLocked(sortSummaries(summaries))
    }

    private fun readIndex(): List<ConversationSummary>? {
        if (!indexFile.exists()) return null
        return try {
            gson.fromJson<List<ConversationSummary>>(indexFile.readText(), summaryListType)
        } catch (_: Exception) {
            null
        }
    }

    private fun readIndexVersion(): Int? {
        if (!indexVersionFile.exists()) return null
        return try {
            indexVersionFile.readText().trim().toIntOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun readConversation(file: File): Conversation? {
        if (!file.exists()) return null
        return try {
            gson.fromJson<Conversation>(file.readText(), conversationType)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeIndexLocked(summaries: List<ConversationSummary>) {
        ensureDirectory()
        writeAtomically(indexFile, gson.toJson(summaries, summaryListType))
        writeAtomically(indexVersionFile, INDEX_SCHEMA_VERSION.toString())
        publish(summaries)
    }

    private fun sortSummaries(summaries: List<ConversationSummary>): List<ConversationSummary> =
        summaries.sortedWith(
            compareByDescending<ConversationSummary> { it.isPinned }
                .thenByDescending { it.updatedAt }
        )

    private fun publish(summaries: List<ConversationSummary>) {
        _conversations.value = summaries
        _historyState.value = ConversationHistoryState.Loaded(summaries)
    }

    private fun conversationFile(conversationId: String) =
        File(directory, conversationId + FILE_SUFFIX)

    private fun ensureDirectory() {
        if (!directory.exists()) {
            check(directory.mkdirs() || directory.isDirectory) {
                "Unable to create the conversation archive."
            }
        }
        check(directory.isDirectory) { "Conversation archive path is not a directory." }
    }

    private fun writeAtomically(target: File, content: String) {
        val temp = File(directory, target.name + TEMP_SUFFIX)
        temp.writeText(content)
        if (temp.renameTo(target)) return
        target.delete()
        if (temp.renameTo(target)) return
        temp.copyTo(target, overwrite = true)
        temp.delete()
    }

    private companion object {
        const val DIRECTORY_NAME = "conversations"
        const val INDEX_FILE_NAME = "index.json"
        const val INDEX_VERSION_FILE_NAME = "index.version"
        const val INDEX_SCHEMA_VERSION = 2
        const val FILE_SUFFIX = ".json"
        const val TEMP_SUFFIX = ".tmp"
    }
}
