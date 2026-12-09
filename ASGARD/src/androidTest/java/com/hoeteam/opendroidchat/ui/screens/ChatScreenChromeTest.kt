package com.hoeteam.opendroidchat.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.hoeteam.opendroidchat.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class ChatScreenChromeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun returnToLatestUsesCompactChevronAndKeepsFortyEightDpTouchTarget() {
        var clicks = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        composeRule.setContent {
            MaterialTheme {
                ReturnToLatestControl(onClick = { clicks++ })
            }
        }

        val control = composeRule.onNodeWithTag("chat_return_to_latest")
        control.assertHeightIsEqualTo(48.dp)
        control.assertContentDescriptionEquals(context.getString(R.string.chat_return_to_latest))

        composeRule.onNodeWithTag("chat_return_to_latest_surface", useUnmergedTree = true)
            .assertHeightIsEqualTo(36.dp)

        control.performClick()
        composeRule.runOnIdle { assertEquals(1, clicks) }
    }
}
