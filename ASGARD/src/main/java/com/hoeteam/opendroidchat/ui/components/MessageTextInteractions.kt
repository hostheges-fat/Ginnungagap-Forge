package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Long press opens Asitdo's single message menu. A double tap selects the
 * complete logical paragraph or code/table block.
 *
 * Pointer changes are observed in the Initial pass so the child text selection
 * recognizer cannot consume the down event before this block sees it. The
 * observer never consumes events, leaving ordinary drags and selection handles
 * to the native SelectionContainer.
 */
@Composable
internal fun SelectableMessageBlock(
    modifier: Modifier = Modifier,
    selectable: Boolean = true,
    selectionState: SelectionState? = null,
    onLongPress: ((Offset, LayoutCoordinates, () -> Unit) -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val localSelectionState = rememberSelectionState()
    val activeSelectionState = selectionState ?: localSelectionState
    val currentOnLongPress = rememberUpdatedState(onLongPress)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }

    val gestures = Modifier
        .onGloballyPositioned { coordinates = it }
        .pointerInput(activeSelectionState, selectable) {
            var previousTapUptime = Long.MIN_VALUE
            var previousTapPosition = Offset.Zero

            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial
                )
                val elapsed = down.uptimeMillis - previousTapUptime
                val isSecondTap =
                    previousTapUptime != Long.MIN_VALUE &&
                        elapsed in viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis &&
                        (down.position - previousTapPosition).getDistance() <= viewConfiguration.touchSlop * 2f

                var movedBeyondSlop = false
                var pointerCancelled = false
                var pointerReleased = false
                var completedTapUptime = Long.MIN_VALUE
                var completedTapPosition = Offset.Zero

                // Keep the PointerInputChange outside the timeout result so Kotlin
                // does not widen the returned event type across the nullable timeout.
                val longPressTimedOut = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null) {
                            pointerCancelled = true
                            return@withTimeoutOrNull
                        }

                        if (!change.pressed) {
                            pointerReleased = true
                            completedTapUptime = change.uptimeMillis
                            completedTapPosition = change.position
                            return@withTimeoutOrNull
                        }

                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            movedBeyondSlop = true
                            return@withTimeoutOrNull
                        }
                    }
                }

                when {
                    longPressTimedOut == null && !movedBeyondSlop && !pointerCancelled -> {
                        previousTapUptime = Long.MIN_VALUE
                        coordinates?.let { currentCoordinates ->
                            currentOnLongPress.value?.invoke(
                                down.position,
                                currentCoordinates
                            ) {
                                activeSelectionState.selectAll()
                            }
                        }

                        // The app menu appears while the finger is still down.
                        // Wait for release without consuming the user's pointer stream.
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.none { it.id == down.id && it.pressed }) break
                        }
                    }

                    pointerReleased && isSecondTap -> {
                        // The child SelectionContainer processes this up event in
                        // Main first; then expand its word selection to the whole block.
                        awaitPointerEvent(PointerEventPass.Main)
                        if (selectable) activeSelectionState.selectAll()
                        previousTapUptime = Long.MIN_VALUE
                    }

                    pointerReleased -> {
                        previousTapUptime = completedTapUptime
                        previousTapPosition = completedTapPosition
                    }

                    else -> {
                        previousTapUptime = Long.MIN_VALUE
                    }
                }
            }
        }

    if (selectable) {
        CompositionLocalProvider(
            // MessageBubble owns the unified copy/select/edit/share menu. Do not
            // also launch Compose's native ActionMode/PopupWindow for the same press.
            LocalTextContextMenuToolbarProvider provides null,
            LocalTextContextMenuDropdownProvider provides null
        ) {
            SelectionContainer(
                state = activeSelectionState,
                modifier = modifier.then(gestures)
            ) {
                content()
            }
        }
    } else {
        androidx.compose.foundation.layout.Box(modifier = modifier.then(gestures)) {
            content()
        }
    }
}
