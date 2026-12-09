package com.hoeteam.opendroidchat.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.hoeteam.opendroidchat.data.ConversationHistoryState
import kotlinx.coroutines.flow.StateFlow

/**
 * Collect history inside the drawer subtree, not in the navigation root.
 *
 * StateFlow.collectAsState() seeds the first frame from StateFlow.value. The drawer
 * therefore renders cached history from the first visible frame, including while
 * the sheet is only partly open or the opening gesture is held.
 */
@Composable
fun collectConversationHistory(
    source: StateFlow<ConversationHistoryState>
): ConversationHistoryState = source.collectAsState().value
