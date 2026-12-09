package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.hoeteam.opendroidchat.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ChatInputStopTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun sendStopIconStateAndAccessibleActionChangeWithoutResizingTheButton() {
        val busy = mutableStateOf(false)
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "hello",
                    onTextChange = {},
                    onSend = {},
                    isBusy = busy.value,
                    onStop = {}
                )
            }
        }

        val button = composeRule.onNodeWithTag("chat_send_stop_button")
        button.assertContentDescriptionEquals(context.getString(R.string.chat_send))
        button.assertHeightIsEqualTo(48.dp)
        composeRule.onNodeWithTag("chat_send_icon", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("chat_stop_icon", useUnmergedTree = true).assertDoesNotExist()

        composeRule.runOnIdle {
            busy.value = true
        }
        composeRule.waitForIdle()

        button.assertContentDescriptionEquals(context.getString(R.string.chat_stop))
        button.assertHeightIsEqualTo(48.dp)
        composeRule.onNodeWithTag("chat_send_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("chat_stop_icon", useUnmergedTree = true).assertExists()
    }

    @Test
    fun primaryActionSurfaceShrinksWhilePressedAndRestoresAfterRelease() {
        val busy = mutableStateOf(false)
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "hello",
                    onTextChange = {},
                    onSend = {},
                    isBusy = busy.value,
                    onStop = {}
                )
            }
        }

        val button = composeRule.onNodeWithTag("chat_send_stop_button")
        val surface = composeRule.onNodeWithTag("chat_send_stop_surface", useUnmergedTree = true)
        button.assertHeightIsEqualTo(48.dp)
        val initialBounds = surface.fetchSemanticsNode().boundsInRoot

        button.performTouchInput { down(center) }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(90L)
        composeRule.waitForIdle()
        val pressedBounds = surface.fetchSemanticsNode().boundsInRoot
        val oneDp = with(composeRule.density) { 1.dp.toPx() }
        assertTrue(
            "The 36dp visual surface must shrink while its 48dp hit target stays fixed",
            initialBounds.width > pressedBounds.width + oneDp
        )
        button.assertHeightIsEqualTo(48.dp)

        button.performTouchInput { up() }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(120L)
        composeRule.waitForIdle()
        val releasedBounds = surface.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "The visual surface must return to its resting size after release",
            releasedBounds.width > pressedBounds.width + oneDp
        )
        assertTrue(
            "The released visual surface must return close to its original size",
            kotlin.math.abs(releasedBounds.width - initialBounds.width) <= oneDp
        )
        button.assertHeightIsEqualTo(48.dp)
    }

    @Test
    fun sendAndStopIconsOverlapDuringTheCrossfadeTransition() {
        val busy = mutableStateOf(false)
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "hello",
                    onTextChange = {},
                    onSend = {},
                    isBusy = busy.value,
                    onStop = {}
                )
            }
        }

        val sendIcon = composeRule.onNodeWithTag("chat_send_icon", useUnmergedTree = true)
        val stopIcon = composeRule.onNodeWithTag("chat_stop_icon", useUnmergedTree = true)
        sendIcon.assertExists()
        stopIcon.assertDoesNotExist()

        composeRule.runOnIdle { busy.value = true }
        composeRule.mainClock.advanceTimeBy(70L)

        sendIcon.assertExists()
        stopIcon.assertExists()
        assertTrue(
            "The outgoing send icon must still be painted during the crossfade",
            countVisiblePixels(sendIcon.captureToImage().toPixelMap()) > 0
        )
        assertTrue(
            "The incoming stop icon must already be painted during the crossfade",
            countVisiblePixels(stopIcon.captureToImage().toPixelMap()) > 0
        )

        composeRule.mainClock.advanceTimeBy(100L)
        sendIcon.assertDoesNotExist()
        stopIcon.assertExists()
    }

    private fun countVisiblePixels(pixelMap: androidx.compose.ui.graphics.PixelMap): Int {
        var count = 0
        for (x in 0 until pixelMap.width) {
            for (y in 0 until pixelMap.height) {
                if (pixelMap[x, y].alpha > 0.5f) count++
            }
        }
        return count
    }



    @Test
    fun composerKeepsWritingRowAboveCompactAttachmentAndModelControlRail() {
        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "",
                    onTextChange = {},
                    onSend = {},
                    isBusy = false,
                    bottomContent = {
                        androidx.compose.material3.Text(
                            text = "DeepSeek",
                            modifier = androidx.compose.ui.Modifier.testTag("composer_model_control")
                        )
                    }
                )
            }
        }
        composeRule.waitForIdle()

        val input = composeRule.onNodeWithTag("chat_input_text_field")
        val send = composeRule.onNodeWithTag("chat_send_stop_button")
        val attachment = composeRule.onNodeWithTag("chat_add_attachment_button")
        val model = composeRule.onNodeWithTag("composer_model_control")
        input.assertExists()
        send.assertHeightIsEqualTo(48.dp)
        attachment.assertHeightIsEqualTo(48.dp)
        composeRule.onNodeWithTag("chat_send_stop_surface", useUnmergedTree = true).assertHeightIsEqualTo(36.dp)
        model.assertExists()

        val inputBounds = input.fetchSemanticsNode().boundsInRoot
        val attachmentBounds = attachment.fetchSemanticsNode().boundsInRoot
        val modelBounds = model.fetchSemanticsNode().boundsInRoot
        val sendBounds = send.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "The attachment action must remain in the compact lower control rail",
            attachmentBounds.center.y > inputBounds.center.y
        )
        assertTrue(
            "The model selector, attachment, and send action must share one lower-control baseline",
            kotlin.math.abs(modelBounds.center.y - attachmentBounds.center.y) < with(composeRule.density) { 8.dp.toPx() } &&
                kotlin.math.abs(attachmentBounds.center.y - sendBounds.center.y) < with(composeRule.density) { 8.dp.toPx() }
        )
        assertTrue(
            "Attachment action follows the model/thinking controls, as in the reference layout",
            attachmentBounds.center.x > modelBounds.center.x
        )
        assertTrue(
            "The send action occupies the fixed far-right slot after attachments",
            sendBounds.center.x > attachmentBounds.center.x
        )
    }


    @Test
    fun threeSummaryControlsKeepTouchTargetsAndLocalizedLabelsAtCompactPhoneWidths() {
        val windowWidth = mutableStateOf(360.dp)
        val mcpOnLabel = InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.chat_chip_mcp_compact_on)
        composeRule.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Box(
                    Modifier.width(windowWidth.value).padding(horizontal = 12.dp)
                ) {
                    ChatInput(
                        text = "",
                        onTextChange = {},
                        onSend = {},
                        isBusy = false,
                        bottomContent = {
                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val configuredControlCount = 3
                                val compact = maxWidth < 280.dp && configuredControlCount >= 3
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = if (compact) 0.dp else 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                ) {
                                    ComposerSummaryControl(
                                        modifier = Modifier.weight(if (compact) 1f else 1.2f).testTag("compact_model_control"),
                                        icon = Icons.Filled.Memory,
                                        text = "DeepSeek",
                                        compact = compact,
                                        compactText = "DeepSeek",
                                        onClick = {}
                                    )
                                    ComposerSummaryControl(
                                        modifier = Modifier.weight(1f).testTag("compact_thinking_control"),
                                        icon = Icons.Filled.Memory,
                                        text = "思考 · 低",
                                        compact = compact,
                                        compactText = "思考·低",
                                        selected = true,
                                        onClick = {}
                                    )
                                    ComposerSummaryControl(
                                        modifier = Modifier.weight(if (compact) 1f else 0.76f).testTag("compact_mcp_control"),
                                        icon = Icons.Filled.Memory,
                                        text = "MCP · 开",
                                        compact = compact,
                                        compactText = mcpOnLabel,
                                        selected = true,
                                        onClick = {}
                                    )
                                }
                            }
                        }
                    )
                }
            }
        }

        fun assertLayout(widthLabel: String) {
            composeRule.waitForIdle()
            val model = composeRule.onNodeWithTag("compact_model_control").fetchSemanticsNode().boundsInRoot
            val thinking = composeRule.onNodeWithTag("compact_thinking_control").fetchSemanticsNode().boundsInRoot
            val mcp = composeRule.onNodeWithTag("compact_mcp_control").fetchSemanticsNode().boundsInRoot
            val attachment = composeRule.onNodeWithTag("chat_add_attachment_button").fetchSemanticsNode().boundsInRoot
            val action = composeRule.onNodeWithTag("chat_send_stop_button").fetchSemanticsNode().boundsInRoot
            val minimumTarget = with(composeRule.density) { 48.dp.toPx() }

            assertTrue("$widthLabel model selector keeps 48dp width", model.width >= minimumTarget)
            assertTrue("$widthLabel thinking selector keeps 48dp width", thinking.width >= minimumTarget)
            assertTrue("$widthLabel MCP selector keeps 48dp width", mcp.width >= minimumTarget)
            assertTrue("$widthLabel model selector keeps 48dp height", model.height >= minimumTarget)
            assertTrue("$widthLabel thinking selector keeps 48dp height", thinking.height >= minimumTarget)
            assertTrue("$widthLabel MCP selector keeps 48dp height", mcp.height >= minimumTarget)
            assertTrue("$widthLabel controls do not overlap", model.right <= thinking.left && thinking.right <= mcp.left)
            assertTrue("$widthLabel attachment stays after the controls", mcp.center.x < attachment.center.x)
            assertTrue("$widthLabel send/stop remains far right", attachment.center.x < action.center.x)

            composeRule.onAllNodesWithTag("composer_summary_control_surface", useUnmergedTree = true)
                .assertCountEquals(3)

            listOf("DeepSeek", "思考·低", mcpOnLabel).forEach { label ->
                val results = mutableListOf<TextLayoutResult>()
                composeRule.onNodeWithText(label, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
                assertEquals("$widthLabel label should expose one measured line: $label", 1, results.size)
                assertEquals("$widthLabel label must remain single-line: $label", 1, results.single().lineCount)
                assertTrue("$widthLabel label must not be ellipsized or clipped: $label", !results.single().didOverflowWidth)
            }
        }

        assertLayout("336dp inner width")
        composeRule.runOnIdle { windowWidth.value = 320.dp }
        assertLayout("296dp inner width")
    }

    @Test
    fun rightmostSendActionKeepsItsPositionWhileDraftChanges() {
        val draft = mutableStateOf("")
        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = draft.value,
                    onTextChange = { draft.value = it },
                    onSend = {},
                    isBusy = false
                )
            }
        }

        val action = composeRule.onNodeWithTag("chat_send_stop_button")
        action.assertExists()
        val emptyPosition = action.fetchSemanticsNode().boundsInRoot

        composeRule.runOnIdle { draft.value = "Ready to send" }
        composeRule.waitForIdle()
        val typedPosition = action.fetchSemanticsNode().boundsInRoot

        assertEquals(
            "Typing must activate the same rightmost action slot rather than moving the button",
            emptyPosition,
            typedPosition
        )
        action.assertHeightIsEqualTo(48.dp)
    }

    @Test
    fun busyComposerButtonStopsGenerationEvenWithoutDraftText() {
        var sendCalls = 0
        var stopCalls = 0

        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "",
                    onTextChange = {},
                    onSend = { sendCalls++ },
                    isBusy = true,
                    onStop = { stopCalls++ }
                )
            }
        }

        composeRule.onNodeWithTag("chat_send_stop_button")
            .assertExists()
            .performClick()

        composeRule.runOnIdle {
            assertEquals(0, sendCalls)
            assertEquals(1, stopCalls)
        }
    }


    @Test
    fun emptyDraftKeepsTheFixedSendActionVisibleButDisabled() {
        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "",
                    onTextChange = {},
                    onSend = {},
                    isBusy = false
                )
            }
        }

        composeRule.onNodeWithTag("chat_send_stop_button")
            .assertExists()
            .assertHeightIsEqualTo(48.dp)
            .assertIsNotEnabled()
        composeRule.onNodeWithTag("chat_send_icon", useUnmergedTree = true).assertExists()
    }

    @Test
    fun idleComposerButtonSendsInsteadOfStopping() {
        var sendCalls = 0
        var stopCalls = 0

        composeRule.setContent {
            MaterialTheme {
                ChatInput(
                    text = "hello",
                    onTextChange = {},
                    onSend = { sendCalls++ },
                    isBusy = false,
                    onStop = { stopCalls++ }
                )
            }
        }

        composeRule.onNodeWithTag("chat_send_stop_button")
            .assertExists()
            .performClick()

        composeRule.runOnIdle {
            assertEquals(1, sendCalls)
            assertEquals(0, stopCalls)
        }
    }
}
