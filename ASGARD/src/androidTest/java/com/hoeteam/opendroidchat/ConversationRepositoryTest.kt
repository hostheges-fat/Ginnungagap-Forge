package com.hoeteam.opendroidchat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hoeteam.opendroidchat.data.Conversation
import com.hoeteam.opendroidchat.data.ConversationHistoryState
import com.hoeteam.opendroidchat.data.ConversationRepository
import com.hoeteam.opendroidchat.data.Message
import com.hoeteam.opendroidchat.data.Sender
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 历史对话文件存储的仪器测试：验证保存、读取、排序、删除与索引重建。
 */
@RunWith(AndroidJUnit4::class)
class ConversationRepositoryTest {

    private lateinit var directory: File
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        directory = File(context.filesDir, "conversations")
        directory.deleteRecursively()

        repository = ConversationRepository(context)
        repository.refresh()
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun historyStateDistinguishesLoadingFromLoadedEmpty() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val freshRepository = ConversationRepository(context)

        assertTrue(freshRepository.historyState.value is ConversationHistoryState.Loading)

        freshRepository.refresh()

        val loaded = freshRepository.historyState.value
        assertTrue(loaded is ConversationHistoryState.Loaded)
        assertTrue((loaded as ConversationHistoryState.Loaded).conversations.isEmpty())
    }

    @Test
    fun savingPublishesLoadedHistoryState() = runBlocking {
        val conversation = Conversation(title = "状态已加载")
        repository.save(conversation)

        val state = repository.historyState.value
        assertTrue(state is ConversationHistoryState.Loaded)
        assertEquals(
            listOf(conversation.id),
            (state as ConversationHistoryState.Loaded).conversations.map { it.id }
        )
    }

    @Test
    fun renamePersistsAcrossRepositoryRestartWithoutChangingRecency() = runBlocking {
        val original = Conversation(title = "原始标题", updatedAt = 1_000L)
        repository.save(original)
        repository.rename(original.id, "手动标题")

        val reloaded = ConversationRepository(InstrumentationRegistry.getInstrumentation().targetContext)
        reloaded.refresh()
        val loaded = reloaded.load(original.id)
        assertEquals("手动标题", loaded?.title)
        assertEquals(1_000L, loaded?.updatedAt)
        assertEquals("手动标题", reloaded.conversations.value.single().title)
    }

    @Test
    fun pinnedConversationsSortBeforeRecentUnpinnedConversations() = runBlocking {
        val pinned = Conversation(title = "置顶", updatedAt = 1_000L, legacyIsPinned = true)
        val normal = Conversation(title = "普通", updatedAt = 9_000L)
        repository.save(normal)
        repository.save(pinned)
        assertEquals(listOf("置顶", "普通"), repository.conversations.value.map { it.title })

        repository.setPinned(pinned.id, false)
        assertEquals(listOf("普通", "置顶"), repository.conversations.value.map { it.title })
    }

    @Test
    fun legacyIndexUpgradeRebuildsPinnedStateFromConversationFiles() = runBlocking {
        val pinned = Conversation(title = "旧版置顶", legacyIsPinned = true, updatedAt = 1_000L)
        val normal = Conversation(title = "普通会话", updatedAt = 2_000L)
        repository.save(normal)
        repository.save(pinned)
        File(directory, "index.version").delete()

        val upgraded = ConversationRepository(InstrumentationRegistry.getInstrumentation().targetContext)
        upgraded.refresh()
        assertEquals("旧版置顶", upgraded.conversations.value.first().title)
        assertTrue(upgraded.conversations.value.first().isPinned)
    }

    @Test
    fun savesAndLoadsConversation() = runBlocking {
        val conversation = Conversation(
            title = "第一条对话",
            messages = listOf(Message(text = "你好", sender = Sender.USER))
        )

        repository.save(conversation)

        assertEquals(1, repository.conversations.value.size)
        assertEquals("第一条对话", repository.conversations.value.single().title)

        val loaded = repository.load(conversation.id)
        assertNotNull(loaded)
        assertEquals("第一条对话", loaded!!.title)
        assertEquals("你好", loaded.messages.single().text)
        assertEquals(Sender.USER, loaded.messages.single().sender)
    }


    @Test
    fun modelThinkingAndSystemPromptMetadataSurviveRepositoryRestart() = runBlocking {
        val conversation = Conversation(
            title = "模型设置恢复",
            modelId = "deepseek-main",
            modelName = "DeepSeek",
            messages = listOf(
                Message(
                    id = 772L,
                    text = "保留的用户问题",
                    sender = Sender.USER
                ),
                Message(
                    id = 773L,
                    text = "保留的助手回答",
                    sender = Sender.LLM
                )
            ),
            legacyThinkingEnabled = true,
            legacyReasoningEffort = "max",
            legacySystemPrompt = "This conversation has its own system prompt."
        )
        repository.save(conversation)

        val restarted = ConversationRepository(
            InstrumentationRegistry.getInstrumentation().targetContext
        )
        restarted.refresh()
        val restored = restarted.load(conversation.id)

        assertNotNull(restored)
        assertEquals("deepseek-main", restored?.modelId)
        assertEquals("DeepSeek", restored?.modelName)
        assertEquals(true, restored?.legacyThinkingEnabled)
        assertEquals("max", restored?.legacyReasoningEffort)
        assertEquals(
            "This conversation has its own system prompt.",
            restored?.legacySystemPrompt
        )
        assertEquals(listOf(772L, 773L), restored?.messages?.map { it.id })
        assertEquals(
            listOf(Sender.USER, Sender.LLM),
            restored?.messages?.map { it.sender }
        )
        assertEquals(
            listOf("保留的用户问题", "保留的助手回答"),
            restored?.messages?.map { it.text }
        )
    }

    @Test
    fun listIsSortedByUpdatedAtDescending() = runBlocking {
        val older = Conversation(title = "旧对话", updatedAt = 1_000L)
        val newer = Conversation(title = "新对话", updatedAt = 2_000L)

        repository.save(older)
        repository.save(newer)

        assertEquals(listOf("新对话", "旧对话"), repository.conversations.value.map { it.title })
    }

    @Test
    fun deleteRemovesOnlyTargetConversation() = runBlocking {
        val first = Conversation(title = "保留")
        val second = Conversation(title = "删除")
        repository.save(first)
        repository.save(second)

        repository.delete(second.id)

        assertEquals(listOf("保留"), repository.conversations.value.map { it.title })
        assertNotNull(repository.load(first.id))
        assertNull(repository.load(second.id))
    }

    @Test
    fun deleteAllClearsEverything() = runBlocking {
        repository.save(Conversation(title = "A"))
        repository.save(Conversation(title = "B"))

        repository.deleteAll()

        assertTrue(repository.conversations.value.isEmpty())
        assertEquals(0, directory.listFiles()?.size ?: 0)
    }

    @Test
    fun indexIsRebuiltWhenMissing() = runBlocking {
        repository.save(Conversation(title = "可重建"))

        File(directory, "index.json").delete()

        val freshRepository = ConversationRepository(
            InstrumentationRegistry.getInstrumentation().targetContext
        )
        freshRepository.refresh()

        assertEquals(listOf("可重建"), freshRepository.conversations.value.map { it.title })
    }
}
