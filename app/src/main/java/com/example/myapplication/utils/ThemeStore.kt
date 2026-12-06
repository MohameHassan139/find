package com.example.myapplication.utils

import android.content.Context

/**
 * Single source of truth for the user's appearance preference
 * (light / dark / follow system).
 *
 * Kept independent from [com.example.myapplication.SettingsActivity] so that
 * lower-level infrastructure (notably [LocaleHelper.wrap], which runs in
 * Activity.attachBaseContext) can read it without depending on an Activity.
 */
object ThemeStore {

    private const val PREFS = "theme_prefs"
    private const val KEY = "selected_theme"

    const val LIGHT = "light"
    const val DARK = "dark"
    const val SYSTEM = "system"

    fun save(context: Context, theme: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, theme)
            .apply()
    }

    fun get(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, SYSTEM) ?: SYSTEM
    }
}
