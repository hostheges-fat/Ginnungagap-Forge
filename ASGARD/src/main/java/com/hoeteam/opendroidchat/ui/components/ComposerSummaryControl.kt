package com.hoeteam.opendroidchat.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Compact status entry for the chat composer.
 *
 * The hit target stays fixed at 48dp. Only the row content receives a tiny
 * press-scale, while selected-state colors transition independently.
 */
@Composable
fun ComposerSummaryControl(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    text: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    compactText: String = text,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val targetContainer = if (selected) {
        scheme.primaryContainer.copy(alpha = 0.78f)
    } else {
        scheme.surfaceContainerLow
    }
    val targetContent = if (selected) {
        scheme.onPrimaryContainer
    } else {
        scheme.onSurfaceVariant
    }
    val targetBorder = scheme.outlineVariant.copy(alpha = if (selected) 0.82f else 0.68f)

    val container by animateColorAsState(
        targetValue = targetContainer,
        animationSpec = tween(durationMillis = 160),
        label = "composer-summary-container"
    )
    val content by animateColorAsState(
        targetValue = targetContent,
        animationSpec = tween(durationMillis = 160),
        label = "composer-summary-content"
    )
    val border by animateColorAsState(
        targetValue = targetBorder,
        animationSpec = tween(durationMillis = 160),
        label = "composer-summary-border"
    )

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val contentScale by animateFloatAsState(
        targetValue = if (enabled && isPressed) 0.975f else 1f,
        animationSpec = tween(durationMillis = 100),
        label = "composer-summary-press-scale"
    )

    BoxWithConstraints(
        modifier = modifier
            // Preserve the full 48dp interactive target, while reducing the visible
            // chip body to the compact height used by the reference composer.
            .height(48.dp)
            .widthIn(min = 48.dp)
            .clickable(
                interactionSource = interactionSource,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        val compactContent = compact || maxWidth < 100.dp
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .testTag("composer_summary_control_surface")
                .graphicsLayer {
                    scaleX = contentScale
                    scaleY = contentScale
                },
            shape = RoundedCornerShape(18.dp),
            color = container,
            border = BorderStroke(1.dp, border)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compactContent) 1.dp else 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!compactContent) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = content
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = if (compactContent) compactText else text,
                    modifier = Modifier.weight(1f),
                    style = if (compactContent) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!compactContent) {
                    Icon(
                        imageVector = Icons.Filled.ArrowDropDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = content.copy(alpha = 0.76f)
                    )
                }
            }
        }
    }
}
