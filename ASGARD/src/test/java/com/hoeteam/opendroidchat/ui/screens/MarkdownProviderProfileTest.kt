package com.hoeteam.opendroidchat.ui.screens

import com.hoeteam.opendroidchat.data.LlmProvider
import com.hoeteam.opendroidchat.ui.components.MarkdownHeadingSpacingProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownProviderProfileTest {
    @Test
    fun onlyDeepSeekUsesTheDeepSeekHeadingSpacingProfile() {
        assertEquals(
            MarkdownHeadingSpacingProfile.DEEPSEEK,
            markdownHeadingSpacingProfileFor(LlmProvider.DeepSeek)
        )
        listOf(
            LlmProvider.OpenAI,
            LlmProvider.Gemini,
            LlmProvider.Dashscope,
            LlmProvider.Claude,
            LlmProvider.Custom
        ).forEach { provider ->
            assertEquals(
                "Provider $provider should retain the neutral Markdown profile",
                MarkdownHeadingSpacingProfile.DEFAULT,
                markdownHeadingSpacingProfileFor(provider)
            )
        }
    }
}
