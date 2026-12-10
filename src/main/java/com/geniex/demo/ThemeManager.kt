package com.geniex.demo

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/** VS Code 风格的几套配色，索引保存在 prefs，切换后 recreate 生效。 */
object ThemeManager {

    data class Preset(val label: String, val style: Int, val dark: Boolean)

    val presets = listOf(
        Preset("VS Code Dark+", R.style.Theme_GenieX_Dark, true),
        Preset("VS Code Light+", R.style.Theme_GenieX_Light, false),
        Preset("Monokai", R.style.Theme_GenieX_Monokai, true),
        Preset("Solarized Dark", R.style.Theme_GenieX_Solarized, true),
        Preset("GitHub Dark", R.style.Theme_GenieX_GitHub, true),
    )

    private const val PREFS = "geniex_ui"
    private const val KEY = "theme_index"

    fun index(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0)

    fun setIndex(context: Context, index: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, index).apply()
    }

    /** 在 setContentView 之前调用。 */
    fun apply(activity: Activity) {
        val preset = presets.getOrElse(index(activity)) { presets.first() }
        activity.setTheme(preset.style)
        AppCompatDelegate.setDefaultNightMode(
            if (preset.dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }
}
