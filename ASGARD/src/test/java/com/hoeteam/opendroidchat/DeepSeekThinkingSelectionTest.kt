package com.hoeteam.opendroidchat

import com.hoeteam.opendroidchat.data.DeepSeekThinkingSelection
import com.hoeteam.opendroidchat.data.toggleDeepSeekThinkingSelection
import com.hoeteam.opendroidchat.data.normalizeDeepSeekThinkingEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DeepSeekThinkingSelectionTest {
    @Test
    fun aNewDeepSeekConversationStartsWithNoSelectedEffort() {
        assertEquals(DeepSeekThinkingSelection(), DeepSeekThinkingSelection(false, null))
    }

    @Test
    fun selectingEachUiLevelEnablesItsExactApiValue() {
        listOf("low", "high", "max").forEach { apiEffort ->
            assertEquals(
                DeepSeekThinkingSelection(enabled = true, effort = apiEffort),
                toggleDeepSeekThinkingSelection(DeepSeekThinkingSelection(), apiEffort)
            )
        }
    }

    @Test
    fun tappingTheSelectedLevelAgainDisablesThinkingButKeepsTheEffort() {
        assertEquals(
            DeepSeekThinkingSelection(enabled = false, effort = "high"),
            toggleDeepSeekThinkingSelection(
                DeepSeekThinkingSelection(enabled = true, effort = "high"),
                "high"
            )
        )
    }

    @Test
    fun selectingAnotherLevelSwitchesDirectlyWithoutAnOffIntermediateState() {
        assertEquals(
            DeepSeekThinkingSelection(enabled = true, effort = "max"),
            toggleDeepSeekThinkingSelection(
                DeepSeekThinkingSelection(enabled = true, effort = "low"),
                "max"
            )
        )
    }

    @Test
    fun unsupportedApiValuesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            toggleDeepSeekThinkingSelection(DeepSeekThinkingSelection(), "medium")
        }
    }
    @Test
    fun legacyDeepSeekMediumAliasUsesTheCanonicalHighEffort() {
        assertEquals("high", normalizeDeepSeekThinkingEffort("medium"))
        assertEquals("high", normalizeDeepSeekThinkingEffort("HIGH"))
        assertEquals("low", normalizeDeepSeekThinkingEffort("low"))
        assertEquals("max", normalizeDeepSeekThinkingEffort("max"))
        assertEquals(null, normalizeDeepSeekThinkingEffort("xhigh"))
    }

}
