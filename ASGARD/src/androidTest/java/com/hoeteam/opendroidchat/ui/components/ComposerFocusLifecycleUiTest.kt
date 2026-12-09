package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.runner.RunWith
import org.junit.Test

@RunWith(AndroidJUnit4::class)
class ComposerFocusLifecycleUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private class TestOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Test
    fun stoppingTheAppClearsComposerFocusWithoutDiscardingDraftOrRestoringFocus() {
        val owner = TestOwner().apply {
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        val draft = mutableStateOf("draft survives backgrounding")
        val focused = mutableStateOf(false)

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme {
                    ClearFocusWhenStopped()
                    BasicTextField(
                        value = draft.value,
                        onValueChange = { draft.value = it },
                        modifier = Modifier
                            .testTag("composer_focus_input")
                            .onFocusChanged { focused.value = it.isFocused }
                    )
                }
            }
        }

        composeRule.onNodeWithTag("composer_focus_input").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { focused.value }

        composeRule.runOnIdle {
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        composeRule.waitForIdle()

        assertFalse("Composer focus should be released on ON_STOP", composeRule.runOnIdle { focused.value })
        assertEquals("draft survives backgrounding", composeRule.runOnIdle { draft.value })

        composeRule.runOnIdle {
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        composeRule.waitForIdle()

        assertFalse("Returning to foreground must not request focus again", composeRule.runOnIdle { focused.value })
        assertEquals("draft survives backgrounding", composeRule.runOnIdle { draft.value })
    }
}
