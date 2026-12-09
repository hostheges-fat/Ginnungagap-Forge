/*
OpenDroidChat Message Bubble Component
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.ui.components

import android.content.ClipData
import android.content.Intent
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hoeteam.opendroidchat.data.StreamingTextBuffer
import com.hoeteam.opendroidchat.data.McpCallInfo
import com.hoeteam.opendroidchat.data.McpSegment
import com.hoeteam.opendroidchat.data.Message
import com.hoeteam.opendroidchat.data.Sender

// 复制状态枚举
// 复制到剪贴板的辅助函数
private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText("聊天内容", text)
    clipboard.setPrimaryClip(clip)
    Toast.makeText(context, context.getString(com.hoeteam.opendroidchat.R.string.message_copied_to_clipboard), Toast.LENGTH_SHORT).show()
}

/**
 * 渲染一条消息。
 *
 * 之前通过参数传入 Markdown 渲染 lambda，导致列表项无法被 Compose 跳过，
 * 每次流式刷新所有可见气泡都会整体重组；现在改为内部实现，
 * 稳定性由参数类型保证，未变化的消息可直接跳过重组。
 */
@Composable
fun MessageBubble(
    message: Message,
    isEditing: Boolean = false,
    editingText: String = "",
    onEditTextChange: (String) -> Unit = {},
    onSaveEdit: () -> Unit = {},
    onCancelEdit: () -> Unit = {},
    onEdit: () -> Unit = {},
    onRegenerate: () -> Unit = {},
    isGenerating: Boolean = false,
    hasFollowingMessages: Boolean = false,
    markdownHeadingSpacingProfile: MarkdownHeadingSpacingProfile = MarkdownHeadingSpacingProfile.DEFAULT,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showMessageActions by remember(message.id) { mutableStateOf(false) }
    var pressedBlockSelection by remember(message.id) { mutableStateOf<(() -> Unit)?>(null) }
    var messageActionAnchor by remember(message.id) { mutableStateOf(IntOffset.Zero) }
    var bubbleCoordinates by remember(message.id) { mutableStateOf<LayoutCoordinates?>(null) }

    val isUser = message.sender == Sender.USER

    // 复制文本只在真正点击复制时拼接。旧实现每次流式重组都会把整段消息
    // 重新拼一遍，长回答下是纯粹的主线程浪费。
    fun buildCopyableText(): String = buildString {
        message.segments.filterIsInstance<McpSegment.Text>().forEach { seg ->
            if (seg.text.isNotBlank()) {
                append(seg.text)
                append("\n\n")
            }
        }
        append(message.text)
    }.trim()

    // Assistant prose sits directly on the shared reading canvas.
    // Containers remain for user messages, editing and explicit errors.
    val bubbleColor = when {
        isEditing -> MaterialTheme.colorScheme.surfaceContainerLow
        isUser -> MaterialTheme.colorScheme.secondaryContainer
        message.isError -> MaterialTheme.colorScheme.errorContainer
        else -> Color.Transparent
    }
    val textColor = when {
        message.isError -> MaterialTheme.colorScheme.onErrorContainer
        isUser -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val bubbleShape = RoundedCornerShape(
        topStart = 16.dp,
        topEnd = 16.dp,
        bottomStart = 16.dp,
        bottomEnd = 6.dp
    )

    fun handleBlockLongPress(offset: Offset, coordinates: LayoutCoordinates, selectAll: () -> Unit) {
        pressedBlockSelection = selectAll
        bubbleCoordinates?.let { root ->
            val point = root.localPositionOf(coordinates, offset)
            messageActionAnchor = IntOffset(
                point.x.roundToInt().coerceIn(0, (root.size.width - 1).coerceAtLeast(0)),
                point.y.roundToInt().coerceIn(0, (root.size.height - 1).coerceAtLeast(0))
            )
        }
        showMessageActions = true
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { bubbleCoordinates = it }
            .fillMaxWidth()
            .padding(
                start = if (isUser && !isEditing) 56.dp else 0.dp,
                end = 0.dp,
                top = 4.dp,
                bottom = 4.dp
            ),
        contentAlignment = if (isUser) Alignment.TopEnd else Alignment.TopStart
    ) {
        Column(
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
        ) {
            // 消息气泡 - 宽度自适应内容
            Surface(
                modifier = if (isUser && isEditing) Modifier.fillMaxWidth() else if (isUser) Modifier else Modifier.fillMaxWidth(),
                color = bubbleColor,
                shape = if (isUser) bubbleShape else RectangleShape,
                border = if (isUser) {
                    BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f)
                    )
                } else null,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp
            ) {
                if (isUser) {
                    Column(
                        modifier = if (isEditing) Modifier.fillMaxWidth() else Modifier.widthIn(min = 60.dp)
                    ) {
                        if (isEditing) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateContentSize()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    stringResource(com.hoeteam.opendroidchat.R.string.message_edit_heading),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                AppTextField(
                                    value = editingText,
                                    onValueChange = onEditTextChange,
                                    modifier = Modifier.fillMaxWidth(),
                                    placeholder = stringResource(com.hoeteam.opendroidchat.R.string.message_edit_placeholder),
                                    maxLines = 6
                                )
                                if (hasFollowingMessages) {
                                    Text(
                                        stringResource(com.hoeteam.opendroidchat.R.string.message_edit_impact_notice),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(
                                        onClick = onCancelEdit,
                                        modifier = Modifier.testTag("message_edit_cancel")
                                    ) {
                                        Text(stringResource(com.hoeteam.opendroidchat.R.string.message_edit_cancel))
                                    }
                                    FilledTonalButton(
                                        onClick = onSaveEdit,
                                        enabled = editingText.isNotBlank() && !isGenerating,
                                        modifier = Modifier.testTag("message_edit_apply")
                                    ) {
                                        Text(stringResource(com.hoeteam.opendroidchat.R.string.message_edit_apply))
                                    }
                                }
                            }
                        } else {
                            if (message.text.isNotBlank()) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    message.text
                                        .split(Regex("\\n\\s*\\n"))
                                        .filter { it.isNotBlank() }
                                        .forEach { paragraph ->
                                            SelectableMessageBlock(onLongPress = ::handleBlockLongPress) {
                                                Text(
                                                    text = paragraph,
                                                    color = textColor,
                                                    style = MaterialTheme.typography.bodyLarge
                                                )
                                            }
                                        }
                                }
                            }
                            // 用户消息底部显示文件 Chip（如果有）
                            if (message.selectedFile != null) {
                                FileInfoChip(
                                    fileName = message.selectedFile.fileName,
                                    isCodeFile = message.selectedFile.isCodeFile,
                                    isImage = message.selectedFile.isImage,
                                    modifier = Modifier.padding(start = 12.dp, bottom = 8.dp, end = 12.dp)
                                )
                            }
                        }
                    }
                } else {
                    Column(modifier = Modifier.widthIn(min = 60.dp)) {
                        // 按发生顺序堆叠渲染思考块与 MCP 调用组
                        message.segments.forEachIndexed { segmentIndex, seg ->
                            when (seg) {
                                is McpSegment.Thinking -> {
                                    if (message.isStreaming || message.isThinkingStreaming) {
                                        ThinkingBlock(reasoningText = seg.text, isStreaming = false, stateKey = "${message.id}:segment:$segmentIndex")
                                    } else {
                                        SelectionContainer {
                                            ThinkingBlock(reasoningText = seg.text, isStreaming = false, stateKey = "${message.id}:segment:$segmentIndex")
                                        }
                                    }
                                }
                                is McpSegment.Text -> if (seg.text.isNotBlank()) {
                                    MessageMarkdown(
                                        markdown = seg.text,
                                        modifier = Modifier.padding(vertical = 4.dp),
                                        textColor = textColor,
                                        streamKey = "${message.id}:segment:$segmentIndex",
                                        selectable = !message.isStreaming && !message.isThinkingStreaming,
                                        headingSpacingProfile = markdownHeadingSpacingProfile,
                                        onBlockLongPress = ::handleBlockLongPress
                                    )
                                }
                                is McpSegment.Calls -> if (seg.calls.isNotEmpty()) McpCallsBlock(calls = seg.calls)
                            }
                        }

                        // Reasoning uses its own message-owned buffer and publication revision.
                        val liveReasoning = message.liveReasoningBuffer
                        val hasReasoning = !message.reasoningText.isNullOrBlank() ||
                            (liveReasoning?.length() ?: 0) > 0
                        if (hasReasoning) {
                            if (message.isStreaming || message.isThinkingStreaming) {
                                ThinkingBlock(
                                    reasoningText = message.reasoningText.orEmpty(),
                                    isStreaming = message.isThinkingStreaming,
                                    stateKey = "${message.id}:reasoning",
                                    liveBuffer = liveReasoning,
                                    liveRevision = message.reasoningRevision
                                )
                            } else {
                                SelectionContainer {
                                    ThinkingBlock(
                                        reasoningText = message.reasoningText.orEmpty(),
                                        isStreaming = false,
                                        stateKey = "${message.id}:reasoning",
                                        liveBuffer = liveReasoning,
                                        liveRevision = message.reasoningRevision
                                    )
                                }
                            }
                        }


                        // Markdown consumes only the unread suffix from the active buffer.
                        val liveBody = message.liveBodyBuffer
                        if (message.text.isNotBlank() || (liveBody?.length() ?: 0) > 0) {
                            MessageMarkdown(
                                markdown = message.text,
                                modifier = Modifier.padding(
                                    vertical = if (message.reasoningText.isNullOrBlank() &&
                                        (liveReasoning?.length() ?: 0) == 0
                                    ) 8.dp else 6.dp
                                ),
                                textColor = textColor,
                                streamKey = "${message.id}:main:${message.streamEpoch}",
                                selectable = !message.isStreaming && !message.isThinkingStreaming,
                                liveBuffer = liveBody,
                                liveRevision = message.bodyRevision,
                                headingSpacingProfile = markdownHeadingSpacingProfile,
                                onBlockLongPress = ::handleBlockLongPress
                            )
                        }

                        // 等待首个 token：状态直接放在气泡内，不再额外插入列表 item。
                        // 列表 item 数只在用户发送消息时变化，避免“加载指示器出现/消失”
                        // 把整个列表顶来顶去。
                        if (message.isStreaming &&
                            message.text.isBlank() &&
                            message.reasoningText.isNullOrBlank() &&
                            (message.liveBodyBuffer?.length() ?: 0) == 0 &&
                            (message.liveReasoningBuffer?.length() ?: 0) == 0 &&
                            message.segments.isEmpty()
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(com.hoeteam.opendroidchat.R.string.loading_waiting_for_response),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // Legacy transcript metadata remains visible after the Room-to-file migration.
                        when (message.legacyStatus) {
                            "stopped" -> Text(
                                stringResource(com.hoeteam.opendroidchat.R.string.chat_generation_stopped),
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            "interrupted", "streaming" -> Text(
                                "上次生成未完成",
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            "failed" -> Text(
                                "生成失败",
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (message.promptTokens != null || message.completionTokens != null) {
                            Text(
                                "输入 ${message.promptTokens ?: "—"} · 输出 ${message.completionTokens ?: "—"} tokens",
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

        }
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .offset { messageActionAnchor }
                .size(1.dp)
        ) {
            DropdownMenu(
                expanded = showMessageActions,
                onDismissRequest = { showMessageActions = false },
                modifier = Modifier.widthIn(min = 224.dp, max = 280.dp).testTag("message_action_menu")
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(com.hoeteam.opendroidchat.R.string.message_copy)) },
                    leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null) },
                    modifier = Modifier.testTag("message_action_copy"),
                    onClick = { showMessageActions = false; copyToClipboard(context, buildCopyableText()) }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    thickness = 0.6.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.52f)
                )
                DropdownMenuItem(
                    text = { Text(stringResource(com.hoeteam.opendroidchat.R.string.message_select_text)) },
                    leadingIcon = { Icon(Icons.Filled.SelectAll, contentDescription = null) },
                    modifier = Modifier.testTag("message_action_select_text"),
                    enabled = pressedBlockSelection != null,
                    onClick = { showMessageActions = false; pressedBlockSelection?.invoke() }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    thickness = 0.6.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.52f)
                )
                if (isUser && !isEditing && !isGenerating && !message.isError) {
                    DropdownMenuItem(
                        text = { Text(stringResource(com.hoeteam.opendroidchat.R.string.message_edit)) },
                        leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                        modifier = Modifier.testTag("message_action_edit"),
                        onClick = { showMessageActions = false; onEdit() }
                    )
                }
                if (!isUser && !isGenerating) {
                    DropdownMenuItem(
                        text = { Text(stringResource(com.hoeteam.opendroidchat.R.string.message_regenerate)) },
                        leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null) },
                        modifier = Modifier.testTag("message_action_regenerate"),
                        onClick = { showMessageActions = false; onRegenerate() }
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    thickness = 0.6.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.52f)
                )
                DropdownMenuItem(
                    text = { Text(stringResource(com.hoeteam.opendroidchat.R.string.message_share)) },
                    leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                    modifier = Modifier.testTag("message_action_share"),
                    onClick = {
                        showMessageActions = false
                        val messageText = buildCopyableText()
                        if (messageText.isNotBlank()) {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, messageText)
                            }
                            context.startActivity(
                                Intent.createChooser(shareIntent, context.getString(com.hoeteam.opendroidchat.R.string.message_share))
                            )
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun MessageMarkdown(
    markdown: String,
    modifier: Modifier,
    textColor: Color,
    streamKey: Any,
    selectable: Boolean,
    liveBuffer: StreamingTextBuffer? = null,
    liveRevision: Int = 0,
    headingSpacingProfile: MarkdownHeadingSpacingProfile = MarkdownHeadingSpacingProfile.DEFAULT,
    onBlockLongPress: (Offset, LayoutCoordinates, () -> Unit) -> Unit
) {
    MarkdownText(
        markdown = markdown,
        modifier = modifier,
        textColor = textColor,
        streamKey = streamKey,
        liveBuffer = liveBuffer,
        liveRevision = liveRevision,
        headingSpacingProfile = headingSpacingProfile,
        selectable = selectable,
        onBlockLongPress = onBlockLongPress
    )
}

@Composable
private fun ThinkingBlock(
    reasoningText: String,
    isStreaming: Boolean,
    stateKey: String,
    liveBuffer: StreamingTextBuffer? = null,
    liveRevision: Int = 0
) {
    // 默认展开：思考过程必须实时可见。
    // 之前做过"流式中折叠、结束后展开"，结果就是思考内容在界面上表现为
    // 整块一次性出现（用户会误以为 SSE 坏了），已回退。
    var expanded by rememberSaveable(stateKey) { mutableStateOf(true) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.4f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.56f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            // 标题栏 - 可折叠
            // 显式传 indication = null：Compose 1.12 的 clickable 不再接受
            // Material 的 PlatformRipple（非 IndicationNodeFactory），
            // 思考块一旦挂载就会直接崩溃
            val headerInteraction = remember { MutableInteractionSource() }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = headerInteraction,
                        indication = null
                    ) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isStreaming) stringResource(com.hoeteam.opendroidchat.R.string.message_thinking_in_progress) else stringResource(com.hoeteam.opendroidchat.R.string.message_thinking_complete),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.tertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.weight(1f))

                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.size(18.dp)
                )
            }

            // Thinking content belongs to the conversation timeline itself.
            // It has no nested scroll owner or arbitrary height cap, so the main
            // chat gesture remains the single place to read and move through it.
            AnimatedVisibility(visible = expanded) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    MarkdownText(
                        markdown = reasoningText,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        textColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        baseStyle = MaterialTheme.typography.bodySmall,
                        streamKey = stateKey,
                        liveBuffer = liveBuffer,
                        liveRevision = liveRevision,
                        useBaseTypography = true
                    )
                }
            }
        }
    }
}

@Composable
private fun FileInfoChip(
    fileName: String,
    isCodeFile: Boolean,
    isImage: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
        ),
        modifier = modifier.height(28.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 6.dp, end = 6.dp)
        ) {
            Icon(
                imageVector = when {
                    isImage -> Icons.Filled.Image
                    isCodeFile -> Icons.Filled.Code
                    else -> Icons.Filled.Description
                },
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = fileName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
private fun McpCallsBlock(calls: List<McpCallInfo>) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(true) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.34f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            // 标题栏 - 可折叠（同样显式传 indication = null，避免 MCP 块挂载即崩）
            val headerInteraction = remember { MutableInteractionSource() }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = headerInteraction,
                        indication = null
                    ) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = context.getString(
                        com.hoeteam.opendroidchat.R.string.message_mcp_tools_title,
                        calls.size
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.weight(1f))

                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.size(18.dp)
                )
            }

            // 调用详情
            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    calls.forEach { call ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (call.pending) {
                                // 调用进行中：显示加载转圈
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = context.getString(
                                        com.hoeteam.opendroidchat.R.string.message_mcp_loading,
                                        call.serverName,
                                        call.toolName
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                                )
                            } else if (call.error != null) {
                                Icon(
                                    Icons.Filled.Warning,
                                    null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${call.toolName} · ${call.serverName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                    Text(
                                        text = call.error,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                                    )
                                }
                            } else {
                                Text(
                                    text = context.getString(
                                        com.hoeteam.opendroidchat.R.string.message_mcp_call_item,
                                        call.serverName,
                                        call.toolName,
                                        call.durationMs
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

