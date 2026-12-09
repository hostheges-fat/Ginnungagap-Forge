/*
 * Asitdo root window inset policy.
 * Keep IME and navigation-bar handling in one place at the NavHost boundary.
 */
package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.Modifier

/**
 * Applies the app-wide bottom inset policy. Order follows the official Jetchat
 * sample: animated IME inset first, then the remaining navigation-bar inset.
 *
 * Screens should not add their own imePadding/navigationBarsPadding on top.
 */
fun Modifier.appWindowInsets(): Modifier = this.navigationBarsPadding().imePadding()
