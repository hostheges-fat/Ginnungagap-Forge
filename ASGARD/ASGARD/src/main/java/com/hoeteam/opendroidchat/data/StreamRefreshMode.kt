package com.hoeteam.opendroidchat.data

/**
 * Controls the cadence at which buffered text is released to the chat UI.
 * The fastest legacy "every_frame" option targets about 60 updates per second;
 * it is a timer cadence, not synchronization with display VSync.
 */
enum class StreamRefreshMode(val storageKey: String, val throttleMillis: Long) {
    EVERY_FRAME("every_frame", 16L),
    THIRTY_HZ("thirty_hz", 33L),
    FIFTEEN_HZ("fifteen_hz", 67L);

    companion object {
        fun fromStorageKey(value: String?): StreamRefreshMode =
            values().firstOrNull { it.storageKey == value } ?: EVERY_FRAME
    }
}
