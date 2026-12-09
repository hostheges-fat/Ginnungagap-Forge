package com.hoeteam.opendroidchat.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ComposerSummaryControlMotionTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun selectedStateUsesAnIntermediateColorFrameWithoutResizingTheTouchTarget() {
        val selected = mutableStateOf(false)
        var clickCalls = 0
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                ComposerSummaryControl(
                    modifier = Modifier.testTag("composer_summary_control"),
                    icon = Icons.Filled.Memory,
                    text = if (selected.value) "Thinking on" else "Thinking off",
                    selected = selected.value,
                    onClick = {
                        clickCalls += 1
                        selected.value = !selected.value
                    }
                )
            }
        }

        val node = composeRule.onNodeWithTag("composer_summary_control")
        node.assertHeightIsEqualTo(48.dp)
        composeRule.onNodeWithTag("composer_summary_control_surface", useUnmergedTree = true)
            .assertHeightIsEqualTo(36.dp)
        val sampleX = with(composeRule.density) { 10.dp.roundToPx() }
        val sampleY = with(composeRule.density) { 24.dp.roundToPx() }
        fun sampledColor() = node.captureToImage().toPixelMap()[sampleX, sampleY]

        val initialColor = sampledColor()
        node.performClick()
        composeRule.runOnIdle {
            assertEquals(1, clickCalls)
            assertEquals(true, selected.value)
        }

        composeRule.mainClock.advanceTimeBy(80L)
        val intermediateColor = sampledColor()
        composeRule.mainClock.advanceTimeBy(100L)
        val settledColor = sampledColor()

        assertNotEquals("The Chip color must visibly move during the tween", initialColor, intermediateColor)
        assertNotEquals("The intermediate frame must not already be the settled color", intermediateColor, settledColor)
        assertNotEquals("Selected and unselected colors must differ", initialColor, settledColor)
        node.assertHeightIsEqualTo(48.dp)
    }
}
