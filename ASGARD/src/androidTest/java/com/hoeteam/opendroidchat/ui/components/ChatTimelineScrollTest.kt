package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.hoeteam.opendroidchat.data.Message
import com.hoeteam.opendroidchat.data.Sender
import com.hoeteam.opendroidchat.data.StreamingTextBuffer
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ChatTimelineScrollTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleMessages(count: Int = 36): List<Message> =
        (0 until count).map { index ->
            Message(
                id = index + 1L,
                text = "Message ${index + 1}\nSecond line\nThird line",
                sender = if (index % 2 == 0) Sender.USER else Sender.LLM
            )
        }

    private fun topOf(tag: String): Float =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun visibleHistoricalAnchorDoesNotMoveWhenTheNewestMessageGrows() {
        lateinit var listState: LazyListState
        lateinit var scrollTo: (Int) -> Unit
        lateinit var appendToNewest: (String) -> Unit

        composeRule.setContent {
            MaterialTheme {
                val messages = remember { mutableStateOf(sampleMessages()) }
                val state = rememberLazyListState()
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                listState = state
                scrollTo = { index -> scope.launch { state.scrollToItem(index) } }
                appendToNewest = { extra ->
                    val newest = messages.value.last()
                    messages.value = messages.value.dropLast(1) + newest.copy(text = newest.text + extra)
                }

                ChatTimeline(
                    messages = messages.value,
                    state = state,
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize().testTag("chat_timeline")
                ) { _, message ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("message_${message.id}")
                            .padding(10.dp)
                    ) {
                        Text(
                            text = message.text,
                            modifier = Modifier.testTag("message_text_${message.id}")
                        )
                    }
                }
            }
        }

        composeRule.runOnIdle { scrollTo(8) }
        composeRule.waitForIdle()
        val before = topOf("message_text_9")

        composeRule.runOnIdle {
            appendToNewest(
                buildString {
                    repeat(80) { append("\nStreaming line $it: additional response text.") }
                }
            )
        }
        composeRule.waitForIdle()

        val after = topOf("message_text_9")
        assertEquals("Later stream growth must not push an already visible history anchor", before, after, 0.5f)
        assertEquals(8, composeRule.runOnIdle { listState.firstVisibleItemIndex })
    }

    @Test
    fun aRealUserSwipeOwnsTheTimelineWhileTheNewestMessageGrows() {
        lateinit var listState: LazyListState
        lateinit var appendToNewest: (String) -> Unit

        composeRule.setContent {
            MaterialTheme {
                val messages = remember { mutableStateOf(sampleMessages(48)) }
                val state = rememberLazyListState()
                listState = state
                appendToNewest = { extra ->
                    val newest = messages.value.last()
                    messages.value = messages.value.dropLast(1) + newest.copy(text = newest.text + extra)
                }

                androidx.compose.runtime.LaunchedEffect(Unit) {
                    state.scrollToItem(messages.value.lastIndex)
                }

                ChatTimeline(
                    messages = messages.value,
                    state = state,
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize().testTag("chat_timeline")
                ) { _, message ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("message_${message.id}")
                            .padding(10.dp)
                    ) {
                        Text(
                            text = message.text,
                            modifier = Modifier.testTag("message_text_${message.id}")
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val firstVisibleAtLatest = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        val offsetAtLatest = composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }

        // A downward finger movement reads older content in a chronological list.
        composeRule.onNodeWithTag("chat_timeline").performTouchInput {
            swipeDown(durationMillis = 420)
        }
        composeRule.waitForIdle()

        val firstVisibleAfterSwipe = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        val offsetAfterSwipe = composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }
        assertTrue(
            "The actual swipe must move the reader toward older messages",
            firstVisibleAfterSwipe < firstVisibleAtLatest ||
                (firstVisibleAfterSwipe == firstVisibleAtLatest && offsetAfterSwipe < offsetAtLatest)
        )

        composeRule.runOnIdle {
            appendToNewest(
                buildString {
                    repeat(60) { append("\nNew streamed paragraph $it.") }
                }
            )
        }
        composeRule.waitForIdle()

        assertEquals(
            "Later stream growth must not pull the viewport away from the user's position",
            firstVisibleAfterSwipe,
            composeRule.runOnIdle { listState.firstVisibleItemIndex }
        )
        assertEquals(
            "Later stream growth must not alter the user's list offset",
            offsetAfterSwipe,
            composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }
        )
        assertTrue("The user must retain access to newer content", composeRule.runOnIdle { listState.canScrollForward })
    }

    @Test
    fun thinkingContentUsesTheParentTimelineInsteadOfAnInnerScrollViewport() {
        lateinit var listState: LazyListState
        val thought = buildString {
            repeat(120) { index ->
                append("Thought marker $index contains enough words to occupy another readable line.\n\n")
            }
        }

        composeRule.setContent {
            MaterialTheme {
                val state = rememberLazyListState()
                listState = state
                val message = Message(
                    id = 100L,
                    text = "",
                    sender = Sender.LLM,
                    reasoningText = thought,
                    isThinkingStreaming = true
                )
                ChatTimeline(
                    messages = listOf(message),
                    state = state,
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) { _, item ->
                    MessageBubble(
                        message = item,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        composeRule.waitForIdle()

        assertTrue(
            "Long thinking output must extend the conversation's own scroll range",
            composeRule.runOnIdle { listState.canScrollForward }
        )
        composeRule.onNodeWithText("Thought marker 119", substring = true).assertExists()
    }
    @Test
    fun streamingDoesNotFollowEvenWhenTheReaderWasAlreadyAtLatest() {
        lateinit var listState: LazyListState
        lateinit var growLatest: (String) -> Unit
        lateinit var positionAtLatest: () -> Unit

        composeRule.setContent {
            MaterialTheme {
                val messages = remember { mutableStateOf(sampleMessages(24)) }
                val state = rememberLazyListState()
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                listState = state
                positionAtLatest = { scope.launch { state.scrollToItem(messages.value.lastIndex) } }
                growLatest = { extra ->
                    val newest = messages.value.last()
                    messages.value = messages.value.dropLast(1) + newest.copy(text = newest.text + extra)
                }
                ChatTimeline(
                    messages = messages.value,
                    state = state,
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize().testTag("chat_timeline")
                ) { _, message ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("message_${message.id}")
                            .padding(10.dp)
                    ) {
                        Text(message.text, modifier = Modifier.testTag("message_text_${message.id}"))
                    }
                }
            }
        }
        composeRule.runOnIdle { positionAtLatest() }
        composeRule.waitForIdle()
        assertFalse(
            "The precondition must really be the end of the conversation",
            composeRule.runOnIdle { listState.canScrollForward }
        )
        val beforeTop = topOf("message_text_24")
        val firstVisibleIndexBefore = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        val beforeOffset = composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }

        composeRule.runOnIdle {
            growLatest(buildString { repeat(90) { append("\nNew token batch $it.") } })
        }
        composeRule.waitForIdle()

        assertEquals(beforeTop, topOf("message_text_24"), 0.5f)
        assertEquals(firstVisibleIndexBefore, composeRule.runOnIdle { listState.firstVisibleItemIndex })
        assertEquals(beforeOffset, composeRule.runOnIdle { listState.firstVisibleItemScrollOffset })
        assertTrue(
            "Streaming growth must create a newer scroll range without moving the viewport",
            composeRule.runOnIdle { listState.canScrollForward }
        )
    }

    @Test
    fun historicalConversationRestoreSnapsToTheEndWithoutAnimation() {
        lateinit var listState: LazyListState
        lateinit var goToEnd: () -> Unit
        var navigationCompleted = false
        val messages = sampleMessages(240).toMutableList().also { list ->
            val last = list.last()
            list[list.lastIndex] = last.copy(
                text = buildString {
                    repeat(220) { append("Long final response line $it with enough words to wrap.\n") }
                }
            )
        }

        // With the test clock paused, a direct history restore completes synchronously.
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                val state = rememberLazyListState()
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                listState = state
                goToEnd = {
                    scope.launch {
                        state.scrollToTimelineEnd(messages.lastIndex)
                        navigationCompleted = true
                    }
                }
                ChatTimeline(
                    messages = messages,
                    state = state,
                    contentPadding = PaddingValues(top = 12.dp, bottom = 144.dp),
                    modifier = Modifier.fillMaxSize()
                ) { _, message ->
                    Text(message.text, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { goToEnd() }
        composeRule.waitUntil(timeoutMillis = 2_000) { navigationCompleted }

        assertFalse(
            "Direct end navigation must not leave a scroll animation running",
            composeRule.runOnIdle { listState.isScrollInProgress }
        )
        assertFalse(
            "A single direct target offset must clamp to the actual end of a long final message",
            composeRule.runOnIdle { listState.canScrollForward }
        )
    }


    @Test
    fun explicitReturnToLatestAnimatesAcrossALongTimelineAndStopsAtTheTrueEnd() {
        lateinit var listState: LazyListState
        lateinit var goToEnd: () -> Unit
        var navigationCompleted = false
        val messages = sampleMessages(240).toMutableList().also { list ->
            val last = list.last()
            list[list.lastIndex] = last.copy(
                text = buildString {
                    repeat(220) { append("Long final response line $it with enough words to wrap.\n") }
                }
            )
        }

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                val state = rememberLazyListState()
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                listState = state
                goToEnd = {
                    scope.launch {
                        state.animateToTimelineEnd(messages.lastIndex)
                        navigationCompleted = true
                    }
                }
                ChatTimeline(
                    messages = messages,
                    state = state,
                    contentPadding = PaddingValues(top = 12.dp, bottom = 144.dp),
                    modifier = Modifier.fillMaxSize()
                ) { _, message ->
                    Text(message.text, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        composeRule.waitForIdle()
        val initialIndex = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        composeRule.runOnIdle { goToEnd() }

        composeRule.waitUntil(timeoutMillis = 2_000) {
            composeRule.runOnIdle { listState.isScrollInProgress }
        }
        assertFalse(
            "Explicit return-to-latest must animate instead of snapping",
            composeRule.runOnIdle { navigationCompleted }
        )

        composeRule.mainClock.advanceTimeBy(50L)
        val intermediateIndex = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        assertTrue(
            "The first animation frame must advance the viewport without teleporting near the end",
            intermediateIndex >= initialIndex && intermediateIndex < messages.lastIndex - 1
        )

        composeRule.mainClock.advanceTimeBy(12_000L)
        composeRule.waitUntil(timeoutMillis = 2_000) { navigationCompleted }

        assertFalse(
            "The animated return must finish at the actual end of a long final message",
            composeRule.runOnIdle { listState.canScrollForward }
        )
        assertFalse(
            "The list must be idle after the explicit navigation completes",
            composeRule.runOnIdle { listState.isScrollInProgress }
        )
    }

    @Test
    fun contentGrowthDuringARealFlingDoesNotCancelOrReverseTheUsersScroll() {
        composeRule.mainClock.autoAdvance = false
        lateinit var listState: LazyListState
        lateinit var appendToNewest: (String) -> Unit

        composeRule.setContent {
            MaterialTheme {
                val messages = remember { mutableStateOf(sampleMessages(48)) }
                val state = rememberLazyListState()
                listState = state
                appendToNewest = { extra ->
                    val newest = messages.value.last()
                    messages.value = messages.value.dropLast(1) + newest.copy(text = newest.text + extra)
                }
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    state.scrollToItem(messages.value.lastIndex)
                }
                ChatTimeline(
                    messages = messages.value,
                    state = state,
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize().testTag("chat_timeline")
                ) { _, message ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("message_${message.id}")
                            .padding(10.dp)
                    ) {
                        Text(message.text, modifier = Modifier.testTag("message_text_${message.id}"))
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)

        val indexBeforeFling = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        composeRule.onNodeWithTag("chat_timeline").performTouchInput {
            swipeDown(durationMillis = 90)
        }
        composeRule.mainClock.advanceTimeBy(16L)

        assertTrue(
            "The list must still be moving when the new stream content is appended",
            composeRule.runOnIdle { listState.isScrollInProgress }
        )
        val indexDuringFling = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        val offsetDuringFling = composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }

        composeRule.runOnIdle {
            appendToNewest(
                buildString {
                    repeat(80) { append("\nFling-safe streamed line $it.") }
                }
            )
        }
        // Re-enable frame advancement: the user's original fling must finish naturally.
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        val finalIndex = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        val finalOffset = composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }
        assertTrue(
            "The in-progress fling must continue toward older content, not be reset by stream growth",
            finalIndex < indexDuringFling ||
                (finalIndex == indexDuringFling && finalOffset <= offsetDuringFling)
        )
        assertTrue(
            "The fling must leave the reader away from the latest message",
            finalIndex < indexBeforeFling
        )
    }

    @Test
    fun changingTheTimelineViewportHeightDoesNotMoveTheCurrentReaderAnchor() {
        lateinit var listState: LazyListState
        lateinit var setImeLikeInset: (Int) -> Unit
        lateinit var positionAtIndex: () -> Unit

        composeRule.setContent {
            MaterialTheme {
                val insetHeight = remember { mutableStateOf(0.dp) }
                val state = rememberLazyListState()
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                listState = state
                setImeLikeInset = { height -> insetHeight.value = height.dp }
                positionAtIndex = { scope.launch { state.scrollToItem(17) } }

                Column(modifier = Modifier.fillMaxSize().testTag("resize_root")) {
                    ChatTimeline(
                        messages = sampleMessages(36),
                        state = state,
                        contentPadding = PaddingValues(12.dp),
                        modifier = Modifier.weight(1f).fillMaxWidth().testTag("chat_timeline")
                    ) { _, message ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("message_${message.id}")
                                .padding(10.dp)
                        ) {
                            Text(message.text, modifier = Modifier.testTag("message_text_${message.id}"))
                        }
                    }
                    androidx.compose.foundation.layout.Spacer(
                        modifier = Modifier.fillMaxWidth().height(insetHeight.value)
                    )
                }
            }
        }

        composeRule.runOnIdle { positionAtIndex() }
        composeRule.waitForIdle()
        val beforeIndex = composeRule.runOnIdle { listState.firstVisibleItemIndex }
        val beforeOffset = composeRule.runOnIdle { listState.firstVisibleItemScrollOffset }
        val beforeTop = topOf("message_text_18")

        // Simulates the available viewport shrinking when the IME appears.
        composeRule.runOnIdle { setImeLikeInset(240) }
        composeRule.waitForIdle()

        assertEquals(beforeIndex, composeRule.runOnIdle { listState.firstVisibleItemIndex })
        assertEquals(beforeOffset, composeRule.runOnIdle { listState.firstVisibleItemScrollOffset })
        assertEquals(beforeTop, topOf("message_text_18"), 0.5f)
    }


    @Test
    fun productionMessageBubbleKeepsMarkdownAnchorWhenALaterCodeFenceCloses() {
        val initialMarkdown =
            "# Streaming response\n\nThe paragraph rendered before the code block must stay anchored.\n\n"
        val laterChunks = listOf(
            "```kotlin\n",
            "val answer = 42\n",
            "val label = \"ready\"\n",
            "```\n\n",
            "The final paragraph arrives after the code fence."
        )
        lateinit var appendStreamChunk: (String) -> Unit

        composeRule.setContent {
            MaterialTheme {
                val liveBuffer = remember {
                    StreamingTextBuffer().apply { append(initialMarkdown) }
                }
                val messages = remember {
                    mutableStateOf(
                        listOf(
                            Message(
                                id = 900L,
                                text = "Earlier user message",
                                sender = Sender.USER
                            ),
                            Message(
                                id = 901L,
                                text = "",
                                sender = Sender.LLM,
                                isStreaming = true,
                                liveBodyBuffer = liveBuffer,
                                bodyRevision = 1
                            )
                        )
                    )
                }
                appendStreamChunk = { chunk ->
                    liveBuffer.append(chunk)
                    val assistant = messages.value.last()
                    messages.value = messages.value.dropLast(1) +
                        assistant.copy(bodyRevision = assistant.bodyRevision + 1)
                }

                val state = rememberLazyListState()
                ChatTimeline(
                    messages = messages.value,
                    state = state,
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize().testTag("production_chat_timeline")
                ) { _, message ->
                    MessageBubble(
                        message = message,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val marker = "The paragraph rendered before the code block must stay anchored."
        val beforeTop = composeRule.onNodeWithText(marker)
            .fetchSemanticsNode().boundsInRoot.top

        laterChunks.forEach { chunk ->
            composeRule.runOnIdle { appendStreamChunk(chunk) }
            composeRule.waitForIdle()
        }

        val afterTop = composeRule.onNodeWithText(marker)
            .fetchSemanticsNode().boundsInRoot.top
        assertEquals(
            "The production MessageBubble + streaming buffer + Markdown renderer must preserve the earlier paragraph position when a later code fence closes",
            beforeTop,
            afterTop,
            0.5f
        )
        composeRule.onNodeWithText("The final paragraph arrives after the code fence.").assertExists()
    }

}
