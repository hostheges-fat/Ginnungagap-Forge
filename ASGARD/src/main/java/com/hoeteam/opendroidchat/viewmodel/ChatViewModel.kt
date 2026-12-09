/*
OpenDroidChat Chat View Model
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hoeteam.opendroidchat.data.*
import com.hoeteam.opendroidchat.network.LlmApiService
import com.hoeteam.opendroidchat.network.ToolCallMarkup
import com.hoeteam.opendroidchat.network.collectWithReveal
import com.hoeteam.opendroidchat.data.StreamRefreshMode
import com.hoeteam.opendroidchat.performance.ChatPerformanceDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * 一次聊天请求所处阶段。
 *
 * 以前用 isLoading / isResponding 两个布尔量，UI 和 ViewModel 各取一个，
 * 结果就是“按钮亮着但点了没反应”“流式还没结束就能编辑/重发”。
 * 现在所有并发保护、输入框、操作按钮都只读这一个状态。
 */
enum class ChatPhase {
    Idle,
    Preparing, // 已发出请求，还没收到第一个 chunk
    Thinking,  // 正在接收思考内容
    Streaming, // 正在接收正文
    Tooling    // 正在执行 MCP 工具
}

/**
 * A durable, one-shot instruction for the chat viewport.
 *
 * targetUserMessageId == null means opening/restoring a conversation should
 * navigate to its end. A non-null id means a request start should reveal that
 * specific user message once. The request is acknowledged only after the UI
 * has applied it to the list state for the matching conversation.
 */
data class ChatViewportNavigationRequest(
    val requestId: Long,
    val conversationId: String,
    val targetUserMessageId: Long?
)

/** 当前模型配置的加载状态：区分“还没读到”和“确实没有配置模型” */
sealed interface ModelState {
    data object Loading : ModelState
    data object Missing : ModelState
    data class Ready(val model: LlmModel) : ModelState
}

/** 一次性 UI 事件。用 Channel 发送，不会阻塞请求协程。 */
sealed interface ChatEvent {
    data class Error(val message: String, val canRetry: Boolean) : ChatEvent
}

class ChatViewModel(
    private val apiService: LlmApiService,
    private val settingsRepository: SettingsRepository,
    private val conversationRepository: ConversationRepository
) : ViewModel() {

    // ------------------- UI 状态 -------------------
    // modelState 明确区分“DataStore 还没读完”和“确实没有配置模型”，
    // 这样 ChatScreen 冷启动时不会先闪一下空配置页。
    // WhileSubscribed：没有界面订阅时停止下游收集，避免设置写入牵连聊天页重组。
    val modelState: StateFlow<ModelState> = settingsRepository.currentModelFlow
        .map { model ->
            if (model == null) ModelState.Missing else ModelState.Ready(model)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = ModelState.Loading
        )

    val currentModel: StateFlow<LlmModel?> = modelState
        .map { (it as? ModelState.Ready)?.model }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val allModels: StateFlow<List<LlmModel>> = settingsRepository.allModelsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val mcpServers: StateFlow<List<McpServer>> = settingsRepository.mcpServersFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    /**
     * 当前请求阶段。所有“能不能发送 / 能不能编辑 / 能不能切会话”的判断
     * 都只读这一个值，避免两个布尔量不同步。
     */
    private val _phase = MutableStateFlow(ChatPhase.Idle)
    val phase: StateFlow<ChatPhase> = _phase.asStateFlow()

    private var generationJob: Job? = null
    private var stopRequestedByUser: Boolean = false

    private val isBusy: Boolean
        get() = _phase.value != ChatPhase.Idle

    /** 优先读 modelState，避免 currentModel 的 initial null 在首帧造成误判 */
    private val activeModel: LlmModel?
        get() = (modelState.value as? ModelState.Ready)?.model ?: currentModel.value

    // ------------------- 聊天内的思考 / MCP 快捷开关 -------------------

    /** 本次会话是否启用思考（在模型配置的基础上可在聊天页临时关闭） */
    private val _thinkingEnabled = MutableStateFlow(false)

    /** 思考强度覆盖值；null 表示沿用模型配置里保存的值 */
    private val _reasoningEffort = MutableStateFlow<String?>(null)

    /** 本次会话是否允许调用 MCP 工具 */
    private val _mcpEnabled = MutableStateFlow(true)

    /** 供 UI 读取的思考开关：模型不支持思考时恒为 false */
    val thinkingEnabled: StateFlow<Boolean> = combine(
        currentModel,
        _thinkingEnabled
    ) { model, enabled ->
        enabled && (model?.supportsThinking == true)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val mcpEnabled: StateFlow<Boolean> = _mcpEnabled.asStateFlow()

    /** 实际生效的思考强度（用户覆盖 > 模型保存值 > provider 默认值） */
    val reasoningEffort: StateFlow<String?> = combine(
        currentModel,
        _reasoningEffort
    ) { model, override ->
        val configured = override ?: model?.reasoningEffort ?: model?.defaultReasoningEffort
        if (model?.provider == LlmProvider.DeepSeek) {
            normalizeDeepSeekThinkingEffort(configured) ?: model.defaultReasoningEffort
        } else {
            configured
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val reasoningEffortOptions: StateFlow<List<String>> = currentModel
        .map { it?.reasoningEffortOptions.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setThinkingEnabled(enabled: Boolean) {
        if (_thinkingEnabled.value == enabled) return
        _thinkingEnabled.value = enabled
        // 开启时如果没有覆盖值，用模型默认强度兜底
        if (enabled && _reasoningEffort.value == null) {
            _reasoningEffort.value = activeModel?.reasoningEffort
                ?: activeModel?.defaultReasoningEffort
                ?: activeModel?.reasoningEffortOptions?.firstOrNull()
        }
    }

    fun setReasoningEffort(effort: String) {
        _reasoningEffort.value = effort
    }

    /**
     * DeepSeek uses three direct choices: low / high / max.
     * Tapping the active choice again disables thinking while retaining the last level.
     */
    fun selectDeepSeekThinkingEffort(effort: String) {
        val model = activeModel ?: return
        if (model.provider != LlmProvider.DeepSeek || effort !in model.reasoningEffortOptions) return

        val configuredEffort = _reasoningEffort.value
            ?: model.reasoningEffort
            ?: model.defaultReasoningEffort
        val currentEffort = normalizeDeepSeekThinkingEffort(configuredEffort)
            ?: model.defaultReasoningEffort
        val next = toggleDeepSeekThinkingSelection(
            current = DeepSeekThinkingSelection(
                enabled = _thinkingEnabled.value,
                effort = currentEffort
            ),
            tappedEffort = effort
        )
        _thinkingEnabled.value = next.enabled
        _reasoningEffort.value = next.effort
    }

    fun setMcpEnabled(enabled: Boolean) {
        _mcpEnabled.value = enabled
    }

    // 一次性事件：用带缓冲的 Channel，发送端永远不会被 Snackbar 的显示时长阻塞。
    private val _events = Channel<ChatEvent>(Channel.BUFFERED)
    val events: Flow<ChatEvent> = _events.receiveAsFlow()

    private fun postError(message: String, canRetry: Boolean) {
        _events.trySend(ChatEvent.Error(message = message, canRetry = canRetry))
    }

    // Navigation requests survive UI/list-state recreation until acknowledged.
    // This avoids losing a "scroll to this user message" event while a new conversation
    // changes activeConversationId and replaces its rememberSaveable LazyListState.
    private var viewportRequestSequence = 0L
    private val _viewportNavigationRequest = MutableStateFlow<ChatViewportNavigationRequest?>(null)
    val viewportNavigationRequest: StateFlow<ChatViewportNavigationRequest?> =
        _viewportNavigationRequest.asStateFlow()

    private fun publishViewportNavigationRequest(targetUserMessageId: Long?) {
        val conversationId = _activeConversationId.value ?: return
        viewportRequestSequence += 1
        _viewportNavigationRequest.value = ChatViewportNavigationRequest(
            requestId = viewportRequestSequence,
            conversationId = conversationId,
            targetUserMessageId = targetUserMessageId
        )
    }

    fun acknowledgeViewportNavigationRequest(requestId: Long) {
        if (_viewportNavigationRequest.value?.requestId == requestId) {
            _viewportNavigationRequest.value = null
        }
    }

    // 文件选择状态
    private val _selectedFile = MutableStateFlow<SelectedFile?>(null)
    val selectedFile: StateFlow<SelectedFile?> = _selectedFile.asStateFlow()

    // 消息编辑状态
    private val _editingMessageId = MutableStateFlow<Long?>(null)
    val editingMessageId: StateFlow<Long?> = _editingMessageId.asStateFlow()

    private val _editingText = MutableStateFlow("")
    val editingText: StateFlow<String> = _editingText.asStateFlow()

    // 缓存最近一次发送的 API 消息列表，用于重试
    private var lastApiMessages: List<ApiMessage> = emptyList()

    // ------------------- 历史对话状态 -------------------

    // 当前会话的持久化实体（内存中的最新快照，用于更新标题/时间）
    private var activeConversation: Conversation? = null

    // Legacy Asitdo conversations may override the selected model's system prompt.
    // Null means use the active model's configured prompt; an empty string is a valid override.
    private var conversationSystemPromptOverride: String? = null

    // 会话保存与「清除当前会话 ID」都串行执行，保证落盘顺序
    private val persistenceMutex = Mutex()

    // 已使用过的最大消息 ID：同一毫秒内创建多条消息时也不会撞 id
    // （LazyColumn 以 id 作为 key，重复会导致崩溃）
    private var lastMessageId: Long = 0L

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    private val _conversationTitle = MutableStateFlow<String?>(null)
    val conversationTitle: StateFlow<String?> = _conversationTitle.asStateFlow()

    /** 历史对话列表（按最近更新时间倒序） */
    val conversations: StateFlow<List<ConversationSummary>> = conversationRepository.conversations

    /** Explicit loading/empty/content/error state for the history drawer. */
    val conversationHistoryState: StateFlow<ConversationHistoryState> =
        conversationRepository.historyState

    init {
        restoreLastConversation()
    }

    // ------------------- 聊天逻辑 -------------------

    fun updateInputText(newText: String) {
        _inputText.value = newText
    }

    fun setSelectedFile(file: SelectedFile?) {
        _selectedFile.value = file
    }

    fun clearSelectedFile() {
        _selectedFile.value = null
    }

    // ------------------- 消息编辑 / 重新生成 -------------------

    /**
     * 开始编辑某条用户消息
     */
    fun startEditing(messageId: Long) {
        if (isBusy) return
        val msg = _messages.value.find { it.id == messageId } ?: return
        _editingMessageId.value = messageId
        _editingText.value = msg.text
    }

    fun updateEditingText(newText: String) {
        _editingText.value = newText
    }

    fun cancelEditing() {
        _editingMessageId.value = null
        _editingText.value = ""
    }

    /**
     * 保存用户消息的修改，并截断其后内容重新发送给大语言模型
     */
    fun saveEditedMessage(messageId: Long) {
        if (isBusy) return
        val model = activeModel ?: return
        val newText = _editingText.value.trim()
        if (newText.isBlank()) return

        val idx = _messages.value.indexOfFirst { it.id == messageId }
        if (idx < 0) return

        // 更新该用户消息的文本，并截断其后所有消息（重新生成后续内容）
        _messages.update { list ->
            val updated = list.toMutableList()
            updated[idx] = updated[idx].copy(text = newText)
            updated.subList(0, idx + 1)
        }

        _editingMessageId.value = null
        _editingText.value = ""
        // 截断后的对话已经是新的历史版本，先保存再请求
        persistActiveConversation()

        val apiMessages = buildApiMessages()
        launchRequest(model, apiMessages, targetUserMessageId = messageId)
    }

    /**
     * 让大语言模型重新生成指定 AI 消息（移除该消息及其后内容后重新请求）
     */
    fun regenerateMessage(messageId: Long) {
        if (isBusy) return
        val model = activeModel ?: return

        val idx = _messages.value.indexOfFirst { it.id == messageId }
        if (idx < 0) return

        // Re-generation is anchored to the user prompt that produced this assistant turn.
        val targetUserMessageId = _messages.value
            .subList(0, idx)
            .lastOrNull { it.sender == Sender.USER }
            ?.id

        // 移除该 AI 消息及其后所有消息，保留其前内容
        _messages.update { list -> list.subList(0, idx) }
        persistActiveConversation()

        val apiMessages = buildApiMessages()
        launchRequest(model, apiMessages, targetUserMessageId)
    }

    /**
     * 重试最后一次 API 调用
     */
    fun retryLastRequest() {
        if (isBusy) return
        val model = activeModel ?: return
        val cachedMessages = lastApiMessages
        if (cachedMessages.isEmpty()) return

        val targetUserMessageId = _messages.value.lastOrNull { it.sender == Sender.USER }?.id

        // 移除最后一条错误消息；错误用字段标记，不再靠文案判断
        _messages.update { list ->
            val last = list.lastOrNull()
            if (last != null && (last.isError || last.text.contains(Conversation.ERROR_MARKER))) {
                list.dropLast(1)
            } else {
                list
            }
        }

        launchRequest(model, cachedMessages, targetUserMessageId)
    }

    /**
     * 取消当前请求。CancellationException 会沿 Ktor/Flow 协程链传播，
     * executeChatRequest 的 finally 会收起流式状态并保存已收到的部分回复。
     */
    fun stopGeneration() {
        val activeJob = generationJob ?: return
        if (!activeJob.isActive) return
        stopRequestedByUser = true
        activeJob.cancel(CancellationException("Generation stopped by user"))
    }

    fun sendMessage() {
        if (isBusy) return
        val model = activeModel
        val text = _inputText.value.trim()
        val file = _selectedFile.value

        if (model == null || model.apiKey.isBlank() || model.modelName.isBlank()) {
            postError("请先配置有效的 LLM API 实例！", canRetry = false)
            return
        }
        if (text.isBlank() && file == null) return
        if (file?.isImage == true && !model.supportsImageInput) {
            postError("当前模型不支持图片上传，请更换模型或关闭图片附件。", canRetry = false)
            return
        }

        // 用户消息只保存文本本身，不包含文件内容
        val userMessage = Message(
            id = nextMessageId(),
            text = text,
            sender = Sender.USER,
            selectedFile = file
        )
        _messages.update { it + userMessage }
        _inputText.value = ""
        _selectedFile.value = null
        // 立即落盘：即使随后请求失败或进程被杀，用户的输入也不会丢
        persistActiveConversation()

        launchRequest(model, buildApiMessages(), targetUserMessageId = userMessage.id)
    }

    /**
     * 统一发起一次请求：先建立助手占位消息，再把阶段切到 Preparing。
     *
     * 占位消息从请求开始就存在，所以列表的 item 数量只在“用户发送”时变化，
     * 不会因为“加载指示器出现/消失”而抖动；流式期间只改这一条消息的内容。
     */
    private fun launchRequest(baseModel: LlmModel, apiMessages: List<ApiMessage>, targetUserMessageId: Long?) {
        if (apiMessages.isEmpty()) {
            postError("没有可发送的消息", canRetry = false)
            return
        }
        if (isBusy) return

        cancelEditing()
        lastApiMessages = apiMessages
        stopRequestedByUser = false
        _phase.value = ChatPhase.Preparing
        generationJob = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                executeChatRequest(baseModel, apiMessages)
            } finally {
                if (_phase.value != ChatPhase.Idle) {
                    _phase.value = ChatPhase.Idle
                }
                generationJob = null
                stopRequestedByUser = false
            }
        }.also { it.start() }
        // Position the initiating user message once. The request remains pending
        // until the active list state for this conversation acknowledges it.
        targetUserMessageId?.let { publishViewportNavigationRequest(it) }
    }

    /**
     * 构建发送给 API 的消息列表
     */
    private fun buildApiMessages(): List<ApiMessage> {
        return _messages.value
            .filter { !it.isError && !it.text.contains(Conversation.ERROR_MARKER) }
            .mapNotNull { msg ->
                val file = msg.selectedFile
                val textContent = when {
                    file?.isImage == true -> msg.text
                    file != null -> buildUserMessageText(msg.text, file)
                    msg.sender == Sender.LLM -> buildAssistantContent(msg)
                    else -> msg.text
                }
                if (textContent.isBlank() && msg.sender == Sender.LLM) {
                    // 仅包含工具调用的空 assistant 消息不回传，避免部分 API 拒绝空内容
                    return@mapNotNull null
                }

                val content = if (msg.sender == Sender.USER && file?.isImage == true) {
                    buildImageContent(msg.text, file)
                } else {
                    JsonPrimitive(textContent)
                }

                ApiMessage(
                    role = if (msg.sender == Sender.USER) "user" else "assistant",
                    content = content
                )
            }
    }

    /** 构建 OpenAI 兼容的多模态用户消息：文字 + base64 图片。 */
    private fun buildImageContent(text: String, file: SelectedFile): JsonElement {
        return buildJsonArray {
            if (text.isNotBlank()) {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", text)
                    }
                )
            }
            add(
                buildJsonObject {
                    put("type", "image_url")
                    put(
                        "image_url",
                        buildJsonObject {
                            put(
                                "url",
                                "data:${file.mimeType ?: "image/jpeg"};base64,${file.content}"
                            )
                        }
                    )
                }
            )
        }
    }

    /** 工具调用会把正文拆进 segments，回传给 API 时需要按顺序拼回。 */
    private fun buildAssistantContent(message: Message): String {
        val parts = mutableListOf<String>()
        message.segments.filterIsInstance<McpSegment.Text>().forEach {
            if (it.text.isNotBlank()) parts += it.text
        }
        if (message.text.isNotBlank()) parts += message.text
        return parts.joinToString("\n\n")
    }

    /**
     * 执行聊天请求（流式/非流式 / MCP 工具调用）。
     *
     * 统一在这里创建助手占位消息、处理异常、复位阶段并落盘：
     * 子方法只负责“把结果写进占位消息”，不再各自 append/emit/finally。
     */
    private suspend fun executeChatRequest(baseModel: LlmModel, apiMessages: List<ApiMessage>) {
        val assistantId = nextMessageId()
        appendMessage(
            Message(
                id = assistantId,
                text = "",
                sender = Sender.LLM,
                isStreaming = true,
                liveBodyBuffer = StreamingTextBuffer(),
                liveReasoningBuffer = StreamingTextBuffer()
            )
        )

        // 聊天页顶部的 Chips 可以在本次会话中临时开关思考 / MCP，
        // 这里把覆盖值应用到请求所用的模型配置上，不改动已保存的设置
        val requestModel = baseModel.copy(
            // A legacy conversation's prompt must continue to win over the global model prompt.
            systemPrompt = conversationSystemPromptOverride ?: baseModel.systemPrompt,
            // 聊天页 Chip 是唯一运行时开关；模型配置里的旧布尔值不再参与决策。
            enableThinking = _thinkingEnabled.value && baseModel.supportsThinking,
            reasoningEffort = when {
                !_thinkingEnabled.value -> null
                baseModel.provider == LlmProvider.DeepSeek -> {
                    val configured = _reasoningEffort.value
                        ?: baseModel.reasoningEffort
                        ?: baseModel.defaultReasoningEffort
                    normalizeDeepSeekThinkingEffort(configured) ?: baseModel.defaultReasoningEffort
                }
                _reasoningEffort.value != null -> _reasoningEffort.value
                baseModel.reasoningEffort != null -> baseModel.reasoningEffort
                else -> baseModel.defaultReasoningEffort
            }
        )
        val enabledServers = if (_mcpEnabled.value) {
            mcpServers.value.filter { it.enabled }
        } else {
            emptyList()
        }

        try {
            // Capture the mode once per turn; a Settings change applies to the next generation.
            val refreshMode = settingsRepository.streamRefreshModeFlow.first()
            ChatPerformanceDiagnostics.beginGeneration(refreshMode)

            if (enabledServers.isNotEmpty()) {
                executeMcpRequest(
                    requestModel, apiMessages, enabledServers, assistantId, refreshMode.throttleMillis
                )
            } else if (requestModel.useStream) {
                executeStreamingRequest(
                    requestModel, apiMessages, assistantId, refreshMode.throttleMillis
                )
            } else {
                executeNonStreamingRequest(requestModel, apiMessages, assistantId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val errorText = "LLM API 响应出错: ${e.message ?: "未知错误"}"
            updateMessageById(assistantId) {
                if (it.text.isNotBlank() || !it.reasoningText.isNullOrBlank() ||
                    (it.liveBodyBuffer?.length() ?: 0) > 0 ||
                    (it.liveReasoningBuffer?.length() ?: 0) > 0 ||
                    it.segments.isNotEmpty()
                ) {
                    // Keep already revealed content. The detailed cause remains available in the Snackbar.
                    it.copy(
                        isStreaming = false,
                        isThinkingStreaming = false,
                        legacyStatus = "failed"
                    )
                } else {
                    it.copy(
                        text = errorText,
                        isError = true,
                        isStreaming = false,
                        isThinkingStreaming = false
                    )
                }
            }
            postError(
                message = "API 调用失败：${e.localizedMessage ?: e.message ?: "未知错误"}",
                canRetry = true
            )
        } finally {
            finalizeLiveMessage(assistantId)
            ChatPerformanceDiagnostics.finishGeneration()
            updateMessageById(assistantId) {
                it.copy(
                    isStreaming = false,
                    isThinkingStreaming = false,
                    legacyStatus = if (stopRequestedByUser) "stopped" else it.legacyStatus
                )
            }
            _phase.value = ChatPhase.Idle
            // 一次问答结束后保存会话（流式过程中不写盘，避免频繁 IO）
            persistActiveConversation()
        }
    }

    private suspend fun executeMcpRequest(
        currentModel: LlmModel,
        apiMessages: List<ApiMessage>,
        mcpServers: List<McpServer>,
        assistantId: Long,
        throttleMillis: Long
    ) {
        val useStream = currentModel.useStream

        var isThinkingStreaming = false

        val result = apiService.sendChatWithMcp(
            apiMessages, currentModel, mcpServers,
            stream = useStream,
            throttleMillis = throttleMillis,
            onChunk = { content: String, reasoningText: String? ->
                if (!reasoningText.isNullOrEmpty()) {
                    isThinkingStreaming = true
                    _phase.value = ChatPhase.Thinking
                }
                if (content.isNotEmpty()) {
                    isThinkingStreaming = false
                    _phase.value = ChatPhase.Streaming
                }
                appendMessageChunk(
                    id = assistantId,
                    content = content,
                    reasoningText = reasoningText,
                    isThinkingStreaming = isThinkingStreaming
                )
            },
            onToolStart = { serverName: String, toolName: String ->
                _phase.value = ChatPhase.Tooling
                // 本轮思考已经写进消息，下一轮从空开始
                // A fresh message-owned buffer is installed below for the next model round.
                updateMessageById(assistantId) { m ->
                    val segments = m.segments.toMutableList()
                    val roundReasoning = m.liveReasoningBuffer?.snapshot()
                        ?.takeIf { it.isNotBlank() }
                        ?: m.reasoningText.orEmpty()
                    if (roundReasoning.isNotBlank()) {
                        segments += McpSegment.Thinking(roundReasoning)
                    }
                    // Freeze the visible body once at the tool boundary, preserving
                    // 「正文 → 工具调用 → 后续正文」 without a per-delta full copy.
                    val roundBody = m.liveBodyBuffer?.snapshot().orEmpty().ifBlank { m.text }
                    val visibleText = ToolCallMarkup.stripMarkup(roundBody)
                    if (visibleText.isNotBlank()) {
                        segments += McpSegment.Text(visibleText)
                    }
                    val last = segments.lastOrNull()
                    if (last is McpSegment.Calls) {
                        segments[segments.size - 1] = McpSegment.Calls(
                            last.calls + McpCallInfo(serverName = serverName, toolName = toolName, durationMs = 0, pending = true)
                        )
                    } else {
                        segments += McpSegment.Calls(
                            listOf(McpCallInfo(serverName = serverName, toolName = toolName, durationMs = 0, pending = true))
                        )
                    }
                    isThinkingStreaming = false
                    m.copy(
                        reasoningText = null,
                        isThinkingStreaming = false,
                        text = "",
                        liveBodyBuffer = StreamingTextBuffer(),
                        liveReasoningBuffer = StreamingTextBuffer(),
                        bodyRevision = m.bodyRevision + 1,
                        reasoningRevision = m.reasoningRevision + 1,
                        streamEpoch = m.streamEpoch + 1,
                        segments = segments
                    )
                }
            },
            onToolComplete = { completed: McpCallInfo ->
                // 工具调用完成：将“进行中”的调用替换为完成状态（立即显示）
                _phase.value = ChatPhase.Preparing
                updateMessageById(assistantId) { m ->
                    var replaced = false
                    val newSegments = m.segments.map { seg ->
                        if (replaced) seg
                        else when (seg) {
                            is McpSegment.Thinking -> seg
                            is McpSegment.Text -> seg
                            is McpSegment.Calls -> McpSegment.Calls(seg.calls.map { call ->
                                if (!replaced && call.pending) {
                                    replaced = true
                                    completed
                                } else call
                            })
                        }
                    }
                    m.copy(segments = newSegments)
                }
            },
        )

        // 最终化消息：用最终结果替换“进行中”的调用信息，保留分段顺序
        updateMessageById(assistantId) { m ->
            val finalCalls = result.mcpCalls
            var callIdx = 0
            val finalizedSegments = m.segments.map { seg ->
                when (seg) {
                    is McpSegment.Thinking -> seg
                    is McpSegment.Text -> seg
                    is McpSegment.Calls -> McpSegment.Calls(seg.calls.map { call ->
                        if (call.pending && callIdx < finalCalls.size) {
                            val f = finalCalls[callIdx]
                            callIdx++
                            f
                        } else call
                    })
                }
            }
            val bufferedBody = m.liveBodyBuffer?.snapshot().orEmpty()
            val finalText = ToolCallMarkup.stripMarkup(
                bufferedBody.ifBlank { result.content.ifBlank { m.text } }
            )
            val bufferedReasoning = m.liveReasoningBuffer?.snapshot().orEmpty()
            m.copy(
                // 工具执行完但模型没有返回文本时给出明确提示，避免“回复停住”
                text = finalText.ifBlank {
                    if (finalizedSegments.any { it is McpSegment.Calls }) {
                        "（工具调用已完成，但模型没有返回内容，可尝试重新生成）"
                    } else {
                        ""
                    }
                },
                reasoningText = bufferedReasoning.ifBlank { result.reasoningText.orEmpty() }
                    .ifBlank { null },
                liveBodyBuffer = null,
                liveReasoningBuffer = null,
                bodyRevision = m.bodyRevision + 1,
                        reasoningRevision = m.reasoningRevision + 1,
                isStreaming = false,
                isThinkingStreaming = false,
                segments = finalizedSegments
            )
        }
    }

    private suspend fun executeStreamingRequest(
        currentModel: LlmModel,
        apiMessages: List<ApiMessage>,
        assistantId: Long,
        throttleMillis: Long
    ) {
        var isThinkingStreaming = false
        val shouldIgnoreThinking = !currentModel.enableThinking

        apiService.sendChatStream(
            apiMessages,
            currentModel
        ).collectWithReveal(throttleMillis) { chunk ->
            val reasoningDelta = if (shouldIgnoreThinking) null else chunk.reasoningText
            if (!reasoningDelta.isNullOrEmpty()) {
                isThinkingStreaming = true
                _phase.value = ChatPhase.Thinking
            }
            if (chunk.content.isNotEmpty()) {
                isThinkingStreaming = false
                _phase.value = ChatPhase.Streaming
            }

            appendMessageChunk(
                id = assistantId,
                content = chunk.content,
                reasoningText = reasoningDelta,
                isThinkingStreaming = isThinkingStreaming
            )
        }

        // Final snapshots are intentionally deferred to executeChatRequest's finally
        // block, which is shared by completion, Stop, cancellation and network errors.
        updateMessageById(assistantId) { message ->
            val bodyLength = message.liveBodyBuffer?.length() ?: message.text.length
            val reasoningLength = message.liveReasoningBuffer?.length()
                ?: (message.reasoningText?.length ?: 0)
            if (bodyLength == 0 && reasoningLength == 0 && message.segments.isEmpty()) {
                message.copy(text = "未能获取到 LLM API 响应。")
            } else {
                message
            }
        }
    }

    private suspend fun executeNonStreamingRequest(
        currentModel: LlmModel,
        apiMessages: List<ApiMessage>,
        assistantId: Long
    ) {
        val result = apiService.sendChat(apiMessages, currentModel)
        updateMessageById(assistantId) {
            it.copy(
                text = result.content,
                reasoningText = result.reasoningText,
                liveBodyBuffer = null,
                liveReasoningBuffer = null,
                bodyRevision = it.bodyRevision + 1,
                reasoningRevision = it.reasoningRevision + 1,
                isStreaming = false,
                isThinkingStreaming = false
            )
        }
    }

    private fun buildUserMessageText(text: String, file: SelectedFile?): String {
        if (file == null) return text
        val fileInfo = if (text.isBlank()) {
            "以下文件内容：\n文件名：${file.fileName}\n```\n${file.content}\n```"
        } else {
            "$text\n\n以下文件内容：\n文件名：${file.fileName}\n```\n${file.content}\n```"
        }
        return fileInfo
    }

    /** 追加一条消息：复制原列表后 add，避免 update{} 的整表映射 */
    private fun appendMessage(message: Message) {
        val updated = _messages.value.toMutableList()
        updated += message
        _messages.value = updated
    }

    /**
     * Append one already-revealed delta to the message-owned buffers.
     * No cumulative String is created here; Compose receives only a revision bump.
     */
    private fun appendMessageChunk(
        id: Long,
        content: String,
        reasoningText: String?,
        isThinkingStreaming: Boolean
    ) {
        if (content.isEmpty() && reasoningText.isNullOrEmpty()) return
        val characterDelta = content.length + (reasoningText?.length ?: 0)
        updateMessageById(id) { message ->
            val bodyBuffer = message.liveBodyBuffer ?: StreamingTextBuffer()
            val reasoningBuffer = message.liveReasoningBuffer ?: StreamingTextBuffer()
            bodyBuffer.append(content)
            if (!reasoningText.isNullOrEmpty()) reasoningBuffer.append(reasoningText)
            message.copy(
                liveBodyBuffer = bodyBuffer,
                liveReasoningBuffer = reasoningBuffer,
                bodyRevision = message.bodyRevision + if (content.isNotEmpty()) 1 else 0,
                reasoningRevision = message.reasoningRevision + if (!reasoningText.isNullOrEmpty()) 1 else 0,
                isStreaming = true,
                isThinkingStreaming = isThinkingStreaming
            )
        }
        if (characterDelta > 0) {
            ChatPerformanceDiagnostics.recordUiPublication(characterDelta)
        }
    }

    /** Materialize each live channel exactly once at the generation boundary. */
    private fun finalizeLiveMessage(id: Long) {
        var hadLiveBuffer = false
        updateMessageById(id) { message ->
            val bodyBuffer = message.liveBodyBuffer
            val reasoningBuffer = message.liveReasoningBuffer
            if (bodyBuffer == null && reasoningBuffer == null) {
                message
            } else {
                hadLiveBuffer = true
                val bodySnapshot = bodyBuffer?.snapshot().orEmpty()
                val reasoningSnapshot = reasoningBuffer?.snapshot().orEmpty()
                message.copy(
                    text = bodySnapshot.ifEmpty { message.text },
                    reasoningText = reasoningSnapshot.ifEmpty { message.reasoningText },
                    liveBodyBuffer = null,
                    liveReasoningBuffer = null,
                    bodyRevision = message.bodyRevision + if (bodyBuffer != null) 1 else 0,
                    reasoningRevision = message.reasoningRevision + if (reasoningBuffer != null) 1 else 0
                )
            }
        }
        if (hadLiveBuffer) ChatPerformanceDiagnostics.recordUiPublication(0)
    }

    private inline fun updateMessageById(id: Long, transform: (Message) -> Message) {
        val list = _messages.value
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        val updated = list.toMutableList()
        val previous = updated[index]
        val replacement = transform(previous)
        updated[index] = replacement
        _messages.value = updated
    }

    /**
     * 新建对话：先把当前会话保存到历史记录，再清空界面开始新的对话
     */
    fun clearChat() {
        if (isBusy) return
        persistActiveConversation()
        resetConversationState()
    }

    // ------------------- 历史对话逻辑 -------------------

    /**
     * 冷启动时的初始会话。
     *
     * 默认从一段全新的对话开始；只有用户在设置里打开「启动时恢复上次对话」，
     * 才会续接上次打开的会话。
     */
    private fun restoreLastConversation() {
        viewModelScope.launch {
            val startupModel = settingsRepository.currentModelFlow.first()
            resetChatToggles(startupModel?.provider)

            // 先把历史列表读进内存，之后展开抽屉时无需再等待磁盘
            conversationRepository.refresh()

            if (!settingsRepository.resumeLastConversationFlow.first()) return@launch

            val lastId = settingsRepository.activeConversationIdFlow.first()
            if (lastId.isNullOrBlank() || _messages.value.isNotEmpty()) return@launch

            val conversation = conversationRepository.load(lastId)
            if (conversation == null) {
                // 会话文件已不存在（例如已被清空），忘掉这个 id
                settingsRepository.setActiveConversationId(null)
            } else if (_messages.value.isEmpty()) {
                // Restore the original provider before applying saved per-conversation toggles.
                val restoredModel = conversation.modelId?.let { modelId ->
                    settingsRepository.allModelsFlow.first().firstOrNull { it.id == modelId }
                }
                if (restoredModel != null) {
                    settingsRepository.setCurrentModel(restoredModel.id)
                    resetChatToggles(restoredModel.provider)
                }
                // 恢复期间用户可能已经开始新对话，此时不要覆盖现有内容
                applyConversation(conversation, provider = restoredModel?.provider ?: activeModel?.provider)
            }
        }
    }

    /** 供历史列表页主动刷新（例如从其他页面返回时） */
    fun refreshConversations() {
        viewModelScope.launch { conversationRepository.refresh() }
    }

    /**
     * 打开一条历史对话：恢复其消息列表，之后可以直接继续发送消息。
     */
    fun openConversation(conversationId: String) {
        if (isBusy) return
        viewModelScope.launch {
            val conversation = conversationRepository.load(conversationId) ?: return@launch
            // Switch the model before restoring this conversation's thinking settings.
            val conversationModel = conversation.modelId?.let { modelId ->
                settingsRepository.allModelsFlow.first().firstOrNull { it.id == modelId }
            }
            if (conversationModel != null) {
                settingsRepository.setCurrentModel(conversationModel.id)
                resetChatToggles(conversationModel.provider)
            }
            applyConversation(conversation, provider = conversationModel?.provider ?: activeModel?.provider)
            persistenceMutex.withLock {
                settingsRepository.setActiveConversationId(conversation.id)
            }
        }
    }

    /** 删除单条历史对话；若删除的正是当前对话，则顺带清空界面 */
    fun deleteConversation(conversationId: String) {
        if (isBusy) return
        viewModelScope.launch {
            persistenceMutex.withLock { conversationRepository.delete(conversationId) }
            if (activeConversation?.id == conversationId) {
                resetConversationState()
            }
        }
    }

    /** Rename history without changing its activity timestamp. */
    fun renameConversation(conversationId: String, title: String) {
        val normalizedTitle = title.trim()
        if (normalizedTitle.isEmpty() || isBusy) return
        viewModelScope.launch {
            try {
                persistenceMutex.withLock {
                    conversationRepository.rename(conversationId, normalizedTitle)
                    if (activeConversation?.id == conversationId) {
                        activeConversation = activeConversation?.copy(title = normalizedTitle)
                        _conversationTitle.value = normalizedTitle
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                postError("Rename failed: ${error.message ?: "unknown error"}", canRetry = false)
            }
        }
    }

    /** Keep active memory consistent with the persisted pin flag. */
    fun setConversationPinned(conversationId: String, isPinned: Boolean) {
        if (isBusy) return
        viewModelScope.launch {
            try {
                persistenceMutex.withLock {
                    conversationRepository.setPinned(conversationId, isPinned)
                    if (activeConversation?.id == conversationId) {
                        activeConversation = activeConversation?.copy(legacyIsPinned = isPinned)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                postError("Pin update failed: ${error.message ?: "unknown error"}", canRetry = false)
            }
        }
    }

    /** 清空全部历史对话 */
    fun deleteAllConversations() {
        if (isBusy) return
        viewModelScope.launch {
            persistenceMutex.withLock { conversationRepository.deleteAll() }
            resetConversationState()
        }
    }

    /**
     * 把当前消息列表保存为一个会话。
     *
     * 只保存「有实际内容」的消息（流式占位气泡不落盘），并在保存前清掉
     * isStreaming 标记，避免重新打开历史对话时一直显示打字机状态。
     */
    private fun persistActiveConversation() {
        // 流式输出期间每几帧都会触发一次保存的话，会把主线程拖垮；只保存稳定状态
        if (_messages.value.any { it.isStreaming || it.isThinkingStreaming }) return
        val snapshot = _messages.value
            .filter {
                it.text.isNotBlank() ||
                    !it.reasoningText.isNullOrBlank() ||
                    it.segments.isNotEmpty() ||
                    !it.legacyStatus.isNullOrBlank()
            }
            .map { it.copy(isStreaming = false, isThinkingStreaming = false) }
        if (snapshot.isEmpty()) return

        val now = System.currentTimeMillis()
        val previous = activeConversation
        val current = activeModel
        val conversation = Conversation(
            id = previous?.id ?: UUID.randomUUID().toString(),
            title = previous?.title?.takeIf { it.isNotBlank() } ?: deriveTitle(snapshot),
            createdAt = previous?.createdAt ?: now,
            updatedAt = now,
            modelId = current?.id ?: previous?.modelId,
            modelName = current?.name ?: previous?.modelName,
            messages = snapshot,
            legacyIsPinned = previous?.legacyIsPinned ?: false,
            legacyModelId = previous?.legacyModelId,
            legacyThinkingEnabled = _thinkingEnabled.value,
            legacyReasoningEffort = if (current?.provider == LlmProvider.DeepSeek) {
                normalizeDeepSeekThinkingEffort(
                    _reasoningEffort.value ?: previous?.legacyReasoningEffort
                )
            } else {
                _reasoningEffort.value ?: previous?.legacyReasoningEffort
            },
            legacySystemPrompt = conversationSystemPromptOverride
                ?: previous?.legacySystemPrompt
                ?: current?.systemPrompt
        )

        activeConversation = conversation
        _activeConversationId.value = conversation.id
        _conversationTitle.value = conversation.title.ifBlank { null }

        viewModelScope.launch {
            persistenceMutex.withLock {
                // 会话正文落盘是纯文件操作；但 activeConversationId 写的是 DataStore，
                // 而 DataStore 每次写入都会让 settings 里所有 Flow 重新发一份数据
                //（模型列表会被反序列化、MCP 列表会被重新解密）。只有 id 真的变了才写
                conversationRepository.save(conversation)
                if (settingsRepository.activeConversationIdFlow.first() != conversation.id) {
                    settingsRepository.setActiveConversationId(conversation.id)
                }
            }
        }
    }

    /** 用一条历史会话填充界面状态 */
    private fun applyConversation(
        conversation: Conversation,
        provider: LlmProvider? = activeModel?.provider
    ) {
        val restoredMessages = ensureUniqueMessageIds(
            conversation.messages.map {
                it.copy(
                    isStreaming = false,
                    isThinkingStreaming = false,
                    // 兼容旧数据：以前错误消息没有 isError 字段，只靠中文前缀识别
                    isError = it.isError || it.text.contains(Conversation.ERROR_MARKER)
                )
            }
        )
        activeConversation = conversation.copy(messages = restoredMessages)
        conversationSystemPromptOverride = conversation.legacySystemPrompt
        conversation.legacyThinkingEnabled?.let { _thinkingEnabled.value = it }
        _reasoningEffort.value = if (provider == LlmProvider.DeepSeek) {
            normalizeDeepSeekThinkingEffort(conversation.legacyReasoningEffort)
        } else {
            conversation.legacyReasoningEffort
        }
        // 先恢复消息再广播会话 id；列表状态以 id 为 key，打开即停在最新消息
        _messages.value = restoredMessages
        _phase.value = ChatPhase.Idle
        _activeConversationId.value = conversation.id
        _conversationTitle.value = conversation.title.ifBlank { null }
        lastMessageId = maxOf(lastMessageId, restoredMessages.maxOfOrNull { it.id } ?: 0L)
        lastApiMessages = buildApiMessages()
        _inputText.value = ""
        _selectedFile.value = null
        cancelEditing()
        publishViewportNavigationRequest(targetUserMessageId = null)
    }

    /** 清空界面状态并解除与当前会话的绑定（不删除已保存的历史文件） */
    private fun resetConversationState() {
        activeConversation = null
        conversationSystemPromptOverride = null
        resetChatToggles()
        _activeConversationId.value = null
        _conversationTitle.value = null
        _phase.value = ChatPhase.Idle
        _messages.value = emptyList()
        lastApiMessages = emptyList()
        cancelEditing()
        _inputText.value = ""
        _selectedFile.value = null
        viewModelScope.launch {
            persistenceMutex.withLock { settingsRepository.setActiveConversationId(null) }
        }
    }

    /** 生成历史列表标题：取第一条用户消息的第一行 */
    private fun deriveTitle(messages: List<Message>): String {
        val firstUser = messages.firstOrNull { it.sender == Sender.USER && !it.isError }
            ?: messages.firstOrNull { !it.isError }
            ?: messages.first()
        val firstLine = firstUser.text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: firstUser.selectedFile?.fileName
            ?: ""
        val compact = firstLine.replace(WHITESPACE_REGEX, " ").trim()
        return if (compact.length > TITLE_MAX_LENGTH) {
            compact.take(TITLE_MAX_LENGTH).trimEnd() + "…"
        } else {
            compact
        }
    }

    /** 单调递增的消息 id，避免同一毫秒内创建的多个消息 id 冲突 */
    private fun nextMessageId(): Long {
        val now = System.currentTimeMillis()
        lastMessageId = if (now > lastMessageId) now else lastMessageId + 1
        return lastMessageId
    }

    /** 旧数据里可能存在重复 id，打开会话时补齐，避免 LazyColumn 的 key 冲突 */
    private fun ensureUniqueMessageIds(messages: List<Message>): List<Message> {
        val seen = HashSet<Long>(messages.size)
        var fallback = messages.maxOfOrNull { it.id } ?: 0L
        return messages.map { message ->
            if (seen.add(message.id)) {
                message
            } else {
                var candidate = fallback + 1
                while (!seen.add(candidate)) candidate++
                fallback = candidate
                message.copy(id = candidate)
            }
        }
    }

    // ------------------- 模型配置逻辑 -------------------

    fun addOrUpdateModel(
        model: LlmModel,
        onSaved: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                settingsRepository.addOrUpdateModel(model)
                if (activeModel == null || activeModel?.id == model.id) {
                    settingsRepository.setCurrentModel(model.id)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("ChatViewModel", "Could not safely save the model settings", error)
                onFailure(error)
                return@launch
            }
            onSaved()
        }
    }

    fun deleteModel(model: LlmModel) {
        viewModelScope.launch { settingsRepository.deleteModel(model) }
    }

    fun setCurrentModel(modelId: String) {
        viewModelScope.launch {
            // Save the outgoing conversation before changing its associated model.
            generationJob?.cancelAndJoin()
            val targetModel = settingsRepository.allModelsFlow.first().firstOrNull { it.id == modelId }
                ?: return@launch
            clearChat()
            settingsRepository.setCurrentModel(modelId)
            resetChatToggles(targetModel.provider)
        }
    }

    /** 把聊天页的临时开关恢复为模型的保存配置 */
    private fun resetChatToggles(provider: LlmProvider? = activeModel?.provider) {
        // DeepSeek starts neutral/off. Other supported providers keep their old default-on behavior.
        _thinkingEnabled.value = provider != LlmProvider.DeepSeek
        _mcpEnabled.value = true
        _reasoningEffort.value = null
    }

    // ------------------- MCP 服务器配置逻辑 -------------------

    fun addOrUpdateMcpServer(
        server: McpServer,
        onSaved: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                settingsRepository.addOrUpdateMcpServer(server)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("ChatViewModel", "Could not safely save the MCP server settings", error)
                onFailure(error)
                return@launch
            }
            onSaved()
        }
    }

    fun deleteMcpServer(server: McpServer) {
        viewModelScope.launch {
            settingsRepository.deleteMcpServer(server)
        }
    }

    fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setMcpServerEnabled(serverId, enabled)
        }
    }

    private companion object {
        /** 历史列表标题的最大长度 */
        const val TITLE_MAX_LENGTH = 40
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}

class ChatViewModelFactory(private val context: Context) : androidx.lifecycle.ViewModelProvider.Factory {
    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ChatViewModel::class.java)) {
            val settingsRepository = SettingsRepository.get(context)
            val conversationRepository = ConversationRepository(context)
            val apiService = LlmApiService()
            @Suppress("UNCHECKED_CAST")
            return ChatViewModel(apiService, settingsRepository, conversationRepository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
