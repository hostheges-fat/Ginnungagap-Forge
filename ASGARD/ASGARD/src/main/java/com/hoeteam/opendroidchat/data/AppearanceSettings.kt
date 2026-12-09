package com.hoeteam.opendroidchat.data

enum class ThemeMode(val storageKey: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromStorageKey(value: String?): ThemeMode =
            values().firstOrNull { it.storageKey == value } ?: SYSTEM

        /** A new explicit choice wins; otherwise migrate a previously saved boolean. */
        fun fromPreferences(storageKey: String?, legacyDarkThemeEnabled: Boolean?): ThemeMode =
            when {
                storageKey != null -> fromStorageKey(storageKey)
                legacyDarkThemeEnabled == true -> DARK
                legacyDarkThemeEnabled == false -> LIGHT
                else -> SYSTEM
            }
    }
}

object FontScale {
    const val DEFAULT = 1.0f
    const val MIN = 0.85f
    const val MAX = 1.25f

    fun normalize(value: Float): Float =
        (if (value.isFinite()) value else DEFAULT).coerceIn(MIN, MAX)
}
