package com.edde746.plezy.playback

/**
 * The top of the volume range: 100 is unity gain, the rest up to this amplifies ([PlayerEngine.setVolume]'s range).
 * The player's controls go up to the `max_volume` setting (`PlayerChoices.maxVolume`).
 */
const val VOLUME_MAX = 130.0

/** How often an engine reads [EngineState.stats] while they are wanted ([PlayerEngine.setStatsWanted]). */
const val STATS_INTERVAL_MS = 500L
