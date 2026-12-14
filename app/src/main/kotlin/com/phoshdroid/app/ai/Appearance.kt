package com.phoshdroid.app.ai

import android.content.Context

/**
 * The panel's appearance choice. `system` follows the phone; the two explicit choices override it.
 *
 * Paper used to be pinned for the panel because the chat page it hosts rendered paper: following
 * the system produced a dark masthead over a paper page. Now that the chat page resolves its own
 * palette from the same signal, the panel can follow the system without the two disagreeing.
 */
enum class Appearance(val stored: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        /** A missing or unknown stored value is the system choice, never an explicit one. */
        fun parse(stored: String?): Appearance = entries.firstOrNull { it.stored == stored } ?: SYSTEM
    }
}

/** Whether the panel paints its night palette. Only `system` consults the phone. */
fun resolveNight(choice: Appearance, systemNight: Boolean): Boolean =
    when (choice) {
        Appearance.SYSTEM -> systemNight
        Appearance.LIGHT -> false
        Appearance.DARK -> true
    }

/** The one place the appearance choice is stored, so the panel and any future surface agree. */
object AppearancePreferences {
    private const val FILE = "omdroid-agent-appearance"
    private const val KEY = "appearance"

    fun read(context: Context): Appearance =
        Appearance.parse(
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, Appearance.DARK.stored),
        )

    fun write(context: Context, choice: Appearance) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, choice.stored).apply()
    }
}
