package com.edde746.plezy.settings

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The diagnostic build's web remote ([AppSettings.webRemoteEnabled]) as Settings shows it: the address a phone's
 * browser opens while the platform's server listens (the Android app sets it), null while it doesn't.
 */
object WebRemoteInfo {
    val url = MutableStateFlow<String?>(null)

    /**
     * The Nova engine's Dolby Vision mode (0 automatic, 1 off, 2 forced), for the player's options: null where the
     * platform has no such engine. [setDoviMode] stores a new one; a playing film reopens where it is in that mode.
     */
    val doviMode = MutableStateFlow<Int?>(null)

    @kotlin.concurrent.Volatile
    var setDoviMode: ((mode: Int) -> Unit)? = null

    /**
     * A TV whose display has a film's rates (a 24 Hz mode) and whose Match content frame rate was never set: the app
     * offers to turn it on, once. The platform sets it; [answerFrameRateOffer] stores the answer either way.
     */
    val frameRateOffer = MutableStateFlow(false)

    @kotlin.concurrent.Volatile
    var answerFrameRateOffer: ((on: Boolean) -> Unit)? = null

    /** The subtitles' font size and position (`sub-pos`) as stored; the platform keeps it current. */
    val subtitleLook = MutableStateFlow(38 to 100)

    /** Stores a new font size and position, each kept in its setting's range; the platform sets it. */
    @kotlin.concurrent.Volatile
    var setSubtitleLook: ((size: Int, position: Int) -> Unit)? = null

    /**
     * Experimental subtitle auto-sync (the player's subtitle menu, the web remote): on or off for this run of the app,
     * and what it last found ("Delay +2.30 s"); the Nova engine follows the switch and writes the note.
     */
    val subtitleAutoSync = MutableStateFlow(false)
    val subtitleAutoSyncStatus = MutableStateFlow("")

    /**
     * Why auto-sync can't work with the subtitle on now ("Pick a subtitle first", or one inside the film's file: it reads
     * external subtitle files only), null when it can; the switch is greyed out meanwhile. The Nova engine keeps it current.
     */
    val subtitleAutoSyncUnsupported = MutableStateFlow<String?>(null)

    /** [AppSettings.shelfCardScale] as the UI follows it live (the platform keeps it current); 100 is the layout's own size. */
    val shelfCardScale = MutableStateFlow(100)

    /** The update the user's update server offers ("build 7: what changed"), null while there is none. */
    val update = MutableStateFlow<String?>(null)

    /** What the updater last said ("Up to date (build 3)", "Downloading: 12 MB of 43 MB"). */
    val updateStatus = MutableStateFlow("")

    /**
     * This build updates itself from the user's own server: the app's own update check (the project's GitHub releases,
     * whose builds this one can't install over) stays out of the way, and Settings' Updates group is this updater's.
     */
    @kotlin.concurrent.Volatile
    var ownUpdates = false

    /** Asks the server and, where it has a newer build, downloads and installs it; the platform sets it. */
    @kotlin.concurrent.Volatile
    var installUpdate: (() -> Unit)? = null
}
