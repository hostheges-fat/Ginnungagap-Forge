package com.hoeteam.opendroidchat.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.platform.app.InstrumentationRegistry
import com.hoeteam.opendroidchat.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class ChatEmptyWelcomeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun welcomeIsTextOnlyVisibleAndCenteredInTheAvailableChatViewport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val expectedGreeting = context.getString(R.string.chat_empty_greeting)

        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    ChatEmptyWelcome()
                }
            }
        }

        val welcome = composeRule.onNodeWithTag("chat_empty_welcome")
        welcome.assertIsDisplayed()
        welcome.assertTextEquals(expectedGreeting)

        val viewportBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val welcomeBounds = welcome.fetchSemanticsNode().boundsInRoot
        val viewportCenterX = viewportBounds.center.x
        val viewportCenterY = viewportBounds.center.y
        val welcomeCenterX = welcomeBounds.center.x
        val welcomeCenterY = welcomeBounds.center.y
        assertEquals("Welcome text should be horizontally centered", viewportCenterX, welcomeCenterX, 1f)
        assertEquals("Welcome text should be vertically centered", viewportCenterY, welcomeCenterY, 1f)
    }
}
