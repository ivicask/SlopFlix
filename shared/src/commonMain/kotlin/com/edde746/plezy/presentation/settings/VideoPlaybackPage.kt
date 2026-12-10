package com.edde746.plezy.presentation.settings

import com.edde746.plezy.backend.AudioQualityPreset
import com.edde746.plezy.backend.TranscodeQualityPreset
import com.edde746.plezy.data.settings.DeviceSetting
import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.data.settings.SkipMode
import com.edde746.plezy.model.SpecialsOrdering
import com.edde746.plezy.playback.AudioChannels
import com.edde746.plezy.playback.players.KnownPlayers
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.settings.PlayerSettingScope
import com.edde746.plezy.settings.ScopedPlayerPrefs
import com.edde746.plezy.strings.T
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Settings → Video Playback: Player, Video & Display, Audio, Streaming & Quality, Seek & Timing, Auto-Play & Skip,
 * Behavior, Gestures (phones and tablets), Play start, Memory and Remember Player Changes. Every row drives the Nova
 * engine or the app; subtitles have a page of their own (Settings → Subtitles). Which rows show follows the settings
 * live: display matching shows the switch delay, normalization holds passthrough off.
 */
internal class VideoPlaybackPage(
    settings: DeviceSettingsRepository,
    private val facts: StateFlow<SettingsFacts>,
    parentScope: CoroutineScope,
) : RowPageStore(settings, parentScope, { T.settings.videoPlayback }) {
    init {
        follow(facts) {}
        start(READ)
    }

    override fun build(rows: Rows): List<SettingsGroup> {
        val facts = facts.value
        return listOf(
            SettingsGroup("player", T.settings.player, playerRows(rows, facts)),
            SettingsGroup("video", T.settings.videoAndDisplay, videoRows(rows, facts)),
            SettingsGroup("audio", T.settings.audio, audioRows(rows, facts)),
            SettingsGroup("quality", T.settings.quality, streamingRows(rows) + qualityRows(rows, facts)),
            SettingsGroup("seek", T.settings.seekAndTiming, seekRows(rows)),
            SettingsGroup("auto_play", T.settings.autoPlayAndSkip, autoPlayRows(rows)),
            SettingsGroup("behavior", T.settings.behavior, behaviorRows(rows)),
            SettingsGroup("gestures", T.settings.gestures, if (facts.handheld) gestureRows(rows) else emptyList()),
            SettingsGroup(
                "start", "Play start", startRows(rows),
                footer = "With Match content frame rate on, a play waits for the TV to change mode. A shorter wait starts sooner; if the first moments are black or silent, your TV needs longer.",
            ),
            SettingsGroup("memory", "Memory", memoryRows(rows)),
            SettingsGroup("remember", T.settings.rememberPlayerChanges, rememberRows(rows), footer = T.settings.rememberPlayerChangesDescription),
        )
    }

    private fun ints(vararg pairs: Pair<Int, String>) = pairs.map { Choice(it.first, it.first.toString(), it.second) }

    /** How Nova reads the stream. */
    private fun streamingRows(rows: Rows): List<SettingRow> = listOf(
        rows.choice(
            "nova_stream_buffer", AppSettings.novaStreamBufferMb, "Network buffer",
            ints(0 to "Nova default", 32 to "32 MB", 64 to "64 MB", 128 to "128 MB", 200 to "200 MB"), SettingIcon.WIFI,
            caption = "How much of the stream Nova reads ahead. Applies to the next video",
        ),
        rows.toggle("nova_plain_http", AppSettings.novaPlainHttp, "Plain http on the local network", "Plex's local https links opened as http, which Nova reads faster", SettingIcon.DNS),
    )

    /** Nova's picture options. */
    private fun novaVideoRows(rows: Rows): List<SettingRow> = listOf(
        rows.choice(
            "nova_decoder", AppSettings.novaDecoder, "Video decoder",
            ints(0 to "Automatic (hardware first)", 4 to "MediaCodec only", 1 to "Software"), SettingIcon.MEMORY,
        ),
        rows.choice(
            "nova_dovi", AppSettings.novaDoviMode, "Dolby Vision mode",
            ints(0 to "Automatic", 1 to "Off", 2 to "Forced", 3 to "Mode 3 (as Automatic)"), SettingIcon.HDR,
        ),
        rows.choice(
            "nova_frame_pulse", AppSettings.novaFramePulse, "Frame pulse",
            ints(0 to "Automatic (on for TV devices)", 1 to "Off", 2 to "On", 3 to "On, drawn from the app's own thread"), SettingIcon.TIMER,
            caption = "A dot too small to see is redrawn with every frame, so TV boxes that skip frames under a still screen keep showing each one",
        ),
    )

    /** Nova's sound options, after passthrough and the channel limit. */
    private fun novaAudioRows(rows: Rows): List<SettingRow> = listOf(
        rows.choice(
            "nova_passthrough", AppSettings.novaPassthrough, "Passthrough mode",
            ints(-1 to "Automatic (Nova IEC, with Audio passthrough on)", 0 to "Off: decode to PCM", 1 to "Nova IEC encapsulation", 2 to "System encapsulation", 3 to "Re-encode to AC3"),
            SettingIcon.SURROUND, caption = "How Dolby and DTS reach the receiver or soundbar",
        ),
        rows.choice(
            "nova_extra_codecs", AppSettings.novaExtraCodecs, "Extra codecs to send undecoded",
            ints(0 to "None (trust the TV or receiver)", 262144 to "Atmos flagged as E-AC3 JOC (box re-wraps it as MAT)", 16384 to "Dolby TrueHD", 278528 to "JOC and TrueHD"),
            SettingIcon.SURROUND, caption = "Atmos already reaches the soundbar inside plain E-AC3; these are for receivers that take more",
        ),
        rows.choice(
            "nova_audio_decoder", AppSettings.novaAudioDecoder, "Audio decoder",
            ints(1 to "FFmpeg", 2 to "MediaCodec", 0 to "Automatic"), SettingIcon.GRAPHIC_EQ,
        ),
        rows.choice(
            "nova_audio_interface", AppSettings.novaAudioInterface, "Audio output",
            ints(0 to "Automatic", 1 to "AudioTrack", 2 to "OpenSL ES"), SettingIcon.SPEAKER,
        ),
        rows.choice(
            "nova_max_pcm", AppSettings.novaMaxPcmChannels, "Max PCM channels",
            ints(0 to "From the TV or receiver", 2 to "2 (stereo)", 6 to "6 (5.1)", 8 to "8 (7.1)"), SettingIcon.SPEAKER,
            caption = "For decoded audio; passthrough is unaffected",
        ),
        rows.toggle("nova_downmix", AppSettings.novaDownmix, "Downmix to stereo", "Decoded multichannel audio folded to two channels", SettingIcon.VOICE),
        rows.toggle(
            "nova_dynamic_audio_delay", AppSettings.novaDynamicAudioDelay, "Dynamic audio delay",
            "Nova follows the output's reported latency to keep lips in sync", SettingIcon.TIMER,
        ),
    )

    private fun playerRows(rows: Rows, facts: SettingsFacts): List<SettingRow> = listOfNotNull(
        if (facts.supportsExternalPlayers) {
            rows.page(EXTERNAL_PLAYER, T.externalPlayer.title, null, SettingIcon.OPEN_IN_NEW, SettingsPageId.EXTERNAL_PLAYER, valueLabel = externalPlayerValue(facts))
        } else {
            null
        },
        if (facts.supportsPip) {
            rows.toggle(AUTO_PIP, AppSettings.autoPipOn(value(AppSettings.autoPip), supportsPictureInPicture = true, isMacOs = facts.macos), T.settings.autoPip, T.settings.autoPipDescription, SettingIcon.EXIT_FULLSCREEN) {
                write(AppSettings.autoPip, it)
            }
        } else {
            null
        },
    )

    /** "Off", "System Default", or the selected player's name. */
    private fun externalPlayerValue(facts: SettingsFacts): String {
        val choice = value(AppSettings.selectedExternalPlayer)
        return when {
            !AppSettings.useExternalPlayerOn(value(AppSettings.useExternalPlayer), facts.supportsExternalPlayers) -> T.externalPlayer.off
            choice.id == KnownPlayers.SYSTEM_DEFAULT_ID -> T.externalPlayer.systemDefault
            else -> choice.name
        }
    }

    private fun videoRows(rows: Rows, facts: SettingsFacts): List<SettingRow> {
        val showSwitchDelay = value(AppSettings.matchContentFrameRate) || value(AppSettings.matchContentResolution)
        return listOfNotNull(
            rows.toggle(MATCH_FRAME_RATE, AppSettings.matchContentFrameRate, T.settings.matchContentFrameRate, T.settings.matchContentFrameRateDescription, SettingIcon.DISPLAY),
            if (facts.androidTv) {
                rows.toggle(MATCH_RESOLUTION, AppSettings.matchContentResolution, T.settings.matchContentResolution, T.settings.matchContentResolutionDescription, SettingIcon.HD)
            } else {
                null
            },
            if (showSwitchDelay) {
                rows.number(DISPLAY_SWITCH_DELAY, AppSettings.displaySwitchDelay, T.settings.displaySwitchDelay, ::seconds, T.settings.secondsShort, SettingIcon.SCHEDULE)
            } else {
                null
            },
        ) + novaVideoRows(rows)
    }

    private fun audioRows(rows: Rows, facts: SettingsFacts): List<SettingRow> = listOfNotNull(
        if (facts.supportsAudioPassthrough) passthroughRow(rows, facts) else null,
        rows.choice(
            AUDIO_CHANNELS, T.settings.audioChannelLimit,
            choices(AudioChannels.entries, ::channelsLabel) { channelsDescription(it, facts.supportsAudioPassthrough) }, value(AppSettings.audioChannelLimit),
            SettingIcon.SPEAKER,
        ) { write(AppSettings.audioChannelLimit, it) },
    ) + novaAudioRows(rows)

    /** Passthrough: held off, dimmed and explained while loudness normalization is on. */
    private fun passthroughRow(rows: Rows, facts: SettingsFacts): SettingToggleRow {
        val normalizing = value(AppSettings.audioNormalization)
        val subtitle = when {
            normalizing -> T.settings.audioPassthroughOverriddenByNormalization
            facts.features.passthroughTarget == PassthroughTarget.SYSTEM_SPATIAL -> T.settings.audioPassthroughDescriptionAppleSpatial
            facts.features.passthroughTarget == PassthroughTarget.SYSTEM_DECODER -> T.settings.audioPassthroughDescriptionApple
            else -> T.settings.audioPassthroughDescription
        }
        val on = !normalizing && AppSettings.audioPassthroughOn(value(AppSettings.audioPassthrough), facts.tv)
        return rows.toggle(AUDIO_PASSTHROUGH, on, T.settings.audioPassthrough, subtitle, SettingIcon.SURROUND, enabled = !normalizing) {
            write(AppSettings.audioPassthrough, it)
        }
    }

    /** How a play waits on the display's switch to the video's mode (the diagnostic build's). */
    private fun startRows(rows: Rows): List<SettingRow> = listOf(
        rows.choice(
            "display_settle", AppSettings.displaySettleMs, "Wait after the TV switches mode",
            listOf(0, 300, 500, 1000, 1500, 2000).map { Choice(it, it.toString(), if (it == 2000) "2 s (original)" else if (it >= 1000) "${it / 1000.0} s" else "$it ms") },
            SettingIcon.TIMER, caption = "After the TV reports the new refresh rate, before the picture starts",
        ),
        rows.toggle(
            "open_during_switch", AppSettings.openDuringDisplaySwitch, "Open the video while the TV switches",
            "The stream connects and loads during the switch, not after it", SettingIcon.FAST_FORWARD,
        ),
        rows.choice(
            "keep_video_mode", AppSettings.keepVideoModeSeconds, "Keep the video's refresh rate after playback",
            listOf(0, 10, 30, 60, 120).map { Choice(it, it.toString(), if (it == 0) "Off" else "$it s") },
            SettingIcon.DISPLAY, caption = "Starting another video within this time needs no switch; menus run at the video's rate meanwhile",
        ),
    )

    /** The artwork kept in memory while a video plays. */
    private fun memoryRows(rows: Rows): List<SettingRow> = listOf(
        rows.toggle(
            "free_artwork_on_playback", AppSettings.freeArtworkOnPlayback, "Free artwork memory while playing",
            "Posters kept in memory are dropped when a video starts and load again afterwards", SettingIcon.IMAGE,
        ),
    )

    private fun qualityRows(rows: Rows, facts: SettingsFacts): List<SettingRow> {
        val presets = TranscodeQualityPreset.displayOrder.map { Choice(it, it.name, qualityLabel(it)) }
        return listOfNotNull(
            rows.choice(DEFAULT_QUALITY, AppSettings.defaultQualityPreset, T.settings.defaultQualityTitle, presets, SettingIcon.HD),
            if (facts.handheld) {
                rows.choice(
                    CELLULAR_QUALITY, AppSettings.cellularQualityPreset, T.settings.cellularQualityTitle,
                    listOf(Choice<TranscodeQualityPreset?>(null, SAME_AS_DEFAULT, T.settings.cellularQualitySameAsDefault)) +
                        presets.map { Choice<TranscodeQualityPreset?>(it.value, it.id, it.label) },
                    SettingIcon.CELLULAR,
                )
            } else {
                null
            },
            rows.toggle(DIRECT_PLAY_COVERED, AppSettings.directPlayCoveredQuality, T.settings.directPlayCoveredQuality, T.settings.directPlayCoveredQualityDescription, SettingIcon.PLAY_ARROW),
            rows.choice(
                MUSIC_QUALITY, AppSettings.musicQualityPreset, T.settings.musicQualityTitle,
                choices(AudioQualityPreset.entries, ::musicQualityLabel), SettingIcon.MUSIC,
            ),
        )
    }

    private fun seekRows(rows: Rows): List<SettingRow> = listOf(
        rows.number(SEEK_SMALL, AppSettings.seekTimeSmall, T.settings.smallSkipDuration, ::seconds, T.settings.secondsShort, SettingIcon.REPLAY_10),
        rows.number(SEEK_LARGE, AppSettings.seekTimeLarge, T.settings.largeSkipDuration, ::seconds, T.settings.secondsShort, SettingIcon.REPLAY_30),
        rows.number(REWIND_ON_RESUME, AppSettings.rewindOnResume, T.settings.rewindOnResume, ::seconds, T.settings.secondsShort, SettingIcon.REPLAY),
        rows.number(SLEEP_TIMER, AppSettings.sleepTimerDuration, T.settings.defaultSleepTimer, T.settings::minutesUnit, T.settings.minutesShort, SettingIcon.BEDTIME),
    )

    private fun autoPlayRows(rows: Rows): List<SettingRow> = listOf(
        rows.toggle(AUTO_PLAY_NEXT, AppSettings.autoPlayNextEpisode, T.settings.autoPlayNextEpisode, T.settings.autoPlayNextEpisodeDescription, SettingIcon.PLAYLIST_PLAY),
        rows.toggle(SHUFFLE_FROM_BEGINNING, AppSettings.shuffleStartsFromBeginning, T.settings.shuffleStartsFromBeginning, T.settings.shuffleStartsFromBeginningDescription, SettingIcon.SHUFFLE),
        rows.number(
            PLAY_NEXT_COUNTDOWN, AppSettings.playNextCountdown, T.settings.playNextCountdown,
            { if (it == 0) T.settings.playNextCountdownImmediate else seconds(it) },
            T.settings.secondsShort, SettingIcon.TIMER,
        ),
        rows.choice(
            SKIP_INTRO, AppSettings.skipIntroMode, T.settings.skipIntroMode, choices(SkipMode.entries, ::skipLabel), SettingIcon.FAST_FORWARD,
            caption = introDescription(value(AppSettings.skipIntroMode)),
        ),
        rows.choice(
            SKIP_CREDITS, AppSettings.skipCreditsMode, T.settings.skipCreditsMode, choices(SkipMode.entries, ::skipLabel), SettingIcon.SKIP_NEXT,
            caption = creditsDescription(value(AppSettings.skipCreditsMode)),
        ),
        rows.toggle(FORCE_MARKER_FALLBACK, AppSettings.forceSkipMarkerFallback, T.settings.forceSkipMarkerFallback, T.settings.forceSkipMarkerFallbackDescription, SettingIcon.BOOKMARK),
        rows.number(AUTO_SKIP_DELAY, AppSettings.autoSkipDelay, T.settings.autoSkipDelay, ::seconds, T.settings.secondsShort, SettingIcon.HOURGLASS),
        rows.regex(INTRO_PATTERN, AppSettings.introPattern, T.settings.introPattern, T.settings.introPatternDescription, SettingIcon.TEXT_SELECT_START),
        rows.regex(CREDITS_PATTERN, AppSettings.creditsPattern, T.settings.creditsPattern, T.settings.creditsPatternDescription, SettingIcon.TEXT_SELECT_END),
    )

    private fun behaviorRows(rows: Rows): List<SettingRow> = listOf(
        rows.toggle(
            REMEMBER_TRACKS, AppSettings.rememberTrackSelections, T.settings.rememberTrackSelections,
            "${T.settings.rememberTrackSelectionsDescription} · ${T.settings.rememberTrackSelectionsBackendRule}", SettingIcon.BOOKMARK,
        ),
        rows.toggle(FOLLOW_SERVER_TRACKS, AppSettings.followServerTrackSelections, T.settings.followServerTrackSelections, T.settings.followServerTrackSelectionsDescription, SettingIcon.DNS),
        rows.toggle(RESUME_MUSIC, AppSettings.resumeMusicOnLaunch, T.settings.resumeMusicOnLaunch, T.settings.resumeMusicOnLaunchDescription, SettingIcon.MUSIC),
        rows.toggle(CHAPTER_MARKERS, AppSettings.showChapterMarkersOnTimeline, T.settings.showChapterMarkersOnTimeline, T.settings.showChapterMarkersOnTimelineDescription, SettingIcon.CHAPTERS),
        rows.choice(
            SPECIALS_ORDERING, AppSettings.specialsOrdering, T.settings.specialsOrdering,
            choices(SpecialsOrdering.entries, ::specialsLabel), SettingIcon.ORDER,
        ),
    )

    private fun gestureRows(rows: Rows): List<SettingRow> = listOf(
        rows.toggle(BRIGHTNESS_SWIPE, AppSettings.gestureBrightnessSwipe, T.settings.gestureBrightnessSwipe, T.settings.gestureBrightnessSwipeDescription, SettingIcon.BRIGHTNESS),
        rows.toggle(REMEMBER_BRIGHTNESS, AppSettings.rememberBrightnessLevel, T.settings.rememberBrightnessLevel, T.settings.rememberBrightnessLevelDescription, SettingIcon.RESTORE),
        rows.toggle(VOLUME_SWIPE, AppSettings.gestureVolumeSwipe, T.settings.gestureVolumeSwipe, T.settings.gestureVolumeSwipeDescription, SettingIcon.VOLUME),
        rows.toggle(PINCH_TO_ZOOM, AppSettings.gesturePinchToZoom, T.settings.gesturePinchToZoom, T.settings.gesturePinchToZoomDescription, SettingIcon.ZOOM),
    )

    private fun rememberRows(rows: Rows): List<SettingRow> = listOf(
        scopeRow(rows, PLAYBACK_SPEED_SCOPE, AppSettings.playbackSpeedScope, T.settings.scopePlaybackSpeed, SettingIcon.SPEED),
        scopeRow(rows, BOX_FIT_SCOPE, AppSettings.boxFitScope, T.settings.scopeAspectRatio, SettingIcon.ASPECT),
        scopeRow(rows, ZOOM_SCOPE, AppSettings.videoZoomScope, T.settings.scopeZoom, SettingIcon.CROP_FREE),
        scopeRow(rows, SYNC_SCOPE, AppSettings.syncOffsetScope, T.settings.scopeSyncOffsets, SettingIcon.SYNC_OFFSET),
    )

    /** A remember row; a pick goes through [ScopedPlayerPrefs.setScope], which resets the globals a keyed scope leaves. */
    private fun scopeRow(rows: Rows, id: String, setting: DeviceSetting<PlayerSettingScope>, title: String, icon: SettingIcon) =
        rows.choice(id, title, choices(PlayerSettingScope.entries, ::scopeLabel), value(setting), icon) { picked ->
            scope.launch { guarded("storing ${setting.key}") { ScopedPlayerPrefs.setScope(settings, setting, picked) } }
        }

    companion object {
        const val EXTERNAL_PLAYER = "external_player"
        const val AUTO_PIP = "auto_pip"
        const val MATCH_FRAME_RATE = "match_content_frame_rate"
        const val MATCH_RESOLUTION = "match_content_resolution"
        const val DISPLAY_SWITCH_DELAY = "display_switch_delay"
        const val AUDIO_PASSTHROUGH = "audio_passthrough"
        const val AUDIO_CHANNELS = "audio_channel_limit"
        const val DEFAULT_QUALITY = "default_quality_preset"
        const val CELLULAR_QUALITY = "cellular_quality_preset"
        const val DIRECT_PLAY_COVERED = "direct_play_covered_quality"
        const val MUSIC_QUALITY = "music_quality_preset"
        const val SEEK_SMALL = "seek_time_small"
        const val SEEK_LARGE = "seek_time_large"
        const val REWIND_ON_RESUME = "rewind_on_resume"
        const val SLEEP_TIMER = "sleep_timer_duration"
        const val AUTO_PLAY_NEXT = "auto_play_next_episode"
        const val SHUFFLE_FROM_BEGINNING = "shuffle_starts_from_beginning"
        const val PLAY_NEXT_COUNTDOWN = "play_next_countdown"
        const val SKIP_INTRO = "skip_intro_mode"
        const val SKIP_CREDITS = "skip_credits_mode"
        const val FORCE_MARKER_FALLBACK = "force_skip_marker_fallback"
        const val AUTO_SKIP_DELAY = "auto_skip_delay"
        const val INTRO_PATTERN = "intro_pattern"
        const val CREDITS_PATTERN = "credits_pattern"
        const val REMEMBER_TRACKS = "remember_track_selections"
        const val FOLLOW_SERVER_TRACKS = "follow_server_track_selections"
        const val RESUME_MUSIC = "resume_music_on_launch"
        const val CHAPTER_MARKERS = "show_chapter_markers_on_timeline"
        const val SPECIALS_ORDERING = "specials_ordering"
        const val BRIGHTNESS_SWIPE = "gesture_brightness_swipe"
        const val REMEMBER_BRIGHTNESS = "remember_brightness_level"
        const val VOLUME_SWIPE = "gesture_volume_swipe"
        const val PINCH_TO_ZOOM = "gesture_pinch_to_zoom"
        const val PLAYBACK_SPEED_SCOPE = "playback_speed_scope"
        const val BOX_FIT_SCOPE = "box_fit_scope"
        const val ZOOM_SCOPE = "video_zoom_scope"
        const val SYNC_SCOPE = "sync_offset_scope"

        /** The cellular quality's "Use Default" option: it follows the Default Quality. */
        const val SAME_AS_DEFAULT = "same_as_default"


        private val READ: List<DeviceSetting<*>> = listOf(
            AppSettings.displaySettleMs, AppSettings.openDuringDisplaySwitch, AppSettings.keepVideoModeSeconds, AppSettings.freeArtworkOnPlayback,
            AppSettings.useExternalPlayer, AppSettings.selectedExternalPlayer, AppSettings.autoPip,
            AppSettings.matchContentFrameRate, AppSettings.matchContentResolution, AppSettings.displaySwitchDelay,
            AppSettings.audioPassthrough, AppSettings.audioNormalization, AppSettings.audioChannelLimit,
            AppSettings.defaultQualityPreset, AppSettings.cellularQualityPreset, AppSettings.directPlayCoveredQuality,
            AppSettings.musicQualityPreset, AppSettings.seekTimeSmall, AppSettings.seekTimeLarge,
            AppSettings.rewindOnResume, AppSettings.sleepTimerDuration, AppSettings.autoPlayNextEpisode, AppSettings.shuffleStartsFromBeginning,
            AppSettings.playNextCountdown, AppSettings.skipIntroMode, AppSettings.skipCreditsMode, AppSettings.forceSkipMarkerFallback,
            AppSettings.autoSkipDelay, AppSettings.introPattern, AppSettings.creditsPattern, AppSettings.rememberTrackSelections,
            AppSettings.followServerTrackSelections, AppSettings.resumeMusicOnLaunch, AppSettings.showChapterMarkersOnTimeline,
            AppSettings.specialsOrdering, AppSettings.gestureBrightnessSwipe, AppSettings.rememberBrightnessLevel, AppSettings.gestureVolumeSwipe,
            AppSettings.gesturePinchToZoom, AppSettings.playbackSpeedScope, AppSettings.boxFitScope,
            AppSettings.videoZoomScope, AppSettings.syncOffsetScope,
        ) + AppSettings.novaOptions.values

        private fun seconds(value: Int) = T.settings.secondsUnit(value)

        private fun channelsLabel(channels: AudioChannels) = when (channels) {
            AudioChannels.ORIGINAL -> T.settings.audioChannelLimitOriginal
            AudioChannels.SURROUND_51 -> T.settings.audioChannelLimitSurround51
            AudioChannels.STEREO -> T.settings.audioChannelLimitStereo
        }

        /** Stereo's says it turns passthrough off only where the device has passthrough. */
        private fun channelsDescription(channels: AudioChannels, passthrough: Boolean) = when (channels) {
            AudioChannels.ORIGINAL -> T.settings.audioChannelLimitOriginalDescription
            AudioChannels.SURROUND_51 -> T.settings.audioChannelLimitSurround51Description
            AudioChannels.STEREO -> if (passthrough) T.settings.audioChannelLimitStereoDescription else null
        }

        private fun skipLabel(mode: SkipMode) = when (mode) {
            SkipMode.OFF -> T.settings.skipMarkerModeOff
            SkipMode.BUTTON -> T.settings.skipMarkerModeButton
            SkipMode.AUTO -> T.settings.skipMarkerModeAuto
        }

        private fun introDescription(mode: SkipMode) = when (mode) {
            SkipMode.OFF -> T.settings.skipIntroModeOffDescription
            SkipMode.BUTTON -> T.settings.skipIntroModeButtonDescription
            SkipMode.AUTO -> T.settings.skipIntroModeAutoDescription
        }

        private fun creditsDescription(mode: SkipMode) = when (mode) {
            SkipMode.OFF -> T.settings.skipCreditsModeOffDescription
            SkipMode.BUTTON -> T.settings.skipCreditsModeButtonDescription
            SkipMode.AUTO -> T.settings.skipCreditsModeAutoDescription
        }

        private fun specialsLabel(ordering: SpecialsOrdering) = when (ordering) {
            SpecialsOrdering.RESPECT_SERVER -> T.settings.specialsOrderingServer
            SpecialsOrdering.AIR_DATE -> T.settings.specialsOrderingAirDate
            SpecialsOrdering.SPECIALS_LAST -> T.settings.specialsOrderingLast
        }
    }
}
