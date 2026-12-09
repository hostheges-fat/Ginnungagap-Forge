package com.hoeteam.opendroidchat.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import com.hoeteam.opendroidchat.data.ConversationSummary
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.hoeteam.opendroidchat.data.ConversationHistoryState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class ConversationDrawerHistoryStateTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun reopeningDrawerUsesCachedHistoryImmediatelyWithoutLoadingFlash() {
        val cachedHistory = MutableStateFlow<ConversationHistoryState>(
            ConversationHistoryState.Loaded(
                listOf(ConversationSummary(id = "cached-session", title = "已缓存会话"))
            )
        )

        composeRule.setContent {
            val transition = remember { mutableStateOf("closed") }
            val history = collectConversationHistory(cachedHistory)

            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    Button(
                        onClick = {
                            transition.value = when (transition.value) {
                                "closed" -> "opening"
                                "opening" -> "open"
                                else -> "closed"
                            }
                        }
                    ) {
                        Text("Advance drawer transition")
                    }
                    Text("Drawer ${transition.value}")
                    Text(
                        text = when (history) {
                            ConversationHistoryState.Loading -> "Loading"
                            ConversationHistoryState.Failed -> "Failed"
                            is ConversationHistoryState.Loaded -> "History ready"
                        }
                    )
                }
            }
        }

        repeat(20) {
            composeRule.onNodeWithText("Advance drawer transition").performClick()
            composeRule.onNodeWithText("Drawer opening").assertExists()
            composeRule.onNodeWithText("History ready").assertExists()
            composeRule.onNodeWithText("Loading").assertDoesNotExist()

            composeRule.onNodeWithText("Advance drawer transition").performClick()
            composeRule.onNodeWithText("Drawer open").assertExists()
            composeRule.onNodeWithText("History ready").assertExists()

            composeRule.onNodeWithText("Advance drawer transition").performClick()
            composeRule.onNodeWithText("Drawer closed").assertExists()
            composeRule.onNodeWithText("History ready").assertExists()
        }
    }

    @Test
    fun loadingStateDoesNotRenderEmptyHistoryMessage() {
        composeRule.setContent {
            DrawerContentForTest(ConversationHistoryState.Loading)
        }

        composeRule.onNodeWithTag("history_loading_state").assertExists()
        composeRule.onNodeWithTag("history_empty_state").assertDoesNotExist()
    }

    @Test
    fun drawerChromeAndSearchRemainVisibleDuringColdHistoryLoad() {
        composeRule.setContent {
            DrawerContentForTest(ConversationHistoryState.Loading)
        }

        composeRule.onNodeWithTag("history_new_conversation").assertExists()
        composeRule.onNodeWithTag("history_search").assertExists()
        composeRule.onNodeWithTag("history_clear_all").assertExists()
        composeRule.onNodeWithTag("history_loading_state").assertExists()
    }

    @Test
    fun loadedEmptyStateRendersEmptyHistoryMessage() {
        composeRule.setContent {
            DrawerContentForTest(ConversationHistoryState.Loaded(emptyList()))
        }

        composeRule.onNodeWithTag("history_empty_state").assertExists()
        composeRule.onNodeWithTag("history_loading_state").assertDoesNotExist()
    }


    @Test
    fun historySearchMatchesBothConversationTitlesAndPreviews() {
        val summaries = listOf(
            ConversationSummary(
                id = "alpha-session",
                title = "Alpha project notes",
                preview = "ordinary preview"
            ),
            ConversationSummary(
                id = "beta-session",
                title = "Beta journal",
                preview = "needle phrase in the preview"
            )
        )
        composeRule.setContent {
            DrawerContentForTest(ConversationHistoryState.Loaded(summaries))
        }

        val search = composeRule.onNodeWithTag("history_search")
        search.performTextInput("ALPHA")
        composeRule.onNodeWithText("Alpha project notes").assertExists()
        composeRule.onNodeWithText("Beta journal").assertDoesNotExist()

        search.performTextClearance()
        search.performTextInput("needle phrase")
        composeRule.onNodeWithText("Beta journal").assertExists()
        composeRule.onNodeWithText("Alpha project notes").assertDoesNotExist()
    }

    @Test
    fun historyRowOpensAndMenuActionsReachTheCorrectCallbacks() {
        val summary = ConversationSummary(
            id = "session-actions",
            title = "Original session",
            preview = "A saved conversation"
        )
        var openedId: String? = null
        var pinnedId: String? = null
        var renamed: Pair<String, String>? = null
        var deletedId: String? = null

        composeRule.setContent {
            DrawerContentForTest(
                state = ConversationHistoryState.Loaded(listOf(summary)),
                onOpenConversation = { openedId = it.id },
                onTogglePinConversation = { pinnedId = it.id },
                onRenameConversation = { item, title -> renamed = item.id to title },
                onDeleteConversation = { deletedId = it.id }
            )
        }

        composeRule.onNodeWithTag("history_item_row_session-actions").performClick()
        composeRule.runOnIdle { assertEquals("session-actions", openedId) }

        val actions = composeRule.onNodeWithTag("history_item_actions_session-actions")
        actions.performClick()
        composeRule.onNodeWithTag("history_pin_action").performClick()
        composeRule.runOnIdle { assertEquals("session-actions", pinnedId) }

        actions.performClick()
        composeRule.onNodeWithTag("history_rename_action").performClick()
        val renameField = composeRule.onNodeWithTag("history_rename_input")
        renameField.performTextClearance()
        renameField.performTextInput("Renamed session")
        composeRule.onNodeWithTag("history_rename_confirm").performClick()
        composeRule.runOnIdle {
            assertEquals("session-actions" to "Renamed session", renamed)
        }

        actions.performClick()
        composeRule.onNodeWithTag("history_delete_action").performClick()
        composeRule.onNodeWithTag("history_delete_confirm").performClick()
        composeRule.runOnIdle { assertEquals("session-actions", deletedId) }
    }

    @Test
    fun clearingHistoryRequiresAnExplicitConfirmation() {
        var clearCalls = 0
        composeRule.setContent {
            DrawerContentForTest(
                state = ConversationHistoryState.Loaded(
                    listOf(ConversationSummary(id = "session-clear", title = "Keep until confirmed"))
                ),
                onClearAllConversations = { clearCalls++ }
            )
        }

        composeRule.onNodeWithTag("history_clear_all").performClick()
        composeRule.runOnIdle { assertEquals(0, clearCalls) }
        composeRule.onNodeWithTag("history_clear_all_confirm").performClick()
        composeRule.runOnIdle { assertEquals(1, clearCalls) }
    }

    private companion object {
        @Composable
        fun DrawerContentForTest(
            state: ConversationHistoryState,
            onNewConversation: () -> Unit = {},
            onOpenConversation: (ConversationSummary) -> Unit = {},
            onDeleteConversation: (ConversationSummary) -> Unit = {},
            onClearAllConversations: () -> Unit = {},
            onRetryHistory: () -> Unit = {},
            onRenameConversation: (ConversationSummary, String) -> Unit = { _, _ -> },
            onTogglePinConversation: (ConversationSummary) -> Unit = {},
            onOpenSettings: () -> Unit = {}
        ) {
            MaterialTheme {
                ConversationDrawerContent(
                    historyState = state,
                    activeConversationId = null,
                    isGenerating = false,
                    onNewConversation = onNewConversation,
                    onOpenConversation = onOpenConversation,
                    onDeleteConversation = onDeleteConversation,
                    onClearAllConversations = onClearAllConversations,
                    onRetryHistory = onRetryHistory,
                    onRenameConversation = onRenameConversation,
                    onTogglePinConversation = onTogglePinConversation,
                    onOpenSettings = onOpenSettings
                )
            }
        }
    }
}
