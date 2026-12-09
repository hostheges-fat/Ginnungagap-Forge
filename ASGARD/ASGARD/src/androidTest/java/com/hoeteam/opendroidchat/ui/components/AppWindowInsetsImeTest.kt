package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.core.view.WindowCompat
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class AppWindowInsetsImeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun composerMovesAboveImeWhenRootInsetsAreApplied() {
        var imeBottomPx = 0
        var requestShowKeyboard: (() -> Unit)? = null
        composeRule.runOnUiThread {
            composeRule.activity.window.apply {
                WindowCompat.setDecorFitsSystemWindows(this, false)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }

        composeRule.setContent {
            val density = LocalDensity.current
            val keyboardController = LocalSoftwareKeyboardController.current
            val currentImeBottom = WindowInsets.ime.getBottom(density)
            SideEffect {
                imeBottomPx = currentImeBottom
                requestShowKeyboard = { keyboardController?.show() }
            }

            MaterialTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("window_root")
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .appWindowInsets()
                    ) {
                        Column(
                            modifier = Modifier
                                .align(androidx.compose.ui.Alignment.BottomCenter)
                                .fillMaxWidth()
                        ) {
                            ChatInput(
                                text = "",
                                onTextChange = {},
                                onSend = {},
                                isBusy = false
                            )
                        }
                    }
                }
            }
        }

        composeRule.onNodeWithTag("chat_input_text_field")
            .performTouchInput { click(center) }
        composeRule.onNodeWithTag("chat_input_text_field").assertIsFocused()
        composeRule.runOnIdle { requestShowKeyboard?.invoke() }
        composeRule.waitUntil(timeoutMillis = 10_000) { imeBottomPx > 0 }

        val rootBottom = composeRule.onNodeWithTag("window_root")
            .fetchSemanticsNode().boundsInRoot.bottom
        val composerBottom = composeRule.onNodeWithTag("chat_send_stop_button")
            .fetchSemanticsNode().boundsInRoot.bottom
        val imeBottomDp = with(composeRule.density) { imeBottomPx.toDp().value }

        // The send/stop control must sit above the IME, not behind its surface.
        assertTrue(
            "Composer should be lifted above IME: root=$rootBottom, composer=$composerBottom, ime=$imeBottomDp",
            composerBottom <= rootBottom - imeBottomDp + 8f
        )
    }
}
