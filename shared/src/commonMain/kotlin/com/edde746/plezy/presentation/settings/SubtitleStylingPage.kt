package com.edde746.plezy.presentation.settings

import com.edde746.plezy.data.settings.DeviceSetting
import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.strings.T
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * Settings → Subtitles: how Nova draws subtitles. Text (size, size scale, colour, position, the encoding of text
 * subtitle files that aren't UTF-8), Border and Background.
 */
internal class SubtitleStylingPage(
    settings: DeviceSettingsRepository,
    private val facts: StateFlow<SettingsFacts>,
    parentScope: CoroutineScope,
) : RowPageStore(settings, parentScope, { T.settings.subtitles }) {
    init {
        follow(facts) {}
        start(
            listOf(
                AppSettings.subtitleFontSize, AppSettings.subtitleTextColor, AppSettings.subtitlePosition,
                AppSettings.subtitleBorderSize, AppSettings.subtitleBorderColor,
                AppSettings.subtitleBackgroundOpacity, AppSettings.subtitleBackgroundColor,
                AppSettings.novaSubScale, AppSettings.novaCodepage, AppSettings.subtitleFixedOnScreen,
            ),
        )
    }

    override fun build(rows: Rows): List<SettingsGroup> {
        val text = listOf(
            rows.number(FONT_SIZE, AppSettings.subtitleFontSize, T.subtitlingStyling.fontSize, { it.toString() }, T.subtitlingStyling.fontSize, "", SettingIcon.FONT),
            rows.choice(
                "nova_sub_scale", AppSettings.novaSubScale, "Size scale",
                listOf(70, 85, 100, 115, 130, 150).map { Choice(it, it.toString(), "$it%") }, SettingIcon.FONT,
            ),
            rows.color(TEXT_COLOR, AppSettings.subtitleTextColor, T.subtitlingStyling.textColor, SettingIcon.COLOR),
            rows.number(POSITION, AppSettings.subtitlePosition, T.subtitlingStyling.position, ::positionLabel, T.subtitlingStyling.position, "%", SettingIcon.POSITION),
            rows.toggle(
                FIXED_ON_SCREEN, AppSettings.subtitleFixedOnScreen, "Same size and place for every film",
                "Text, styled (ASS) and picture (PGS) subtitles use your size and position, measured on the screen, whatever the film's shape",
                SettingIcon.POSITION,
            ),
            rows.choice(
                "nova_codepage", AppSettings.novaCodepage, "Text subtitle encoding",
                listOf(0 to "Central European (1250)", 1252 to "Western (1252)", 1251 to "Cyrillic (1251)", 1253 to "Greek (1253)")
                    .map { Choice(it.first, it.first.toString(), it.second) },
                SettingIcon.SUBTITLES, caption = "For subtitle files that aren't UTF-8",
            ),
        )
        val border = listOf(
            rows.number(BORDER_SIZE, AppSettings.subtitleBorderSize, T.subtitlingStyling.borderSize, { it.toString() }, T.subtitlingStyling.borderSize, "", SettingIcon.BORDER),
            rows.color(BORDER_COLOR, AppSettings.subtitleBorderColor, T.subtitlingStyling.borderColor, SettingIcon.COLOR),
        )
        val background = listOf(
            rows.number(
                BACKGROUND_OPACITY, AppSettings.subtitleBackgroundOpacity, T.subtitlingStyling.backgroundOpacity, { "$it%" },
                T.subtitlingStyling.backgroundOpacity, "%", SettingIcon.OPACITY,
            ),
            rows.color(BACKGROUND_COLOR, AppSettings.subtitleBackgroundColor, T.subtitlingStyling.backgroundColor, SettingIcon.COLOR),
        )
        return listOf(
            SettingsGroup("text", T.subtitlingStyling.text, text),
            SettingsGroup("border", T.subtitlingStyling.border, border),
            SettingsGroup("background", T.subtitlingStyling.background, background),
        )
    }

    companion object {
        const val FONT_SIZE = "subtitle_font_size"
        const val TEXT_COLOR = "subtitle_text_color"
        const val POSITION = "subtitle_position"
        const val FIXED_ON_SCREEN = "subtitle_fixed_on_screen"
        const val BORDER_SIZE = "subtitle_border_size"
        const val BORDER_COLOR = "subtitle_border_color"
        const val BACKGROUND_OPACITY = "subtitle_background_opacity"
        const val BACKGROUND_COLOR = "subtitle_background_color"

        /** 0 "Top", 100 "Bottom", else "{n}%". */
        private fun positionLabel(value: Int) = when (value) {
            0 -> T.subtitlingStyling.positionTop
            100 -> T.subtitlingStyling.positionBottom
            else -> "$value%"
        }
    }
}
