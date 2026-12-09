/*
OpenDroidChat Chat Input Component
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hoeteam.opendroidchat.R
import com.hoeteam.opendroidchat.data.SelectedFile

@Composable
fun ChatInput(
    text: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    isBusy: Boolean,
    onStop: () -> Unit = {},
    selectedFile: SelectedFile? = null,
    imagePickEnabled: Boolean = false,
    onAddFile: () -> Unit = {},
    onAddImage: () -> Unit = {},
    onRemoveFile: () -> Unit = {},
    bottomContent: @Composable () -> Unit = {}
) {
    val fabInteractionSource = remember { MutableInteractionSource() }
    val isFabPressed by fabInteractionSource.collectIsPressedAsState()
    val addFileInteractionSource = remember { MutableInteractionSource() }
    val isAddPressed by addFileInteractionSource.collectIsPressedAsState()
    var showAttachmentMenu by remember { mutableStateOf(false) }

    LaunchedEffect(imagePickEnabled) {
        if (!imagePickEnabled) showAttachmentMenu = false
    }

    // Keep the action disabled while idle with an empty draft. Typing activates the
    // same fixed right-end slot; generation changes that slot to Stop.
    val canSend = (text.isNotBlank() || selectedFile != null) && !isBusy
    val isActionEnabled = isBusy || canSend
    val actionDescription = stringResource(if (isBusy) R.string.chat_stop else R.string.chat_send)
    val actionIconScale by animateFloatAsState(
        targetValue = if (isFabPressed) 0.90f else 1f,
        animationSpec = tween(durationMillis = 90),
        label = "composer-action-press-scale"
    )

    Column(
        // MainNavigation 已在路由容器处理系统导航栏 inset；这里仅保留输入框自身留白
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        if (selectedFile != null) {
            FileChip(
                fileName = selectedFile.fileName,
                isCodeFile = selectedFile.isCodeFile,
                isImage = selectedFile.isImage,
                onRemove = onRemoveFile,
                modifier = Modifier.padding(bottom = 4.dp)
            )
        }

        // The editor stays alone in the upper row. The lower rail follows the
        // DeepSeek layout rhythm: model/thinking, attachment, then one fixed action
        // at the far right (send while idle, stop while generating).
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = null,
            tonalElevation = 0.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // BasicTextField avoids the Material TextField indication incompatibility
                    // in the current Compose dependency set.
                    BasicTextField(
                        value = text,
                        onValueChange = onTextChange,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 6.dp)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("chat_input_text_field"),
                        enabled = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Send,
                            autoCorrectEnabled = false
                        ),
                        keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                        maxLines = 5,
                        decorationBox = { innerTextField ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.chat_input_placeholder),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f),
                    thickness = 0.7.dp
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        bottomContent()
                    }

                    // Attachment and the send/stop action share the lower shortcut rail.
                    Box(
                        modifier = Modifier.size(48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            modifier = Modifier.size(34.dp),
                            shape = CircleShape,
                            color = Color.Transparent,
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
                            )
                        ) {}
                        IconButton(
                            onClick = {
                                if (imagePickEnabled) {
                                    showAttachmentMenu = true
                                } else {
                                    onAddFile()
                                }
                            },
                            interactionSource = addFileInteractionSource,
                            enabled = !isBusy,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("chat_add_attachment_button")
                        ) {
                            Icon(
                                Icons.Filled.Add,
                                contentDescription = stringResource(
                                    if (imagePickEnabled) R.string.chat_add_attachment
                                    else R.string.chat_add_file
                                ),
                                modifier = Modifier.size(20.dp),
                                tint = if (isAddPressed) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        DropdownMenu(
                            expanded = showAttachmentMenu,
                            onDismissRequest = { showAttachmentMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_attach_file)) },
                                leadingIcon = {
                                    Icon(Icons.Filled.Description, contentDescription = null)
                                },
                                onClick = {
                                    showAttachmentMenu = false
                                    onAddFile()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_attach_image)) },
                                leadingIcon = {
                                    Icon(Icons.Filled.Image, contentDescription = null)
                                },
                                onClick = {
                                    showAttachmentMenu = false
                                    onAddImage()
                                }
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("chat_send_stop_button")
                            .clickable(
                                interactionSource = fabInteractionSource,
                                indication = null,
                                enabled = isActionEnabled,
                                role = Role.Button
                            ) {
                                if (isBusy) onStop() else onSend()
                            }
                            .semantics { contentDescription = actionDescription },
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            modifier = Modifier
                                .size(36.dp)
                                .graphicsLayer {
                                    scaleX = actionIconScale
                                    scaleY = actionIconScale
                                }
                                .testTag("chat_send_stop_surface"),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                1.dp,
                                if (isActionEnabled) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                }
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Crossfade(
                                    targetState = isBusy,
                                    animationSpec = tween(durationMillis = 140),
                                    label = "send-stop-icon"
                                ) { busy ->
                                    Icon(
                                        imageVector = if (busy) {
                                            Icons.Filled.Stop
                                        } else {
                                            Icons.AutoMirrored.Filled.Send
                                        },
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .testTag(if (busy) "chat_stop_icon" else "chat_send_icon"),
                                        tint = if (isActionEnabled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
@Composable
private fun FileChip(
    fileName: String,
    isCodeFile: Boolean,
    isImage: Boolean,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
        ),
        modifier = modifier.height(36.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxHeight()
                .padding(start = 8.dp, end = 4.dp)
        ) {
            Icon(
                imageVector = when {
                    isImage -> Icons.Filled.Image
                    isCodeFile -> Icons.Filled.Code
                    else -> Icons.Filled.Description
                },
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = fileName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.chat_remove_file),
                modifier = Modifier
                    .size(18.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onRemove
                    ),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}