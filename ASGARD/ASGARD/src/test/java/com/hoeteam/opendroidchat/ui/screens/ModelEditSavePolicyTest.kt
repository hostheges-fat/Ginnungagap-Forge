package com.hoeteam.opendroidchat.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelEditSavePolicyTest {
    @Test
    fun existingModelWithUnavailableKeyCanSaveOtherSettings() {
        assertTrue(isModelEditSaveEnabled("DeepSeek", "", "deepseek-chat", true, true))
    }

    @Test
    fun newModelStillRequiresAnApiKey() {
        assertFalse(isModelEditSaveEnabled("New model", "", "example-model", true, false))
    }

    @Test
    fun readableExistingKeyCannotBeAccidentallyClearedThroughAnEmptyField() {
        assertFalse(isModelEditSaveEnabled("DeepSeek", "", "deepseek-chat", true, false))
    }

    @Test
    fun enteringAReplacementKeyAllowsSaveForUnavailableModel() {
        assertTrue(isModelEditSaveEnabled("DeepSeek", "replacement-key", "deepseek-chat", true, true))
    }

    @Test
    fun nameModelAndSupportedProviderRemainRequired() {
        assertFalse(isModelEditSaveEnabled("", "key", "deepseek-chat", true, false))
        assertFalse(isModelEditSaveEnabled("DeepSeek", "key", "", true, false))
        assertFalse(isModelEditSaveEnabled("DeepSeek", "key", "claude-model", false, false))
    }
}
