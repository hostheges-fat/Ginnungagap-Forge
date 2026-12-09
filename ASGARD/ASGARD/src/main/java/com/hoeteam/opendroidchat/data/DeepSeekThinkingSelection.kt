package com.hoeteam.opendroidchat.data

/** The temporary DeepSeek chat choice. A disabled choice retains its last effort. */
data class DeepSeekThinkingSelection(
    val enabled: Boolean = false,
    val effort: String? = null
)

/**
 * Normalize legacy DeepSeek settings to the three values surfaced by the chat UI.
 * The old "medium" alias is equivalent to DeepSeek's canonical "high" value.
 * Unknown legacy values fall back to the provider default at the call site.
 */
fun normalizeDeepSeekThinkingEffort(value: String?): String? = when (value?.lowercase()) {
    "low" -> "low"
    "medium", "high" -> "high"
    "max" -> "max"
    else -> null
}

/**
 * Map a visible choice to the actual DeepSeek API value. Tapping the active value
 * a second time disables thinking without erasing the selected effort.
 */
fun toggleDeepSeekThinkingSelection(
    current: DeepSeekThinkingSelection,
    tappedEffort: String
): DeepSeekThinkingSelection {
    require(tappedEffort in listOf("low", "high", "max")) {
        "Unsupported DeepSeek reasoning effort: $tappedEffort"
    }
    return if (current.enabled && current.effort == tappedEffort) {
        current.copy(enabled = false)
    } else {
        DeepSeekThinkingSelection(enabled = true, effort = tappedEffort)
    }
}
