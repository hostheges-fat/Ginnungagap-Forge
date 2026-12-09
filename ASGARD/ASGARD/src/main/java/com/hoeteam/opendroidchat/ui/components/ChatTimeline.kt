package com.hoeteam.opendroidchat.ui.components

import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hoeteam.opendroidchat.data.Message

/**
 * The production conversation timeline.
 *
 * Messages are supplied in persisted chronological order. New messages are appended
 * at the end; this component deliberately owns no automatic follow policy.
 * Positioning is an explicit caller action.
 */
@Composable
internal fun ChatTimeline(
    messages: List<Message>,
    state: LazyListState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    itemContent: @Composable (index: Int, message: Message) -> Unit
) {
    LazyColumn(
        modifier = modifier,
        state = state,
        reverseLayout = false,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        itemsIndexed(
            items = messages,
            key = { _, message -> message.id },
            contentType = { _, message -> message.sender }
        ) { index, message ->
            itemContent(index, message)
        }
    }
}

/**
 * Restores a conversation directly at its final content edge.
 *
 * History restoration is not a user-requested reading animation; it should show the
 * latest content immediately and must not briefly expose the top of a very long reply.
 */
internal suspend fun LazyListState.scrollToTimelineEnd(lastIndex: Int) {
    if (lastIndex < 0) return
    scrollToItem(lastIndex, scrollOffset = 1_000_000)
}

/**
 * Smoothly returns to the latest message without triggering LazyList's long-distance
 * item teleport behavior. The whole journey is driven by bounded pixel-distance
 * animations, so both long timelines and very tall final messages move continuously.
 *
 * This helper is called only from the explicit "return to latest" button. It is never
 * used for token updates, Markdown reflow, IME changes, or background stream growth.
 */
internal suspend fun LazyListState.animateToTimelineEnd(lastIndex: Int) {
    if (lastIndex < 0) return

    // Walk the actual scroll range in pixel-sized viewport segments. Unlike
    // animateScrollToItem, this never teleports across a range of LazyColumn items,
    // and it also handles one very tall final message without a special jump.
    var segments = 0
    var stalledSegments = 0
    while (canScrollForward && segments < 512) {
        val info = layoutInfo
        val viewportHeight = (info.viewportEndOffset - info.viewportStartOffset)
            .coerceAtLeast(1)
            .toFloat()
        val requestedStep = viewportHeight * 1.25f

        val consumed = animateScrollBy(
            value = requestedStep,
            animationSpec = tween(
                durationMillis = 210,
                easing = androidx.compose.animation.core.LinearEasing
            )
        )
        if (consumed <= 0.5f) {
            stalledSegments += 1
            if (stalledSegments >= 2) break
        } else {
            stalledSegments = 0
        }
        segments += 1
    }

    if (canScrollForward) {
        // Defensive recovery for an interrupted/transient layout; the normal path
        // reaches the real end entirely through smooth pixel scroll segments.
        scrollToTimelineEnd(lastIndex)
    }
}
