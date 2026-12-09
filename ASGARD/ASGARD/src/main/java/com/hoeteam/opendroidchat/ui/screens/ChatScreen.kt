/*
OpenDroidChat Chat Screen
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hoeteam.opendroidchat.R
import com.hoeteam.opendroidchat.data.LlmModel
import com.hoeteam.opendroidchat.data.LlmProvider
import com.hoeteam.opendroidchat.data.createFilePickerIntent
import com.hoeteam.opendroidchat.data.selectFileFromUri
import com.hoeteam.opendroidchat.data.supportsImageInput
import com.hoeteam.opendroidchat.data.supportsThinking
import com.hoeteam.opendroidchat.ui.components.ChatInput
import com.hoeteam.opendroidchat.ui.components.ClearFocusWhenStopped
import com.hoeteam.opendroidchat.ui.components.ComposerSummaryControl
import com.hoeteam.opendroidchat.ui.components.ComposerSheet
import com.hoeteam.opendroidchat.ui.components.ComposerSheetHost
import com.hoeteam.opendroidchat.ui.components.ChatToolChips
import com.hoeteam.opendroidchat.ui.components.EmptyConfigScreen
import com.hoeteam.opendroidchat.ui.components.MessageBubble
import com.hoeteam.opendroidchat.ui.components.MarkdownHeadingSpacingProfile
import com.hoeteam.opendroidchat.ui.components.ChatTimeline
import com.hoeteam.opendroidchat.ui.components.animateToTimelineEnd
import com.hoeteam.opendroidchat.ui.components.scrollToTimelineEnd
import com.hoeteam.opendroidchat.viewmodel.ChatEvent
import com.hoeteam.opendroidchat.viewmodel.ChatPhase
import com.hoeteam.opendroidchat.viewmodel.ChatViewModel
import com.hoeteam.opendroidchat.viewmodel.ChatViewModelFactory
import com.hoeteam.opendroidchat.viewmodel.ModelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 聊天页。
 *
 * 时间顺序列表：旧消息在前，新消息在后。生成开始时只定位一次到本轮用户消息；
 * 流式输出、Markdown 更新、思考内容和 IME/Composer 尺寸变化都不自动滚动。
 * 历史会话打开时通过独立的一次性导航事件定位到底部。用户可自行滚动，
 * 需要时显式使用“回到最新”按钮。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(factory = ChatViewModelFactory(LocalContext.current)),
    onNavigateToModelSettings: () -> Unit,
    onOpenDrawer: () -> Unit = {}
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val modelState by viewModel.modelState.collectAsState()
    val phase by viewModel.phase.collectAsState()
    val isBusy = phase != ChatPhase.Idle

    // 错误通过 Channel 送达；Snackbar 显示多久都不会阻塞请求协程的 finally。
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is ChatEvent.Error -> {
                    val result = snackbarHostState.showSnackbar(
                        message = event.message,
                        actionLabel = if (event.canRetry) {
                            context.getString(R.string.chat_retry)
                        } else {
                            null
                        },
                        withDismissAction = true,
                        duration = SnackbarDuration.Indefinite
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        viewModel.retryLastRequest()
                    }
                }
            }
        }
    }

    when (val state = modelState) {
        ModelState.Loading -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }

        ModelState.Missing -> {
            EmptyConfigScreen(onNavigateToModelSettings = onNavigateToModelSettings)
        }

        is ModelState.Ready -> {
            ChatScaffold(
                viewModel = viewModel,
                model = state.model,
                isBusy = isBusy,
                snackbarHostState = snackbarHostState,
                onNavigateToModelSettings = onNavigateToModelSettings,
                onOpenDrawer = onOpenDrawer
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScaffold(
    viewModel: ChatViewModel,
    model: LlmModel,
    isBusy: Boolean,
    snackbarHostState: SnackbarHostState,
    onNavigateToModelSettings: () -> Unit,
    onOpenDrawer: () -> Unit
) {
    // Clear stale composer focus after leaving the foreground; retain the draft.
    ClearFocusWhenStopped()

    val layoutDirection = LocalLayoutDirection.current
    val safeDrawingPadding = WindowInsets.safeDrawing.asPaddingValues()
    val startSafeInset = safeDrawingPadding.calculateStartPadding(layoutDirection)
    val endSafeInset = safeDrawingPadding.calculateEndPadding(layoutDirection)
    val conversationTitle by viewModel.conversationTitle.collectAsState()
    val density = LocalDensity.current
    var composerDockHeightPx by remember(density) {
        mutableIntStateOf(with(density) { 144.dp.roundToPx() })
    }
    val composerDockHeight = with(density) { composerDockHeightPx.toDp() }
    val backgroundColor = MaterialTheme.colorScheme.background

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        TopAppBar(
            title = {
                Text(
                    text = conversationTitle?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            navigationIcon = {
                IconButton(
                    onClick = onOpenDrawer,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Menu,
                        contentDescription = stringResource(R.string.chat_open_drawer)
                    )
                }
            },
            actions = {
                IconButton(
                    onClick = viewModel::clearChat,
                    enabled = !isBusy,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.chat_new_conversation)
                    )
                }
            },
            windowInsets = WindowInsets.statusBars,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = backgroundColor,
                scrolledContainerColor = backgroundColor,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
                navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            ChatMessageList(
                viewModel = viewModel,
                isBusy = isBusy,
                markdownHeadingSpacingProfile = markdownHeadingSpacingProfileFor(model.provider),
                topContentPadding = 12.dp,
                bottomContentPadding = composerDockHeight + 12.dp,
                startSafeInset = startSafeInset,
                endSafeInset = endSafeInset,
                modifier = Modifier.fillMaxSize()
            )

            ChatComposerBar(
                viewModel = viewModel,
                model = model,
                isBusy = isBusy,
                snackbarHostState = snackbarHostState,
                onNavigateToModelSettings = onNavigateToModelSettings,
                onDockHeightChanged = { composerDockHeightPx = it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = startSafeInset, end = endSafeInset)
            )
        }
    }
}

@Composable
private fun ModelSelectionSheet(
    currentModelId: String,
    models: List<LlmModel>,
    onSelectModel: (LlmModel) -> Unit,
    onManageModels: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 620.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        Text(
            text = stringResource(R.string.nav_models),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 4.dp, bottom = 10.dp)
        )

        models.forEach { option ->
            val selected = option.id == currentModelId
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clickable(role = Role.Button) { onSelectModel(option) },
                shape = RoundedCornerShape(16.dp),
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.66f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = option.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${option.provider.displayName} · ${option.modelName}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (selected) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        TextButton(
            onClick = onManageModels,
            modifier = Modifier
                .align(Alignment.End)
                .padding(top = 4.dp, bottom = 8.dp)
        ) {
            Text(stringResource(R.string.model_settings_title))
        }
    }
}

@Composable
private fun ThinkingSettingsSheet(
    isDeepSeek: Boolean,
    thinkingEnabled: Boolean,
    onThinkingChange: (Boolean) -> Unit,
    effort: String?,
    effortOptions: List<String>,
    onEffortChange: (String) -> Unit,
    onDeepSeekEffortSelect: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = stringResource(R.string.chat_chip_thinking),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )

        if (isDeepSeek) {
            Text(
                text = stringResource(R.string.model_edit_thinking_effort),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                effortOptions.filter { it in DEEPSEEK_CHAT_EFFORTS }.forEach { option ->
                    FilterChip(
                        selected = thinkingEnabled && option == effort,
                        onClick = { onDeepSeekEffortSelect(option) },
                        label = { Text(reasoningEffortLabel(option, isDeepSeek = true)) }
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.model_edit_thinking),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.model_edit_thinking_effort),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = thinkingEnabled,
                    onCheckedChange = onThinkingChange
                )
            }

            if (thinkingEnabled && effortOptions.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.model_edit_thinking_effort),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    effortOptions.forEach { option ->
                        FilterChip(
                            selected = option == effort,
                            onClick = { onEffortChange(option) },
                            label = { Text(reasoningEffortLabel(option)) }
                        )
                    }
                }
            }
        }
    }
}

private val DEEPSEEK_CHAT_EFFORTS = listOf("low", "high", "max")

@Composable
private fun reasoningEffortLabel(value: String, isDeepSeek: Boolean = false): String = when {
    isDeepSeek && value == "high" -> stringResource(R.string.model_edit_effort_medium)
    isDeepSeek && value == "max" -> stringResource(R.string.model_edit_effort_high)
    value == "none" -> stringResource(R.string.model_edit_effort_none)
    value == "minimal" -> stringResource(R.string.model_edit_effort_minimal)
    value == "low" -> stringResource(R.string.model_edit_effort_low)
    value == "medium" -> stringResource(R.string.model_edit_effort_medium)
    value == "high" -> stringResource(R.string.model_edit_effort_high)
    value == "max" -> stringResource(R.string.model_edit_effort_max)
    value == "xhigh" -> stringResource(R.string.model_edit_effort_xhigh)
    else -> value
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatComposerBar(
    viewModel: ChatViewModel,
    model: LlmModel,
    isBusy: Boolean,
    snackbarHostState: SnackbarHostState,
    onNavigateToModelSettings: () -> Unit,
    onDockHeightChanged: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val inputText by viewModel.inputText.collectAsState()
    val allModels by viewModel.allModels.collectAsState()
    val selectedFile by viewModel.selectedFile.collectAsState()
    val thinkingEnabled by viewModel.thinkingEnabled.collectAsState()
    val reasoningEffort by viewModel.reasoningEffort.collectAsState()
    val effortOptions by viewModel.reasoningEffortOptions.collectAsState()
    val mcpEnabled by viewModel.mcpEnabled.collectAsState()
    val mcpServers by viewModel.mcpServers.collectAsState()
    val allowImages = model.supportsImageInput
    val photoPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    var activeSheet by remember { mutableStateOf<ComposerSheet?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    fun hasPhotoPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 34) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            val uri = data.data ?: return@rememberLauncherForActivityResult
            scope.launch {
                val file = withContext(Dispatchers.IO) {
                    selectFileFromUri(context, uri, allowImages = false)
                }
                if (file != null) {
                    viewModel.setSelectedFile(file)
                } else {
                    snackbarHostState.showSnackbar(context.getString(R.string.chat_file_read_error))
                }
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                selectFileFromUri(context, uri, allowImages = true)
            }
            if (file != null) {
                viewModel.setSelectedFile(file)
            } else {
                snackbarHostState.showSnackbar(context.getString(R.string.chat_file_read_error))
            }
        }
    }

    val photoPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        if (hasPhotoPermission()) {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(
                    context.getString(R.string.chat_photo_permission_required)
                )
            }
        }
    }

    val launchPhotoPicker = {
        if (hasPhotoPermission()) {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } else {
            photoPermissionLauncher.launch(photoPermission)
        }
    }

    val dismissSheet: (() -> Unit) -> Unit = { afterDismiss ->
        scope.launch {
            sheetState.hide()
            activeSheet = null
            afterDismiss()
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 760.dp)
            // Measure the outer dock including its floating margins, so the transcript
            // reserves exactly the space that is actually occupied.
            .onSizeChanged { onDockHeightChanged(it.height) }
            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f)
        ),
        tonalElevation = 1.dp,
        shadowElevation = 3.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 5.dp, bottom = 4.dp)
        ) {
            ChatInput(
                text = inputText,
                onTextChange = viewModel::updateInputText,
                onSend = viewModel::sendMessage,
                onStop = viewModel::stopGeneration,
                isBusy = isBusy,
                selectedFile = selectedFile,
                imagePickEnabled = allowImages,
                onAddFile = {
                    filePickerLauncher.launch(createFilePickerIntent())
                },
                onAddImage = launchPhotoPicker,
                onRemoveFile = viewModel::clearSelectedFile,
                bottomContent = {
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        // The available control rail, not physical screen pixels,
                        // determines whether compact labels are needed.
                        val configuredControlCount = 1 + (if (model.supportsThinking) 1 else 0) + (if (mcpServers.any { it.enabled }) 1 else 0)
                        val compactControls = maxWidth < 280.dp && configuredControlCount >= 3
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = if (compactControls) 0.dp else 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(
                                if (compactControls) 2.dp else 6.dp
                            ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ComposerSummaryControl(
                                modifier = Modifier.weight(if (compactControls) 1f else 1.2f),
                                icon = Icons.Filled.Memory,
                                text = model.name,
                                compact = compactControls,
                                compactText = model.name,
                                enabled = !isBusy,
                                onClick = { activeSheet = ComposerSheet.Model }
                            )

                            if (model.supportsThinking) {
                                val thinkingSummary = if (thinkingEnabled) {
                                    "${stringResource(R.string.chat_chip_thinking)} · ${reasoningEffort?.let { reasoningEffortLabel(it, isDeepSeek = model.provider == LlmProvider.DeepSeek) } ?: stringResource(R.string.model_edit_effort_medium)}"
                                } else {
                                    "${stringResource(R.string.chat_chip_thinking)} · ${stringResource(R.string.chip_off)}"
                                }
                                ComposerSummaryControl(
                                    modifier = Modifier.weight(1f),
                                    icon = Icons.Outlined.Psychology,
                                    text = thinkingSummary,
                                    compact = compactControls,
                                    compactText = thinkingSummary.replace(" · ", "·").replace(" ", ""),
                                    selected = thinkingEnabled,
                                    enabled = !isBusy,
                                    onClick = { activeSheet = ComposerSheet.Thinking }
                                )
                            }

                            if (mcpServers.any { it.enabled }) {
                                ComposerSummaryControl(
                                    modifier = Modifier.weight(if (compactControls) 1f else 0.76f),
                                    icon = Icons.Filled.Storage,
                                    text = "MCP · ${if (mcpEnabled) stringResource(R.string.chip_on) else stringResource(R.string.chip_off)}",
                                    compact = compactControls,
                                    compactText = stringResource(
                                        if (mcpEnabled) R.string.chat_chip_mcp_compact_on
                                        else R.string.chat_chip_mcp_compact_off
                                    ),
                                    selected = mcpEnabled,
                                    enabled = !isBusy,
                                    onClick = { viewModel.setMcpEnabled(!mcpEnabled) }
                                )
                            }
                        }
                    }
                }
            )
        }
    }

    ComposerSheetHost(
        activeSheet = activeSheet,
        sheetState = sheetState,
        onDismissRequest = { activeSheet = null }
    ) { sheet ->
        when (sheet) {
            ComposerSheet.Model -> ModelSelectionSheet(
                currentModelId = model.id,
                models = allModels,
                onSelectModel = { selected ->
                    dismissSheet { viewModel.setCurrentModel(selected.id) }
                },
                onManageModels = {
                    dismissSheet(onNavigateToModelSettings)
                }
            )
            ComposerSheet.Thinking -> ThinkingSettingsSheet(
                isDeepSeek = model.provider == LlmProvider.DeepSeek,
                thinkingEnabled = thinkingEnabled,
                onThinkingChange = viewModel::setThinkingEnabled,
                effort = reasoningEffort,
                effortOptions = effortOptions,
                onEffortChange = viewModel::setReasoningEffort,
                onDeepSeekEffortSelect = viewModel::selectDeepSeekThinkingEffort
            )
        }
    }
}

@Composable
internal fun ReturnToLatestControl(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(48.dp)
            .testTag("chat_return_to_latest")
    ) {
        Surface(
            modifier = Modifier
                .size(36.dp)
                .testTag("chat_return_to_latest_surface"),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.76f)
            ),
            shadowElevation = 1.dp
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.chat_return_to_latest),
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

internal fun markdownHeadingSpacingProfileFor(
    provider: LlmProvider
): MarkdownHeadingSpacingProfile =
    if (provider == LlmProvider.DeepSeek) {
        MarkdownHeadingSpacingProfile.DEEPSEEK
    } else {
        MarkdownHeadingSpacingProfile.DEFAULT
    }

@Composable
private fun ChatMessageList(
    viewModel: ChatViewModel,
    isBusy: Boolean,
    markdownHeadingSpacingProfile: MarkdownHeadingSpacingProfile,
    topContentPadding: androidx.compose.ui.unit.Dp,
    bottomContentPadding: androidx.compose.ui.unit.Dp,
    startSafeInset: androidx.compose.ui.unit.Dp,
    endSafeInset: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    val messages by viewModel.messages.collectAsState()
    val activeConversationId by viewModel.activeConversationId.collectAsState()
    val editingMessageId by viewModel.editingMessageId.collectAsState()
    val editingText by viewModel.editingText.collectAsState()

    // The active conversation ID keys its transient viewport state so switching
    // sessions cannot reuse the previous conversation's scroll position.
    // The list itself is chronological: oldest at index 0, newest at the end.
    val listState = rememberSaveable(
        activeConversationId,
        saver = LazyListState.Saver
    ) {
        LazyListState()
    }
    val scope = rememberCoroutineScope()

    // Keep one collector alive across activeConversationId/listState changes.
    // A request waits until the Compose state and list for its target conversation
    // have actually been recreated and measured, then is acknowledged exactly once.
    val currentListState = rememberUpdatedState(listState)
    val currentConversationId = rememberUpdatedState(activeConversationId)
    LaunchedEffect(viewModel) {
        viewModel.viewportNavigationRequest.filterNotNull().collectLatest { request ->
            snapshotFlow { currentConversationId.value }
                .first { it == request.conversationId }

            val targetState = currentListState.value
            if (request.targetUserMessageId != null) {
                val targetIndex = viewModel.messages.value.indexOfFirst {
                    it.id == request.targetUserMessageId
                }
                if (targetIndex >= 0) {
                    snapshotFlow { targetState.layoutInfo.totalItemsCount }
                        .first { it > targetIndex }
                    runCatching { targetState.animateScrollToItem(targetIndex) }
                }
            } else {
                val latestIndex = viewModel.messages.value.lastIndex
                if (latestIndex >= 0) {
                    snapshotFlow { targetState.layoutInfo.totalItemsCount }
                        .first { it > latestIndex }
                    runCatching { targetState.scrollToTimelineEnd(latestIndex) }
                }
            }

            viewModel.acknowledgeViewportNavigationRequest(request.requestId)
        }
    }

    val showReturnToLatest by remember(listState) {
        derivedStateOf { listState.canScrollForward }
    }

    Box(modifier = modifier) {
        ChatTimeline(
            messages = messages,
            state = listState,
            contentPadding = PaddingValues(
                start = 20.dp + startSafeInset,
                top = topContentPadding,
                end = 20.dp + endSafeInset,
                bottom = bottomContentPadding
            ),
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxWidth()
                .fillMaxHeight()
                .align(Alignment.Center)
        ) { index, message ->
            val isEditing = editingMessageId == message.id
            MessageBubble(
                message = message,
                isEditing = isEditing,
                editingText = if (isEditing) editingText else "",
                onEditTextChange = viewModel::updateEditingText,
                onSaveEdit = { viewModel.saveEditedMessage(message.id) },
                onCancelEdit = viewModel::cancelEditing,
                onEdit = { viewModel.startEditing(message.id) },
                onRegenerate = { viewModel.regenerateMessage(message.id) },
                isGenerating = isBusy,
                hasFollowingMessages = index < messages.lastIndex,
                markdownHeadingSpacingProfile = markdownHeadingSpacingProfile,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Explicit user action only. New tokens never trigger this scroll.
        if (showReturnToLatest && messages.isNotEmpty()) {
            ReturnToLatestControl(
                onClick = {
                    scope.launch {
                        runCatching { listState.animateToTimelineEnd(messages.lastIndex) }
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = 20.dp + endSafeInset,
                        bottom = bottomContentPadding + 16.dp
                    )
            )
        }

        if (messages.isEmpty() && !isBusy) {
            ChatEmptyWelcome()
        }
    }
}
