package com.hoeteam.opendroidchat

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.hoeteam.opendroidchat.ui.components.clearComposerFocusOnStopObserver
import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerFocusLifecycleTest {
    private class TestOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Test
    fun focusIsClearedOnStopButNotWhenTheImeIsMerelyPaused() {
        val owner = TestOwner()
        var clearCount = 0
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        owner.lifecycle.addObserver(clearComposerFocusOnStopObserver { clearCount++ })

        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertEquals(0, clearCount)

        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals(1, clearCount)
    }

    @Test
    fun returningToForegroundDoesNotRequestFocusAgain() {
        val owner = TestOwner()
        var clearCount = 0
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        owner.lifecycle.addObserver(clearComposerFocusOnStopObserver { clearCount++ })

        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        assertEquals(1, clearCount)
    }
}
