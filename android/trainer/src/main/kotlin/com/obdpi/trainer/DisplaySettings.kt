package com.obdpi.trainer

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** [nightMode] picks between res/values (light) and res/values-night (dark). */
internal enum class ScreenTheme(val nightMode: Int) {
    DARK(Configuration.UI_MODE_NIGHT_YES),
    LIGHT(Configuration.UI_MODE_NIGHT_NO),
}

/** To add a language: add it here, translate strings.xml into res/values-xx and add its button to settings. */
internal enum class Language(val tag: String) {
    VIETNAMESE("vi-VN"),
    ENGLISH("en-US"),
}

/** What was chosen in settings, whatever the device itself is set to. The first of each is the default. */
internal data class DisplaySettings(
    val theme: ScreenTheme = ScreenTheme.entries.first(),
    val language: Language = Language.entries.first(),
    val sound: Boolean = true,
) {
    /** Only the theme and language. Everything else, such as the screen size, keeps coming from the device. */
    fun configuration() = Configuration().apply {
        fontScale = 0f // Android 8 presets 1, which would undo the device's text size.
        uiMode = theme.nightMode
        setLocale(Locale.forLanguageTag(language.tag))
    }
}

internal var Context.displaySettings: DisplaySettings
    get() = getSharedPreferences("display", Context.MODE_PRIVATE).let { saved ->
        val default = DisplaySettings()
        DisplaySettings(
            ScreenTheme.entries.find { it.name == saved.getString("theme", null) } ?: default.theme,
            Language.entries.find { it.name == saved.getString("language", null) } ?: default.language,
            saved.getBoolean("sound", default.sound),
        )
    }
    set(value) = getSharedPreferences("display", Context.MODE_PRIVATE).edit()
        .putString("theme", value.theme.name).putString("language", value.language.name)
        .putBoolean("sound", value.sound).apply()

/** For text shown from outside a screen. */
internal fun Context.withDisplaySettings(): Context = createConfigurationContext(displaySettings.configuration())

/** The language on screen, which also decides how numbers and dates are written. */
internal val Context.locale: Locale get() = resources.configuration.locales[0]

/** Every screen extends this, so it opens in the chosen theme and language and follows a later change. */
abstract class TrainerActivity : Activity() {
    private lateinit var shown: DisplaySettings

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        shown = base.displaySettings
        applyOverrideConfiguration(shown.configuration())
    }

    override fun onStart() {
        super.onStart()
        // Settings changed while this screen was waiting underneath.
        if (shown != displaySettings) recreate()
    }
}
