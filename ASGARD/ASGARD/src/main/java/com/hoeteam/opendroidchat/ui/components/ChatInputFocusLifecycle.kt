package com.hoeteam.opendroidchat.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Clearing focus on ON_STOP prevents BasicTextField from restoring the IME
 * when the app returns. The actual draft remains in ChatViewModel.
 */
internal fun clearComposerFocusOnStopObserver(
    clearFocus: () -> Unit
): LifecycleEventObserver = LifecycleEventObserver { _, event ->
    if (event == Lifecycle.Event.ON_STOP) clearFocus()
}

/** Release stale composer focus when the activity leaves the foreground. */
@Composable
internal fun ClearFocusWhenStopped() {
    val focusManager: FocusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, focusManager) {
        val observer = clearComposerFocusOnStopObserver {
            focusManager.clearFocus(force = true)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}
