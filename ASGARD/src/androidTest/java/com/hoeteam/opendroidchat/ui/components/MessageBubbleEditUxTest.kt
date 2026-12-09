package com.hoeteam.opendroidchat.ui.components

import android.content.ClipData
import android.content.ClipboardManager as AndroidClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Text
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hoeteam.opendroidchat.R
import com.hoeteam.opendroidchat.data.Message
import com.hoeteam.opendroidchat.data.Sender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageBubbleEditUxTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun userMessage() = Message(
        id = 1001L,
        text = "Original prompt",
        sender = Sender.USER
    )

    private fun awaitClipboardText(
        clipboard: AndroidClipboardManager,
        expected: String
    ) {
        fun currentText(): String? = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()

        // Clipboard is a system service. Compose idleness does not guarantee
        // that the cross-process clipboard update is already observable.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            currentText() == expected
        }
        assertEquals(expected, currentText())
    }


    @Test
    fun longPressOnUserMessageShowsEditActionAndInvokesEdit() {
        var editCalls = 0
        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = userMessage(),
                    onEdit = { editCalls++ }
                )
            }
        }

        composeRule.onNodeWithText("Original prompt", useUnmergedTree = true)
            .performTouchInput { longClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_menu").assertExists()
        composeRule.onNodeWithTag("message_action_edit").assertExists()
        composeRule.onNodeWithTag("message_action_share").assertExists()
        composeRule.onNodeWithTag("message_action_regenerate").assertDoesNotExist()
        composeRule.onNodeWithTag("message_action_edit").performClick()
        composeRule.runOnIdle { assertEquals(1, editCalls) }
    }


    @Test
    fun doubleTapSelectsTheWholeParagraphInsteadOfOneWord() {
        val paragraph = "Double tap should select this entire paragraph."
        composeRule.setContent {
            MaterialTheme {
                val state = androidx.compose.foundation.text.selection.rememberSelectionState()
                Column {
                    SelectableMessageBlock(selectionState = state) {
                        Text(paragraph, modifier = Modifier.testTag("selectable_paragraph"))
                    }
                    Text(
                        state.selectedTexts.joinToString(separator = "") { it.text },
                        modifier = Modifier.testTag("selected_text_result")
                    )
                }
            }
        }

        composeRule.onNodeWithTag("selectable_paragraph")
            .performTouchInput { doubleClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("selected_text_result").assertTextEquals(paragraph)
    }


    @Test
    fun longPressOnAssistantTableShowsContextMenuAndCopiesMarkdown() {
        val markdown = "| Name | Value |\n| --- | --- |\n| Revenue | 42 |"
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as AndroidClipboardManager

        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = Message(
                        id = 1003L,
                        text = markdown,
                        sender = Sender.LLM
                    )
                )
            }
        }

        // The Markdown renderer exposes table content as a composite layout, not
        // necessarily as an independent Text semantics node for every cell.
        composeRule.onNodeWithTag("message_markdown_table")
            .performTouchInput { longClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_menu").assertExists()
        composeRule.onNodeWithTag("message_action_copy").performClick()
        composeRule.waitForIdle()

        awaitClipboardText(clipboard, markdown)
    }


    @Test
    fun longPressOnBlockMathKeepsMessageActionsAndCopiesOriginalLatex() {
        val markdown = """Before formula.

$$
\int_0^1 x^2 \, dx = \frac{1}{3}
$$

After formula."""
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as AndroidClipboardManager
        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = Message(id = 1006L, text = markdown, sender = Sender.LLM)
                )
            }
        }

        composeRule.onNodeWithTag("message_markdown_block_math")
            .performTouchInput { longClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_menu").assertExists()
        composeRule.onNodeWithTag("message_action_copy").performClick()
        composeRule.waitForIdle()

        awaitClipboardText(clipboard, markdown)
    }

    @Test
    fun longPressOnAssistantMessageShowsContextMenuAndCopiesFullMessage() {
        val responseText = "Selectable assistant response."
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as AndroidClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("selection-test", "stale clipboard value"))
        composeRule.setContent {
            MaterialTheme {
                MessageBubble(message = Message(id = 1002L, text = responseText, sender = Sender.LLM))
            }
        }
        composeRule.onNodeWithText(responseText, useUnmergedTree = true)
            .performTouchInput { longClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_menu").assertExists()
        composeRule.onNodeWithTag("message_action_copy").performClick()
        composeRule.waitForIdle()
        awaitClipboardText(clipboard, responseText)
        composeRule.onNodeWithTag("message_action_menu").assertDoesNotExist()
    }


    @Test
    fun longPressOnAssistantMessageShowsRegenerateAndShareActions() {
        var regenerateCalls = 0
        val responseText = "Assistant answer with actions."
        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = Message(id = 1004L, text = responseText, sender = Sender.LLM),
                    onRegenerate = { regenerateCalls++ }
                )
            }
        }

        composeRule.onNodeWithText(responseText, useUnmergedTree = true)
            .performTouchInput { longClick(center) }
        composeRule.waitForIdle()

        val menu = composeRule.onNodeWithTag("message_action_menu")
        menu.assertExists()
        assertTrue(
            "The context menu should use the wider reference-style floating panel",
            menu.fetchSemanticsNode().boundsInRoot.width >= with(composeRule.density) { 224.dp.toPx() }
        )
        composeRule.onNodeWithTag("message_action_copy").assertExists()
        composeRule.onNodeWithTag("message_action_select_text").assertExists()
        composeRule.onNodeWithTag("message_action_share").assertExists()
        composeRule.onNodeWithTag("message_action_regenerate").assertExists()
        composeRule.onNodeWithTag("message_action_edit").assertDoesNotExist()

        composeRule.onNodeWithTag("message_action_regenerate").performClick()
        composeRule.runOnIdle { assertEquals(1, regenerateCalls) }
    }

    @Test
    fun doubleTapOnMessageSelectsTextWithoutOpeningLongPressMenu() {
        val responseText = "Double tapping selects this logical paragraph."
        composeRule.setContent {
            MaterialTheme {
                MessageBubble(message = Message(id = 1005L, text = responseText, sender = Sender.LLM))
            }
        }

        composeRule.onNodeWithText(responseText, useUnmergedTree = true)
            .performTouchInput { doubleClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_menu").assertDoesNotExist()
    }

    @Test
    fun editingEarlierMessageShowsImpactBeforeRegeneration() {
        var saveCalls = 0

        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = userMessage(),
                    isEditing = true,
                    editingText = "Edited prompt",
                    hasFollowingMessages = true,
                    onSaveEdit = { saveCalls++ }
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.message_edit_heading)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.message_edit_impact_notice)).assertExists()
        composeRule.onNodeWithTag("message_edit_apply").performClick()

        composeRule.runOnIdle { assertEquals(1, saveCalls) }
    }

    @Test
    fun cancellingEditDoesNotSave() {
        var saveCalls = 0

        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = userMessage(),
                    isEditing = true,
                    editingText = "Edited prompt",
                    hasFollowingMessages = true,
                    onSaveEdit = { saveCalls++ }
                )
            }
        }

        composeRule.onNodeWithTag("message_edit_cancel").performClick()
        composeRule.runOnIdle { assertEquals(0, saveCalls) }
    }

    @Test
    fun editingLastMessageDoesNotShowTruncationNotice() {
        composeRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = userMessage(),
                    isEditing = true,
                    editingText = "Edited prompt",
                    hasFollowingMessages = false
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.message_edit_heading)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.message_edit_impact_notice)).assertDoesNotExist()
    }

}
