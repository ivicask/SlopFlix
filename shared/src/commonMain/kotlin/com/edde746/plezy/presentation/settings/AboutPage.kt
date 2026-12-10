package com.edde746.plezy.presentation.settings

import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.strings.T
import kotlinx.coroutines.CoroutineScope

/**
 * Settings → About: "Version {version}" and the description above the groups ([SettingsPageUiState.header]:
 * the version line, then the description, then where the secrets lie unencrypted when [unprotectedSecrets] names a
 * file), what SlopFlix is built on (Plezy, Nova Video Player, FFmpeg, with links), then Open Source Licenses. Plezy's
 * privacy policy is not linked: it is not SlopFlix's.
 */
internal class AboutPage(
    settings: DeviceSettingsRepository,
    private val version: String,
    private val unprotectedSecrets: String?,
    parentScope: CoroutineScope,
) : RowPageStore(settings, parentScope, { T.about.title }) {
    init {
        start(emptyList())
    }

    override fun header(): String = listOfNotNull(
        T.about.versionLabel(version),
        T.about.appDescription,
        unprotectedSecrets?.let { T.about.secretsInFile(it) },
    ).joinToString("\n")

    override fun build(rows: Rows): List<SettingsGroup> = listOf(
        SettingsGroup(
            "based_on",
            "Built on",
            CREDITS.map { (id, title, caption, url) ->
                rows.link(id, title, caption, SettingIcon.OPEN_IN_NEW, subtitleLines = 3) { emit(SettingsEvent.OpenUrl(url)) }
            },
            footer = "SlopFlix is an independent fork of Plezy. It is not made or endorsed by the Plezy project or Nova Video Player. " +
                "SlopFlix is free software under the GNU General Public License v3.0, like Plezy.",
        ),
        SettingsGroup(
            "licenses",
            null,
            listOf(
                rows.page(LICENSES, T.about.openSourceLicenses, T.about.viewLicensesDescription, SettingIcon.ARTICLE, SettingsPageId.LICENSES),
            ),
        ),
    )

    companion object {
        const val LICENSES = "licenses"

        private data class Credit(val id: String, val title: String, val caption: String, val url: String)

        private val CREDITS = listOf(
            Credit("plezy", "Plezy", "The app SlopFlix is a fork of, by edde746 (GPL-3.0)", "https://github.com/edde746/plezy"),
            Credit("nova", "Nova Video Player", "The video engine (avos) and its subtitle renderer", "https://github.com/nova-video-player/aos-AVP"),
            Credit("ffmpeg", "FFmpeg", "Decoding and demuxing inside the Nova engine", "https://ffmpeg.org"),
            Credit("gpl", "GNU General Public License v3.0", "The licence SlopFlix and Plezy are released under", "https://www.gnu.org/licenses/gpl-3.0.html"),
        )
    }
}
