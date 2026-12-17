package com.edde746.plezy

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import com.edde746.plezy.app.AppBootstrap
import com.edde746.plezy.app.BuildFlavor
import com.edde746.plezy.app.DevicePlatform
import com.edde746.plezy.app.RootScreen
import com.edde746.plezy.app.RootSession
import com.edde746.plezy.app.Startup
import com.edde746.plezy.crash.ReleaseChannel
import com.edde746.plezy.crash.StartupMark
import com.edde746.plezy.crash.StartupMarks
import com.edde746.plezy.data.DatabaseFactory
import com.edde746.plezy.downloads.android.AndroidDownloads
import com.edde746.plezy.importer.EarlierReleaseLocations
import com.edde746.plezy.importer.android
import com.edde746.plezy.secrets.AndroidSecretStore
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The product in this process: the shared core ([AppBootstrap.product]) on the device's database and the Android
 * Keystore secret store, and the root over it ([root]): the splash, which names the start's steps ([Startup], begun
 * first), then the app; the first start imports the data Plezy's earlier releases left in this app's directories.
 * Built on the main thread when the first activity needs it and kept for the life of the process, so an activity that
 * comes back (a relaunch after Back, a recreation) shows the app as it was. The running app's theme is kept as the next
 * start's launch colour ([SplashTheme]).
 *
 * @param slowStartMillis a debug launch's slow start (`--dev-slow-start` in the `dev` extra); 0 otherwise.
 */
internal class ProductApp(
    context: Context,
    platform: AndroidPlatform,
    version: String,
    flavor: BuildFlavor,
    network: ProcessNetwork,
    slowStartMillis: Long,
) {
    private val startup = Startup(slowStartMillis).also { StartupMarks.mark(StartupMark.APP_START) }

    /**
     * The shared core: the activity tells it when the app comes to the foreground, the process when the network changes.
     * It sends crash reports to this build's endpoint while they are on; in a debug build a coroutine that throws ends
     * the process.
     */
    val boot = AppBootstrap.product(
        DatabaseFactory(context), AndroidSecretStore(context), flavor, version, startup, development = BuildConfig.DEBUG,
        earlierRelease = EarlierReleaseLocations.android(context), downloadTempDirectory = AndroidDownloads.tempDirectory(context),
        // As a failed start's record names the build: the installed versionCode, an ABI split's own.
        buildLabel = "$version+${PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))}",
    ).also { boot ->
        network.tell(boot)
    }
    val root = RootSession(boot.graph, platform, startup)

    init {
        val appContext = context.applicationContext
        boot.graph.scope.launch {
            root.screen.collectLatest { screen ->
                val app = (screen as? RootScreen.Main)?.app ?: return@collectLatest
                // The next cold start's launch colour, as the theme changes; the window on screen takes it now.
                app.appearance.collect { SplashTheme.save(appContext, it.theme, platform.activity) }
            }
        }
        // Diagnostic build: the Play start settings reach the display switch as they change.
        boot.graph.scope.launch {
            val settings = com.edde746.plezy.settings.AppSettings
            boot.graph.data.deviceSettings.observe(listOf(settings.displaySettleMs, settings.openDuringDisplaySwitch, settings.keepVideoModeSeconds)).collect { values ->
                com.edde746.plezy.playback.output.ModeSwitch.settleMs = (values[0] as Int).toLong()
                com.edde746.plezy.playback.output.ModeSwitch.openDuringSwitch = values[1] as Boolean
                com.edde746.plezy.playback.output.ModeSwitch.keepModeMs = (values[2] as Int) * 1_000L
            }
        }
        // SlopFlix: the new-item check runs while any library notifies.
        boot.graph.scope.launch {
            boot.graph.data.deviceSettings.observe(com.edde746.plezy.settings.AppSettings.newItemAlerts).collect { raw ->
                com.edde746.plezy.newitems.NewItemsWorker.schedule(appContext, com.edde746.plezy.presentation.libraries.NewItemAlerts.alerts(raw).isNotEmpty())
            }
        }
        // Diagnostic build: Nova's options, one value in the app's settings, its menus and the web remote's Engine tab.
        boot.graph.scope.launch {
            val options = com.edde746.plezy.settings.AppSettings.novaOptions
            val keys = options.keys.toList()
            boot.graph.data.deviceSettings.observe(options.values.toList()).collect { values ->
                com.edde746.plezy.nova.NovaSettings.applyFromApp(keys.zip(values).toMap())
            }
        }
        com.edde746.plezy.nova.NovaSettings.writer = { key, value ->
            @Suppress("UNCHECKED_CAST")
            val setting = com.edde746.plezy.settings.AppSettings.novaOptions[key] as? com.edde746.plezy.settings.AppSetting<Any>
            if (setting != null) boot.graph.scope.launch { boot.graph.data.deviceSettings.set(setting, value) }
        }
        // The Dolby Vision mode, which the player's options switch under a playing film.
        boot.graph.scope.launch {
            boot.graph.data.deviceSettings.observe(com.edde746.plezy.settings.AppSettings.novaDoviMode)
                .collect { com.edde746.plezy.settings.WebRemoteInfo.doviMode.value = it }
        }
        com.edde746.plezy.settings.WebRemoteInfo.setDoviMode = { mode ->
            boot.graph.scope.launch { boot.graph.data.deviceSettings.set(com.edde746.plezy.settings.AppSettings.novaDoviMode, mode.coerceIn(0, 3)) }
        }
        // Diagnostic build: the subtitles' size and position, which the player's Size and position page and the web
        // remote change live.
        boot.graph.scope.launch {
            val settings = com.edde746.plezy.settings.AppSettings
            boot.graph.data.deviceSettings.observe(listOf(settings.subtitleFontSize, settings.subtitlePosition)).collect { values ->
                com.edde746.plezy.settings.WebRemoteInfo.subtitleLook.value = (values[0] as Int) to (values[1] as Int)
            }
        }
        com.edde746.plezy.settings.WebRemoteInfo.setSubtitleLook = { size, position ->
            val settings = com.edde746.plezy.settings.AppSettings
            val clampedSize = size.coerceIn(10, 80)
            val clampedPosition = position.coerceIn(0, 150)
            // Shown at once; the store follows a moment later.
            com.edde746.plezy.settings.WebRemoteInfo.subtitleLook.value = clampedSize to clampedPosition
            boot.graph.scope.launch {
                boot.graph.data.deviceSettings.set(settings.subtitleFontSize, clampedSize)
                boot.graph.data.deviceSettings.set(settings.subtitlePosition, clampedPosition)
            }
        }
        // A TV box's own defaults, once, for settings never set: larger Home row cards and a denser library grid,
        // which read better from the couch. A choice made later (or before) stays.
        if (platform.isTelevision) boot.graph.scope.launch {
            val settings = com.edde746.plezy.settings.AppSettings
            val store = boot.graph.data.deviceSettings
            if (!store.isSet(settings.shelfCardScale)) store.set(settings.shelfCardScale, 120)
            if (!store.isSet(settings.libraryDensity)) store.set(settings.libraryDensity, 2)
        }
        // A TV whose display has a film's rates (a 23.976 or 24 Hz mode next to its 50 or 60) is offered Match content
        // frame rate once, at the first launch (a setting never set only): at 60 Hz a 24 fps film judders. The answer
        // is stored either way, so it isn't asked again. A display with one rate and a phone aren't asked.
        if (platform.isTelevision) boot.graph.scope.launch {
            val setting = com.edde746.plezy.settings.AppSettings.matchContentFrameRate
            val store = boot.graph.data.deviceSettings
            if (store.isSet(setting)) return@launch
            val rates = try {
                context.getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.supportedModes?.map { it.refreshRate }.orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            val film = rates.any { it in 23.5f..24.5f }
            val other = rates.any { it > 29f }
            if (film && other) {
                val info = com.edde746.plezy.settings.WebRemoteInfo
                info.answerFrameRateOffer = { on ->
                    info.frameRateOffer.value = false
                    boot.graph.scope.launch {
                        store.set(setting, on)
                        com.edde746.plezy.log.Log.i("ProductApp") { "Match content frame rate offered at first launch: ${if (on) "on" else "left off"}" }
                    }
                }
                info.frameRateOffer.value = true
            }
        }
        // A phone or tablet keeps its artwork in memory while a video plays (a setting never set only): it has the
        // memory, and back from the player Home showed its cards empty until they were read from storage again. A TV
        // box frees it, as before: its player needs the room.
        if (!platform.isTelevision) boot.graph.scope.launch {
            val setting = com.edde746.plezy.settings.AppSettings.freeArtworkOnPlayback
            val store = boot.graph.data.deviceSettings
            if (!store.isSet(setting)) store.set(setting, false)
        }
        // Diagnostic build: the Home row card size reaches the UI as it changes.
        boot.graph.scope.launch {
            boot.graph.data.deviceSettings.observe(com.edde746.plezy.settings.AppSettings.shelfCardScale)
                .collect { com.edde746.plezy.settings.WebRemoteInfo.shelfCardScale.value = it }
        }
        // Diagnostic build: as a video starts playing, the artwork decoded for the screens behind it leaves memory.
        boot.graph.scope.launch {
            root.screen.collectLatest { screen ->
                val app = (screen as? RootScreen.Main)?.app ?: return@collectLatest
                app.player.collect { playback ->
                    if (playback != null && boot.graph.data.deviceSettings.value(com.edde746.plezy.settings.AppSettings.freeArtworkOnPlayback)) {
                        val before = com.edde746.plezy.ui.image.ImageMemory.bytes
                        com.edde746.plezy.ui.image.ImageMemory.evict()
                        com.edde746.plezy.log.Log.i("memory") { "playback started: freed ${before shr 20} MB of artwork" }
                    }
                }
            }
        }
    }
}
