package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@OptIn(ExperimentalMaterial3Api::class)
@RunWith(AndroidJUnit4::class)
class ComposerSheetHostTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun modelAndThinkingSheetsOpenCloseAndRespondToSystemBack() {
        val activeSheet = mutableStateOf<ComposerSheet?>(null)

        composeRule.setContent {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            val scope = rememberCoroutineScope()
            MaterialTheme {
                Column {
                    Button(
                        onClick = { activeSheet.value = ComposerSheet.Model },
                        modifier = Modifier.testTag("open_model_sheet")
                    ) { Text("Open model") }
                    Button(
                        onClick = { activeSheet.value = ComposerSheet.Thinking },
                        modifier = Modifier.testTag("open_thinking_sheet")
                    ) { Text("Open thinking") }
                }

                ComposerSheetHost(
                    activeSheet = activeSheet.value,
                    sheetState = sheetState,
                    onDismissRequest = { activeSheet.value = null }
                ) { sheet ->
                    Column {
                        Text(
                            text = if (sheet == ComposerSheet.Model) "Model sheet content" else "Thinking sheet content",
                            modifier = Modifier.testTag(
                                if (sheet == ComposerSheet.Model) "model_sheet_content" else "thinking_sheet_content"
                            )
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    sheetState.hide()
                                    activeSheet.value = null
                                }
                            },
                            modifier = Modifier.testTag("close_composer_sheet")
                        ) { Text("Close sheet") }
                    }
                }
            }
        }

        composeRule.onNodeWithTag("open_model_sheet").performClick()
        // Wait for the user-visible sheet content, not an internal transition flag.
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("model_sheet_content").assertIsDisplayed()
        composeRule.onNodeWithTag("close_composer_sheet").performClick()
        composeRule.waitForIdle()
        assertEquals(null, activeSheet.value)
        composeRule.onNodeWithTag("model_sheet_content").assertDoesNotExist()

        composeRule.onNodeWithTag("open_thinking_sheet").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("thinking_sheet_content").assertIsDisplayed()
        // Inject the Android Back key. Espresso.pressBack() first resolves a focused
        // root window and can time out while a modal sheet temporarily owns focus.
        sendSystemBackKey()
        composeRule.waitUntil(timeoutMillis = 5_000) { activeSheet.value == null }
        composeRule.waitForIdle()
        assertEquals(null, activeSheet.value)
        composeRule.onNodeWithTag("thinking_sheet_content").assertDoesNotExist()
    }
 
    @Suppress("DEPRECATION")
    private fun sendSystemBackKey() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    }
}
