package org.openintercom.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openintercom.app.R

data class UiTheme(
    val key: String,
    val label: String,
    val backgroundColorRes: Int,
    val surfaceColorRes: Int,
    val cardColorRes: Int,
    val elevatedColorRes: Int,
    val borderColorRes: Int,
    val accentPrimaryRes: Int,
    val accentLightRes: Int,
    val accentSubtleRes: Int,
    val accentBorderRes: Int,
    val textPrimaryRes: Int,
    val textSecondaryRes: Int,
    val textTertiaryRes: Int,
)

class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("open_intercom_prefs", Context.MODE_PRIVATE)

    private val _themeFlow = MutableStateFlow(themeKey)
    val themeFlow: StateFlow<String> = _themeFlow.asStateFlow()

    private val _vadFlow = MutableStateFlow(isVadEnabled)
    val vadFlow: StateFlow<Boolean> = _vadFlow.asStateFlow()

    private val _volumeKeyPttFlow = MutableStateFlow(isVolumeKeyMuteEnabled)
    val volumeKeyPttFlow: StateFlow<Boolean> = _volumeKeyPttFlow.asStateFlow()

    private val _windPresetFlow = MutableStateFlow(windPreset)
    val windPresetFlow: StateFlow<Int> = _windPresetFlow.asStateFlow()

    private val _autoUpdateFlow = MutableStateFlow(isAutoUpdateEnabled)
    val autoUpdateFlow: StateFlow<Boolean> = _autoUpdateFlow.asStateFlow()

    var callsign: String
        get() = prefs.getString(KEY_CALLSIGN, null) ?: "Rider-${(100..999).random()}".also {
            prefs.edit().putString(KEY_CALLSIGN, it).apply()
        }
        set(value) = prefs.edit().putString(KEY_CALLSIGN, value.trim().ifEmpty { "Rider" }).apply()

    var roomPin: String
        get() = prefs.getString(KEY_ROOM_PIN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ROOM_PIN, value.trim()).apply()

    var themeKey: String
        get() = prefs.getString(KEY_THEME, THEME_STEALTH) ?: THEME_STEALTH
        set(value) {
            prefs.edit().putString(KEY_THEME, value).apply()
            _themeFlow.value = value
        }

    var isVadEnabled: Boolean
        get() = prefs.getBoolean(KEY_VAD_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VAD_ENABLED, value).apply()
            _vadFlow.value = value
        }

    var isVolumeKeyMuteEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOLUME_MUTE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VOLUME_MUTE, value).apply()
            _volumeKeyPttFlow.value = value
        }

    var windPreset: Int
        get() = prefs.getInt(KEY_WIND_PRESET, 1) // 0=Calm, 1=City, 2=Highway
        set(value) {
            prefs.edit().putInt(KEY_WIND_PRESET, value).apply()
            _windPresetFlow.value = value
        }

    var isAutoUpdateEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_UPDATE, value).apply()
            _autoUpdateFlow.value = value
        }

    companion object {
        private const val KEY_CALLSIGN = "callsign"
        private const val KEY_ROOM_PIN = "room_pin"
        private const val KEY_THEME = "app_theme"
        private const val KEY_VAD_ENABLED = "vad_enabled"
        private const val KEY_VOLUME_MUTE = "volume_key_mute"
        private const val KEY_WIND_PRESET = "wind_preset"
        private const val KEY_AUTO_UPDATE = "auto_update"

        const val THEME_WINE_RED = "wine_red"
        const val THEME_AMOLED = "amoled"
        const val THEME_STEALTH = "stealth"
        const val THEME_AMBER = "amber"
        const val THEME_MINT = "mint"
        const val THEME_BLUE = "blue"

        fun resolveTheme(key: String): UiTheme = when (key) {
            THEME_AMOLED -> UiTheme(
                key = THEME_AMOLED,
                label = "AMOLED",
                backgroundColorRes = R.color.amoled_background,
                surfaceColorRes = R.color.amoled_surface,
                cardColorRes = R.color.amoled_card,
                elevatedColorRes = R.color.amoled_surface,
                borderColorRes = R.color.amoled_border,
                accentPrimaryRes = R.color.amoled_primary,
                accentLightRes = R.color.amoled_accent,
                accentSubtleRes = R.color.amoled_subtle,
                accentBorderRes = R.color.amoled_btn_border,
                textPrimaryRes = R.color.amoled_accent,
                textSecondaryRes = R.color.text_secondary,
                textTertiaryRes = R.color.text_tertiary,
            )
            THEME_WINE_RED -> darkTheme(
                key = THEME_WINE_RED,
                label = "Wine Red",
                primary = R.color.wine_red,
                light = R.color.wine_red_light,
                subtle = R.color.wine_red_subtle,
                border = R.color.wine_red_border,
            )
            THEME_AMBER -> darkTheme(
                key = THEME_AMBER,
                label = "Amber",
                primary = R.color.amber_primary,
                light = R.color.amber_accent,
                subtle = R.color.amber_subtle,
                border = R.color.amber_border,
            )
            THEME_MINT -> darkTheme(
                key = THEME_MINT,
                label = "Mint",
                primary = R.color.mint_primary,
                light = R.color.mint_accent,
                subtle = R.color.mint_subtle,
                border = R.color.mint_border,
            )
            THEME_BLUE -> darkTheme(
                key = THEME_BLUE,
                label = "Blue",
                primary = R.color.blue_primary,
                light = R.color.blue_accent,
                subtle = R.color.blue_subtle,
                border = R.color.blue_border,
            )
            else -> darkTheme(
                key = THEME_STEALTH,
                label = "Stealth",
                primary = R.color.stealth_primary,
                light = R.color.stealth_accent,
                subtle = R.color.stealth_subtle,
                border = R.color.stealth_border,
            )
        }

        private fun darkTheme(
            key: String,
            label: String,
            primary: Int,
            light: Int,
            subtle: Int,
            border: Int,
        ) = UiTheme(
            key = key,
            label = label,
            backgroundColorRes = R.color.amoled_background,
            surfaceColorRes = R.color.dark_surface,
            cardColorRes = R.color.amoled_card,
            elevatedColorRes = R.color.dark_elevated,
            borderColorRes = R.color.dark_border,
            accentPrimaryRes = primary,
            accentLightRes = light,
            accentSubtleRes = subtle,
            accentBorderRes = border,
            textPrimaryRes = R.color.dark_text_primary,
            textSecondaryRes = R.color.text_secondary,
            textTertiaryRes = R.color.text_tertiary,
        )
    }
}
