package com.edde746.plezy.nova

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Display
import android.view.Surface
import com.archos.mediacenter.video.player.SubtitleEngine
import com.archos.mediacenter.video.utils.CodecDiscovery
import com.archos.medialib.AvosMediaPlayer
import com.archos.medialib.IMediaPlayer
import com.archos.medialib.LibAvos
import com.archos.medialib.MediaMetadata
import com.edde746.plezy.data.settings.DolbyVisionConversion
import com.edde746.plezy.player.AndroidOutputEngine
import com.edde746.plezy.playback.AudioChannels
import com.edde746.plezy.playback.AudioInfo
import com.edde746.plezy.playback.Downmix
import com.edde746.plezy.playback.DynamicRange
import com.edde746.plezy.playback.EngineError
import com.edde746.plezy.playback.EngineErrorKind
import com.edde746.plezy.playback.EngineFeatures
import com.edde746.plezy.playback.EngineState
import com.edde746.plezy.playback.LoadRequest
import com.edde746.plezy.playback.PlaybackStats
import com.edde746.plezy.playback.PlayerEngineListener
import com.edde746.plezy.playback.SubtitleStyle
import com.edde746.plezy.playback.Track
import com.edde746.plezy.playback.TrackKind
import com.edde746.plezy.playback.VideoInfo
import com.edde746.plezy.playback.VideoLayout
import com.edde746.plezy.playback.output.DecoderHold
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Plezy's video engine on Nova Video Player's native player (avos + its own FFmpeg, Apache 2.0): hardware decode
 * straight to the video SurfaceView, Nova's audio output with real passthrough (Dolby Digital Plus / Atmos / TrueHD /
 * DTS-HD through AudioTrack), and Nova's native subtitle renderer on a TextureView above the video.
 *
 * All player calls run on one thread ("nova"), which also receives the native player's events, so they are serialized
 * as the [com.edde746.plezy.playback.PlayerEngine] contract asks. [NovaVideoView] hands over the Surfaces.
 */
class NovaPlayerEngine(context: Context) : AndroidOutputEngine {
    private val context = context.applicationContext
    private val thread = HandlerThread("nova").apply { start() }
    // Nova's native player answers a call it can't take (the stream already closed with its surface, as when the
    // window goes away mid-play) with an IllegalStateException. A command arriving then is moot: log it, never crash.
    private val handler = object : Handler(thread.looper) {
        override fun dispatchMessage(msg: android.os.Message) {
            try {
                super.dispatchMessage(msg)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Nova refused a call: ${e.message}")
                if (e.message?.contains("AVOS_ERR_CRITICAL") == true) streamDied("a refused call", always = true)
            }
        }
    }
    private val main = Handler(Looper.getMainLooper())

    private val settingsChanged: () -> Unit = { handler.post { applyLive() } }

    @Volatile private var listener: PlayerEngineListener? = null
    @Volatile private var state = EngineState()
    private var player: AvosMediaPlayer? = null
    private var request: LoadRequest? = null
    private var surface: Surface? = null
    private var waitingForSurface = false
    private var prepared = false
    private var released = false
    private var seeking = false
    private var bufferingInfo = false
    private var heldForDisplay = false
    private var pausedByViewer = false
    // The last answer Plezy gave, kept across plays: the next file opens with it, before Plezy repeats it.
    private var passthroughWanted = NovaSettings.lastPassthrough
    // The audio settings changed after the file opened but before it was prepared: refresh once prepared.
    private var audioDirty = false
    private var volume = 100.0
    private var muted = false
    private var audioDelayMs = 0
    private var subDelayMs = 0
    // Experimental subtitle auto-sync: the delay it steers (in place of the viewer's while on) and what it runs for.
    private var autoSync: SubtitleAutoSync? = null
    private var autoSyncKey: String? = null
    private var autoDelayMs: Int? = null
    private var autoSyncFilm: String? = null
    private var autoSyncFilmSeen = false
    private var restoredFor: String? = null
    private var runningMemKey: String? = null
    private val subtitlePaths = HashMap<Int, String>()
    private var speed = 1.0
    private var audioTrackIndex = 0
    private var subtitleTrackIndex = -1
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoAspect = 1.0
    private var decoder = 0
    private var bufferPercent = 0
    private var audioCompressed = false

    /** The view laying out the picture; told of the video's size from the nova thread. */
    @Volatile internal var host: NovaVideoView? = null

    /** Nova's native subtitle renderer (libass, PGS, ...), drawn on the view's subtitle TextureView. */
    val subtitleEngine: SubtitleEngine?

    init {
        NovaSettings.init(context)
        current = this
        LibAvos.init(this.context)
        subtitleEngine = if (LibAvos.isAvailable()) SubtitleEngine() else null
        if (!nativeReported) {
            nativeReported = true
            onNativeLoaded?.invoke()
        }
        Log.i(TAG, "Nova engine created, native available=${LibAvos.isAvailable()}")
        NovaSettings.onChanged = settingsChanged
    }

    companion object {
        /** Why auto-sync can't run ([com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSyncUnsupported]). */
        private const val AUTO_SYNC_NO_SUBTITLE = "Pick a subtitle first"
        private const val AUTO_SYNC_EMBEDDED = "Not for subtitles inside the file: pick an external one (SRT, ASS, VTT)"

        /** Nova's subtitle override mode 1, "Force Custom" (sub_style.h): styled subtitles take the user's style. */
        private const val OVERRIDE_FORCE = 1

        /** Plezy's default subtitle size (`subtitle_font_size`): picture subtitles at their fitted size. */
        private const val DEFAULT_FONT_SIZE = 38f

        /** Picture subtitles' fitted size that matches text letters at the same size: one ratio for typical discs. */
        private const val PICTURE_TO_TEXT = 0.65f

        /** Called once, after the first engine loaded Nova's native libraries (the crash reporter re-reads them). */
        @Volatile var onNativeLoaded: (() -> Unit)? = null
        @Volatile private var nativeReported = false

        private const val TAG = "NovaPlayerEngine"
        private const val POLL_MS = 250L
        private const val DEATH_REPORT_DELAY_MS = 800L

        /** The engine of the playback on screen, for the web remote. */
        @Volatile @JvmStatic var current: NovaPlayerEngine? = null
            private set

        private val HDMI_TYPES = buildSet {
            add(AudioDeviceInfo.TYPE_HDMI)
            add(AudioDeviceInfo.TYPE_HDMI_ARC)
            if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_HDMI_EARC)
        }

        /** Rewrites `https://a-b-c-d.<hash>.plex.direct:port/...` to `http://a.b.c.d:port/...` for private addresses. */
        fun plainLocalUrl(url: String): String {
            val m = Regex("""^https://(\d{1,3})-(\d{1,3})-(\d{1,3})-(\d{1,3})\.[0-9a-f]+\.plex\.direct(:\d+)?(/.*)?$""").find(url) ?: return url
            val (a, b, c, d) = m.destructured
            val ip = "$a.$b.$c.$d"
            val private = a == "10" || (a == "192" && b == "168") || (a == "172" && b.toInt() in 16..31)
            if (!private) return url
            return "http://$ip${m.groupValues[5]}${m.groupValues[6]}"
        }
    }

    // ---- PlayerEngine ----

    override val features = EngineFeatures(
        hdrControl = false, audioDevices = false, dolbyVisionConversion = false,
        shaders = false, audioNormalization = false, secondarySubtitles = false,
    )

    override fun setListener(listener: PlayerEngineListener?) {
        this.listener = listener
        listener?.onState(state)
    }

    // load() runs on the caller's thread and publish() on the engine's: one at a time, so a change computed from the
    // state before a load can't write it back over the load (its file then never opened: back from the box's Home, the
    // dead player's reports did that, and the reload and every retry stayed on the dead player).
    private val stateLock = Any()

    private fun publish(change: (EngineState) -> EngineState) {
        synchronized(stateLock) {
            val next = change(state)
            if (next == state) return
            state = next
            listener?.onState(next)
        }
    }

    override fun load(request: LoadRequest): Long = synchronized(stateLock) {
        val id = state.loadId + 1
        state = EngineState(loadId = id, volume = volume, muted = muted, speed = speed,
            subtitleDelaySeconds = subDelayMs / 1000.0, audioDelaySeconds = audioDelayMs / 1000.0, buffering = true)
        listener?.onState(state)
        handler.post { open(id, request) }
        id
    }

    private fun open(id: Long, request: LoadRequest) {
        if (released) return
        if (id != state.loadId) { Log.w(TAG, "Open $id skipped: load ${state.loadId} came after it"); return }
        // The player before may be dead (its calls refused): closing it must not stop this open.
        val sameFilm = player != null && this.request?.url == request.url
        try { closePlayer() } catch (t: Throwable) { Log.w(TAG, "Closing the player before failed: $t"); player = null; prepared = false }
        // The same film opened again (a Dolby Vision mode change, an interrupted stream): the old decoder's last frame
        // stays on the video surface until a new one is drawn, and the box keeps that decoder's Dolby Vision instance
        // for as long. A Dolby Vision decoder started beside it showed black. So the surface is taken down and made
        // again first, which lets the frame go; this open follows, and one asked for meanwhile takes its place.
        if (sameFilm) {
            Log.i(TAG, "The same film opens again: the video surface is made again first")
            main.post { host?.recycleSurface() }
            handler.postDelayed({ open(id, request) }, SURFACE_RECYCLE_MS)
            return
        }
        this.request = request
        prepared = false
        audioDirty = false
        seeking = false
        bufferingInfo = false
        audioTrackIndex = 0
        subtitleTrackIndex = -1
        videoWidth = 0
        videoHeight = 0
        try {
            configureNative()
            val p = AvosMediaPlayer()
            player = p
            p.setOnPreparedListener { if (it === player) onPrepared(id) }
            p.setOnCompletionListener { if (it === player) publish { s -> s.copy(eof = true, buffering = false) } }
            p.setOnErrorListener { mp, code, qual, msg ->
                if (mp === player && prepared && code == IMediaPlayer.MEDIA_ERROR_VE_FILE_ERROR &&
                    openedUrl?.startsWith("http", ignoreCase = true) == true
                ) {
                    // A network stream's read failed mid-film (a connection dropped, Wi-Fi to mobile data): Nova has no
                    // reconnect, and played out what it had read first. Reported as mpv's early end with a transport
                    // fault, so the session reopens the film where it was (SpuriousEofRecovery) instead of failing.
                    Log.w(TAG, "Nova stream read failed ($code/$qual): early end, transport fault")
                    publish { s -> s.copy(eof = true, transportFault = true, buffering = false) }
                } else if (mp === player) {
                    Log.e(TAG, "Nova error $code/$qual ${msg ?: ""}")
                    publish { s -> s.copy(error = EngineError("Nova error $code/$qual ${msg ?: ""}".trim(), kind = if (prepared) EngineErrorKind.DECODE else EngineErrorKind.OPEN), buffering = false) }
                }
                true
            }
            p.setOnInfoListener { mp, what, extra -> if (mp === player) onInfo(what, extra); true }
            p.setOnBufferingUpdateListener { mp, percent -> if (mp === player) bufferPercent = percent }
            p.setOnSeekCompleteListener(object : IMediaPlayer.OnSeekCompleteListener {
                override fun onSeekComplete(mp: IMediaPlayer) = Unit
                override fun onAllSeekComplete(mp: IMediaPlayer) {
                    if (mp !== player) return
                    seeking = false
                    publish { s -> s.copy(buffering = bufferingInfo, playbackRestarts = s.playbackRestarts + 1) }
                }
            })
            p.setOnVideoSizeChangedListener(object : IMediaPlayer.OnVideoSizeChangedListener {
                override fun onVideoSizeChanged(mp: IMediaPlayer, width: Int, height: Int) {
                    if (mp !== player) return
                    videoWidth = width
                    videoHeight = height
                    host?.onVideoSize(width, height, videoAspect)
                    refreshVideoInfo()
                }

                override fun onVideoAspectChanged(mp: IMediaPlayer, aspect: Double) {
                    if (mp !== player) return
                    videoAspect = aspect
                    host?.onVideoSize(videoWidth, videoHeight, aspect)
                }
            })
            var url = request.url
            if (NovaSettings.bool(NovaSettings.KEY_PLAIN_HTTP)) url = plainLocalUrl(url)
            openedUrl = url
            externalCount = 0
            externalSources.clear()
            subtitleDir().listFiles()?.forEach { it.delete() }
            Log.i(TAG, "Open ${url.substringBefore('?')} at ${request.startSeconds} s")
            p.setDataSource2(url, request.headers.ifEmpty { null })
            if (surface == null) {
                waitingForSurface = true
                Log.i(TAG, "Waiting for the video Surface")
            } else {
                prepare(p)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Open failed", t)
            publish { it.copy(error = EngineError("Nova open failed: ${t.message}", kind = EngineErrorKind.OPEN), buffering = false) }
        }
    }

    private fun prepare(p: AvosMediaPlayer) {
        waitingForSurface = false
        p.setSurface(surface)
        p.setAudioStreamType(AudioManager.STREAM_MUSIC)
        val start = request?.startSeconds ?: 0.0
        if (start > 0.5) p.setStartTime((start * 1000).toInt())
        p.prepareAsync()
    }

    private fun onPrepared(id: Long) {
        val p = player ?: return
        if (id != state.loadId) return
        prepared = true
        if (audioDirty) {
            audioDirty = false
            Log.i(TAG, "Audio settings changed while opening: reopening the audio output")
            player?.refreshAudioOutput()
        }
        val held = hold
        if (held != null && !held.released) {
            // The display switches for this file first: it is open and read, the picture waits for the release.
            val data = p.getMediaMetadata(IMediaPlayer.METADATA_ALL, IMediaPlayer.BYPASS_METADATA_FILTER)
            val video = data?.let { videoInfo(it) }
            Log.i(TAG, "Prepared; held for the display: $video")
            held.video.complete(video)
            waitingPrepared = id
            return
        }
        finishPrepared(id)
    }

    private fun finishPrepared(id: Long) {
        val p = player ?: return
        if (id != state.loadId) return
        val data = p.getMediaMetadata(IMediaPlayer.METADATA_ALL, IMediaPlayer.BYPASS_METADATA_FILTER)
        p.setAvDelay(-audioDelayMs)
        p.setSubtitleDelay(autoDelayMs ?: subDelayMs)
        // Always, 1× too: Nova keeps the last speed process-wide (audio_interface's audio_speed, which the video
        // renderer's timing reads), so a film opened at 1× after one played at 1.25× would time its frames at 1.25×
        // against 1× audio and drop every one as late: sound and subtitles go on over a frozen picture.
        applySpeed(p)
        applyVolume()
        val tracks = data?.let { readTracks(it) } ?: emptyList()
        // A subtitle copied while the file was opening may have missed the open's scan.
        if (externalCount > 0) p.checkSubtitles()
        if (!pausedByViewer && !heldForDisplay) p.start()
        val duration = p.duration / 1000.0
        publish {
            it.copy(loaded = true, buffering = false, durationSeconds = duration, tracks = tracks, seekable = duration > 0,
                paused = pausedByViewer, playbackRestarts = 1)
        }
        refreshVideoInfo(data)
        poll()
    }

    private fun readTracks(data: MediaMetadata): List<Track> {
        val out = ArrayList<Track>()
        fun str(k: Int) = if (data.has(k)) data.getString(k) else null
        fun int(k: Int) = if (data.has(k)) data.getInt(k) else 0
        val nbVideo = int(IMediaPlayer.METADATA_KEY_NB_VIDEO_TRACK)
        if (nbVideo > 0) {
            val v = IMediaPlayer.METADATA_KEY_VIDEO_TRACK
            out += Track(1, TrackKind.VIDEO, null, null, str(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_FORMAT), true, false)
            decoder = int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_DECODER)
        }
        if (data.has(IMediaPlayer.METADATA_KEY_CURRENT_AUDIO_TRACK)) audioTrackIndex = data.getInt(IMediaPlayer.METADATA_KEY_CURRENT_AUDIO_TRACK)
        if (data.has(IMediaPlayer.METADATA_KEY_CURRENT_SUBTITLE_TRACK)) subtitleTrackIndex = data.getInt(IMediaPlayer.METADATA_KEY_CURRENT_SUBTITLE_TRACK)
        for (i in 0 until int(IMediaPlayer.METADATA_KEY_NB_AUDIO_TRACK)) {
            val k = IMediaPlayer.METADATA_KEY_AUDIO_TRACK + IMediaPlayer.METADATA_KEY_AUDIO_TRACK_MAX * i
            val channels = str(k + IMediaPlayer.METADATA_KEY_AUDIO_TRACK_CHANNELS)
            out += Track(
                id = i + 1L, kind = TrackKind.AUDIO,
                title = str(k + IMediaPlayer.METADATA_KEY_AUDIO_TRACK_NAME),
                language = str(k + IMediaPlayer.METADATA_KEY_AUDIO_TRACK_LANGUAGE),
                codec = str(k + IMediaPlayer.METADATA_KEY_AUDIO_TRACK_FORMAT),
                selected = i == audioTrackIndex, external = false,
                channels = channels?.let { Regex("""(\d+)""").find(it)?.value?.toIntOrNull() },
            )
        }
        for (i in 0 until int(IMediaPlayer.METADATA_KEY_NB_SUBTITLE_TRACK)) {
            val k = IMediaPlayer.METADATA_KEY_SUBTITLE_TRACK + IMediaPlayer.METADATA_KEY_SUBTITLE_TRACK_MAX * i
            val path = str(k + IMediaPlayer.METADATA_KEY_SUBTITLE_TRACK_PATH)?.takeIf { it.isNotEmpty() }
            if (path != null) subtitlePaths[i] = path else subtitlePaths.remove(i)
            out += Track(
                id = i + 1L, kind = TrackKind.SUBTITLE,
                title = str(k + IMediaPlayer.METADATA_KEY_SUBTITLE_TRACK_NAME),
                language = str(k + IMediaPlayer.METADATA_KEY_SUBTITLE_TRACK_LANGUAGE),
                codec = subtitleCodec(int(k + IMediaPlayer.METADATA_KEY_SUBTITLE_TRACK_FORMAT), path),
                selected = i == subtitleTrackIndex, external = path != null,
                // The file Plezy added (its sidecar), not Nova's copy: how Plezy finds the server's row.
                externalFilename = path?.let { externalSources[File(it).name] ?: it },
            )
        }
        return out
    }

    private fun refreshVideoInfo(data: MediaMetadata? = null) {
        val p = player ?: return
        val d = data ?: p.getMediaMetadata(IMediaPlayer.METADATA_ALL, IMediaPlayer.BYPASS_METADATA_FILTER) ?: return
        val info = videoInfo(d) ?: return
        publish { it.copy(video = info, outputDynamicRange = info.dynamicRange, hwdec = decoderName()) }
    }

    /** The file's video as Nova's metadata (and the server) describe it; null without a video track. */
    private fun videoInfo(d: MediaMetadata): VideoInfo? {
        val v = IMediaPlayer.METADATA_KEY_VIDEO_TRACK
        fun int(k: Int) = if (d.has(k)) d.getInt(k) else 0
        if (int(IMediaPlayer.METADATA_KEY_NB_VIDEO_TRACK) <= 0 && videoWidth == 0) return null
        val trc = int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_COLOR_TRC)
        val serverTrc = request?.server?.colorTransfer?.lowercase()
        val range = when {
            trc == 16 || serverTrc == "smpte2084" || serverTrc == "pq" -> DynamicRange.HDR10
            trc == 18 || serverTrc == "arib-std-b67" || serverTrc == "hlg" -> DynamicRange.HLG
            else -> DynamicRange.SDR
        }
        val rate = int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_FPS_RATE)
        val scale = int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_FPS_SCALE)
        val fps = if (rate > 0 && scale > 0) rate.toDouble() / scale else request?.server?.frameRate
        val w = if (videoWidth > 0) videoWidth else int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_WIDTH)
        val h = if (videoHeight > 0) videoHeight else int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_HEIGHT)
        if (d.has(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_DECODER)) decoder = int(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_DECODER)
        val codec = if (d.has(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_FORMAT)) d.getString(v + IMediaPlayer.METADATA_KEY_VIDEO_TRACK_FORMAT) else null
        return VideoInfo(w, h, codec, fps, range)
    }

    fun decoderName(): String = when (decoder) {
        LibAvos.MP_DECODER_SW -> "no"
        LibAvos.MP_DECODER_HW_MEDIACODEC -> "mediacodec"
        LibAvos.MP_DECODER_HW_OMX, LibAvos.MP_DECODER_HW_OMXCODEC, LibAvos.MP_DECODER_HW_OMXPLUS -> "omx"
        else -> "auto"
    }

    /**
     * Nova changes the speed only while its audio speed is on, so it stays on until Nova has applied the request; a
     * return to 1× turns it off once Nova confirms ([onInfo], `MEDIA_INFO_AUDIO_SPEED_APPLIED`), so 1× plays as before.
     */
    private fun applySpeed(p: AvosMediaPlayer) {
        LibAvos.enableAudioSpeed(true)
        p.setAvSpeed(speed.toFloat())
    }

    private fun onInfo(what: Int, extra: Int) {
        when (what) {
            IMediaPlayer.MEDIA_INFO_AUDIO_SPEED_APPLIED -> {
                Log.i(TAG, "Speed applied: ${extra / 1000.0} (asked $speed)")
                if (speed == 1.0) LibAvos.enableAudioSpeed(false)
            }
            IMediaPlayer.MEDIA_INFO_BUFFERING_START -> { bufferingInfo = true; publish { it.copy(buffering = true) } }
            IMediaPlayer.MEDIA_INFO_BUFFERING_END -> { bufferingInfo = false; publish { it.copy(buffering = seeking) } }
            IMediaPlayer.MEDIA_INFO_AUDIO_OUTPUT_COMPRESSED -> {
                audioCompressed = extra != 0
                Log.i(TAG, "Audio output compressed (passthrough): $audioCompressed")
                publish { it.copy(audioPassthrough = audioCompressed) }
            }
            IMediaPlayer.MEDIA_INFO_METADATA_UPDATE -> {
                val p = player ?: return
                val data = p.getMediaMetadata(IMediaPlayer.METADATA_ALL, IMediaPlayer.BYPASS_METADATA_FILTER) ?: return
                val tracks = readTracks(data)
                publish { it.copy(tracks = tracks) }
                refreshVideoInfo(data)
            }
        }
    }

    private val poller = Runnable { poll() }

    private fun poll() {
        handler.removeCallbacks(poller)
        val p = player ?: return
        if (!prepared) return
        try {
            val pos = p.currentPosition / 1000.0
            val dur = p.duration / 1000.0
            val buf = p.bufferPosition
            val audio = state.tracks.firstOrNull { it.kind == TrackKind.AUDIO && it.selected }
            publish {
                it.copy(
                    positionSeconds = if (seeking) it.positionSeconds else pos,
                    durationSeconds = if (dur > 0) dur else it.durationSeconds,
                    cacheEndSeconds = if (buf > 0) buf / 1000.0 else null,
                    audio = audio?.let { a -> AudioInfo(a.codec, a.channels, null) },
                    stats = PlaybackStats(audioOutput = "nova", passthroughFormat = if (audioCompressed) audio?.codec else null, bufferingPercent = bufferPercent),
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Poll failed: $t")
            if (t.message?.contains("AVOS_ERR_CRITICAL") == true) streamDied("the position poll", always = false)
        }
        updateAutoSync()
        handler.postDelayed(poller, POLL_MS)
    }

    /**
     * Starts, restarts (another film, subtitle or audio track) or stops subtitle auto-sync as the player menu's
     * switch says. It works from external subtitle files only for now. Nova thread, from the position poll.
     */
    private fun updateAutoSync() {
        val switch = com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSync
        val want = switch.value
        val path = subtitlePaths[subtitleTrackIndex]
        val url = openedUrl
        com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSyncUnsupported.value = when {
            !prepared -> null
            subtitleTrackIndex < 0 -> AUTO_SYNC_NO_SUBTITLE
            path == null -> AUTO_SYNC_EMBEDDED
            else -> null
        }
        // The switch is per film: another film starts with it off (the same one reopened, as after a dropped
        // connection, keeps it).
        val film = url?.let { AutoSyncMemory.pathOf(request?.url ?: it) }
        if (prepared && film != null && film != autoSyncFilm) {
            autoSyncFilm = film
            restoredFor = null
            if (want && autoSync == null && autoSyncKey == null && autoSyncFilmSeen) {
                Log.i("AutoSync", "Another film: switch off until it's turned on for it (or remembered on)")
                switch.value = false
                return
            }
            autoSyncFilmSeen = true
        }
        // The subtitle by its contents: Plezy fetches it under a new random name each time the film opens.
        val memKey = if (film != null && path != null) subtitleId(path)?.let { AutoSyncMemory.key(film, it) } else null
        if (memKey != null && restoredFor != memKey) {
            restoredFor = memKey
            // Memories kept before were keyed by the file's bytes, which change with its format (srt or vtt).
            val byBytes = subtitleBytesId(path!!)?.let { AutoSyncMemory.key(film!!, it) }
            if (byBytes != null && AutoSyncMemory.adopt(context, byBytes, memKey)) {
                Log.i("AutoSync", "Memory kept by the file's bytes (${byBytes.take(8)}) now kept by its line times")
            }
            val remembered = AutoSyncMemory.isOn(context, memKey)
            Log.i("AutoSync", "Memory for this film and subtitle (${memKey.take(8)}): ${if (remembered) "on" else "off or none"}, " +
                "${AutoSyncMemory.points(context, memKey).size} delays; switch ${if (want) "on" else "off"}")
            if (!want && remembered) {
                Log.i("AutoSync", "On again: it was on for this film and subtitle")
                switch.value = true
                return
            }
            // Switched to a subtitle the viewer turned it off for: off again. Stopped first, so the one that ran isn't
            // taken as turned off by the viewer.
            if (want && AutoSyncMemory.isOff(context, memKey)) {
                Log.i("AutoSync", "Off again: it was turned off for this film and subtitle")
                stopAutoSync()
                switch.value = false
                return
            }
        }
        // The viewer turned it off while it ran: remembered as off for this film and subtitle.
        if (!want && autoSync != null) runningMemKey?.let {
            Log.i("AutoSync", "Turned off by the viewer: remembered off for this film and subtitle (${it.take(8)})")
            AutoSyncMemory.setOn(context, it, false)
        }
        val key = if (want && prepared && url != null) "$url|$subtitleTrackIndex|$path|$audioTrackIndex" else null
        if (key == autoSyncKey) return
        stopAutoSync()
        autoSyncKey = key
        if (key == null || url == null) return
        if (path == null) {
            com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSyncStatus.value =
                if (subtitleTrackIndex < 0) AUTO_SYNC_NO_SUBTITLE else AUTO_SYNC_EMBEDDED
            Log.i("AutoSync", "Not started: subtitle track ${subtitleTrackIndex + 1} is ${if (subtitleTrackIndex < 0) "none" else "inside the file"}")
            return
        }
        val mem = memKey!!
        AutoSyncMemory.setOn(context, mem, true)
        runningMemKey = mem
        val sync = SubtitleAutoSync(
            url = url, headers = request?.headers.orEmpty(), audioIndex = audioTrackIndex, subtitlePath = path,
            remembered = AutoSyncMemory.points(context, mem),
            save = { AutoSyncMemory.setPoints(context, mem, it) },
            position = { state.positionSeconds },
            playing = { prepared && !state.paused && !state.buffering },
            apply = { ms -> handler.post { if (autoSync != null) setAutoDelay(ms) } },
            status = { com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSyncStatus.value = it },
        )
        autoSync = sync
        sync.start()
    }

    private val subtitleIds = HashMap<String, String>()
    private val subtitleTimeIds = HashMap<String, String>()
    private val cueTime = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[,.](\d{3})\s*-->""")

    /**
     * A subtitle file's identity for [AutoSyncMemory]: a hash of its lines' start times (to 0.1 s), the same whatever
     * name it was fetched under and in whichever format the server sent it (srt, vtt). The bytes' hash where no time is
     * found.
     */
    private fun subtitleId(path: String): String? {
        subtitleTimeIds[path]?.let { return it.ifEmpty { null } }
        val id = runCatching {
            val starts = cueTime.findAll(File(path).readText(Charsets.ISO_8859_1)).map { m ->
                val (h, mi, s, ms) = m.destructured
                ((h.ifEmpty { "0" }.toLong() * 3600 + mi.toLong() * 60 + s.toLong()) * 1000 + ms.toLong()) / 100
            }.joinToString(",")
            if (starts.isEmpty()) null
            else "cues:" + java.security.MessageDigest.getInstance("SHA-1").digest(starts.toByteArray()).joinToString("") { "%02x".format(it) }
        }.getOrNull() ?: subtitleBytesId(path)
        subtitleTimeIds[path] = id.orEmpty()
        return id
    }

    /** The identity memories were kept under before: a hash of the file's bytes. */
    private fun subtitleBytesId(path: String): String? {
        // A file that can't be read is not tried again at every poll ("" stands for it).
        subtitleIds[path]?.let { return it.ifEmpty { null } }
        val id = runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-1").digest(File(path).readBytes())
            "sub:" + digest.joinToString("") { "%02x".format(it) }
        }.getOrNull()
        subtitleIds[path] = id.orEmpty()
        return id
    }

    private fun stopAutoSync() {
        autoSync?.stop() ?: return
        autoSync = null
        runningMemKey = null
        autoSyncKey = null
        setAutoDelay(null)
        com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSyncStatus.value = ""
        Log.i("AutoSync", "Off; subtitle delay back to the viewer's ${subDelayMs} ms")
    }

    private fun setAutoDelay(ms: Int?) {
        autoDelayMs = ms
        // Never throws: closing a dead player stops auto-sync too, and a refusal here would end the open that closes it
        // (back from the box's Home with auto-sync on, the new player then never opened).
        try {
            player?.takeIf { prepared }?.setSubtitleDelay(ms ?: subDelayMs)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Subtitle delay not set: ${e.message}")
        }
    }

    private var deathReported = false

    /**
     * Nova's player stopped for good (its stream closed with the surface when the app went to the background, as on
     * the box): every call now answers AVOS_ERR_CRITICAL and nothing plays again. Reported as an interrupted stream,
     * so the session reopens the film where it was (SpuriousEofRecovery), as for a dropped connection. Once from the
     * poll; again on each refused call ([always]: the viewer pressing play).
     */
    private fun streamDied(where: String, always: Boolean) {
        if (!prepared || (deathReported && !always)) return
        deathReported = true
        Log.w(TAG, "Nova's player stopped (seen by $where) at ${state.positionSeconds} s")
        // The surface going away is what stops it (the app leaving the screen); reopened without one, or onto the one
        // being torn down, the new player dies too and the recovery runs out. A moment later the surface counts as
        // gone if it is; the report then waits for the view's next surface.
        handler.removeCallbacks(deathReport)
        handler.postDelayed(deathReport, DEATH_REPORT_DELAY_MS)
    }

    private var deathPending = false
    private val deathReport = Runnable { reportDeath() }

    private fun reportDeath() {
        if (!prepared || player == null) return
        val lostScreen = deathPending
        if (surface == null) {
            if (!deathPending) Log.i(TAG, "Nova's player stopped without a screen: reopened once the screen is back")
            deathPending = true
            return
        }
        deathPending = false
        Log.w(TAG, "Reported as an interrupted stream at ${state.positionSeconds} s")
        publish { s -> s.copy(eof = true, transportFault = true, screenLost = lostScreen, buffering = false) }
    }

    private fun closePlayer() {
        deathReported = false
        deathPending = false
        handler.removeCallbacks(deathReport)
        stopAutoSync()
        // The delays learned while it played, written once (they stay in memory while it plays).
        AutoSyncMemory.flush(context)
        com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSyncUnsupported.value = null
        subtitlePaths.clear()
        subtitleIds.clear()
        handler.removeCallbacks(poller)
        val p = player ?: return
        player = null
        prepared = false
        waitingPrepared = null
        try { p.stop() } catch (_: Throwable) {}
        try { p.release() } catch (_: Throwable) {}
        Log.i(TAG, "Player closed")
    }

    override fun stop() {
        handler.post {
            closePlayer()
            publish { it.copy(loaded = false, buffering = false) }
        }
    }

    override fun setPaused(paused: Boolean) {
        handler.post {
            pausedByViewer = paused
            publish { it.copy(paused = paused) }
            if (heldForDisplay) return@post
            val p = player ?: return@post
            if (!prepared) return@post
            if (paused) p.pause() else p.start()
        }
    }

    override fun seek(seconds: Double, exact: Boolean) {
        handler.post {
            val p = player ?: return@post
            if (!prepared) {
                request = request?.copy(startSeconds = seconds)
                return@post
            }
            seeking = true
            publish { it.copy(positionSeconds = seconds, buffering = true) }
            p.seekTo((seconds * 1000).toInt())
        }
    }

    override fun setSpeed(speed: Double) {
        handler.post {
            this.speed = speed
            player?.takeIf { prepared }?.let { applySpeed(it) } ?: LibAvos.enableAudioSpeed(speed != 1.0)
            publish { it.copy(speed = speed) }
        }
    }

    override fun setSubtitleDelay(seconds: Double) {
        handler.post {
            val ms = (seconds * 1000).toInt()
            // The viewer setting a delay of their own while auto-sync steers it: theirs wins, auto-sync turns off.
            if (ms != subDelayMs && autoSync != null) {
                Log.i("AutoSync", "The viewer set a delay (${ms} ms): auto-sync off")
                com.edde746.plezy.settings.WebRemoteInfo.subtitleAutoSync.value = false
                stopAutoSync()
            }
            subDelayMs = ms
            player?.takeIf { prepared }?.setSubtitleDelay(autoDelayMs ?: subDelayMs)
            publish { it.copy(subtitleDelaySeconds = seconds) }
        }
    }

    /** Positive: sound later. AVOS takes the opposite sign. */
    override fun setAudioDelay(seconds: Double) {
        handler.post {
            audioDelayMs = (seconds * 1000).toInt()
            player?.takeIf { prepared }?.setAvDelay(-audioDelayMs)
            publish { it.copy(audioDelaySeconds = seconds) }
        }
    }

    override fun setSubtitleLift(fraction: Double) {
        main.post { host?.subtitleLift = fraction }
    }

    override fun setSubtitleStyle(style: SubtitleStyle) {
        val e = subtitleEngine ?: return
        main.post {
            // The font size alone: the engine's own "Size scale" option (a second multiplier) is gone.
            e.setFontSize(style.fontSize.toFloat())
            parseColor(style.color)?.let { e.setTextColor(it) }
            parseColor(style.outlineColor)?.let { e.setOutlineColor(it) }
            e.setOutlineWidth(style.outlineSize.toFloat())
            // Fixed on screen: styled (ASS) subtitles take the user's style too (Nova's "Force Custom", its default).
            if (style.fixedOnScreen) e.setOverrideMode(OVERRIDE_FORCE)
            // Picture subtitles (PGS/VobSub) follow the size too when fixed on screen. Their letters come with the
            // image, and a Blu-ray's are about half again as tall as text at the same size, so they scale from
            // [PICTURE_TO_TEXT] of their fitted size at the default (38); Nova takes 50–300 %.
            val gfxScale = if (style.fixedOnScreen) (style.fontSize * 100f / DEFAULT_FONT_SIZE * PICTURE_TO_TEXT).roundToInt() else 100
            e.setGfxScale(gfxScale)
            Log.i(TAG, "Subtitle style: size ${style.fontSize}, fixed ${style.fixedOnScreen}, position ${style.subPos}, picture size $gfxScale %")
            host?.subtitleFixedOnScreen = style.fixedOnScreen
            host?.subtitlePosition = style.subPos
            if (style.box) {
                e.setBackgroundMode(1)
                parseColor(style.backColor)?.let { e.setBackgroundColor(it) }
            } else {
                e.setBackgroundMode(0)
            }
        }
    }

    private fun parseColor(s: String): Int? = try {
        val hex = s.removePrefix("#")
        when (hex.length) {
            6 -> (0xFF000000 or hex.toLong(16)).toInt()
            // Plezy's #AARRGGBB
            8 -> hex.toLong(16).toInt()
            else -> null
        }
    } catch (_: Throwable) { null }

    override fun setVolume(volume: Double) {
        handler.post { this.volume = volume; applyVolume(); publish { it.copy(volume = volume) } }
    }

    override fun setMuted(muted: Boolean) {
        handler.post { this.muted = muted; applyVolume(); publish { it.copy(muted = muted) } }
    }

    private fun applyVolume() {
        val v = if (muted) 0f else (volume / 100.0).coerceIn(0.0, 1.0).toFloat()
        player?.setVolume(v, v)
    }

    override fun setVideoLayout(layout: VideoLayout) {
        main.post { host?.layoutMode = layout }
    }

    override fun setShaders(paths: List<String>) {
        if (paths.isNotEmpty()) Log.i(TAG, "Nova: ${paths.size} shader(s) ignored")
    }

    override fun setAmbientLighting(shaderPath: String?) = Unit

    override fun setAudioNormalization(enabled: Boolean) = Unit

    /** Plezy's channel setting: STEREO folds PCM down in Nova; passthrough is unaffected. */
    private var appChannels: AudioChannels = AudioChannels.ORIGINAL

    override fun setAudioChannels(channels: AudioChannels, downmix: Downmix) {
        handler.post {
            if (channels == appChannels) return@post
            appChannels = channels
            Log.i(TAG, "Audio channels $channels")
            configureAudio()
            player?.takeIf { prepared }?.refreshAudioOutput()
        }
    }

    override fun setAudioDevice(name: String) = Unit

    override fun setStatsWanted(wanted: Boolean) = Unit

    override fun selectTrack(kind: TrackKind, id: Long?) {
        handler.post {
            val p = player ?: return@post
            if (!prepared) return@post
            when (kind) {
                TrackKind.AUDIO -> if (id != null) {
                    audioTrackIndex = (id - 1).toInt()
                    p.setAudioTrack(audioTrackIndex)
                }
                TrackKind.SUBTITLE -> {
                    subtitleTrackIndex = if (id == null) -1 else (id - 1).toInt()
                    p.setSubtitleTrack(subtitleTrackIndex)
                }
                TrackKind.VIDEO -> return@post
            }
            publish { s ->
                s.copy(tracks = s.tracks.map { t ->
                    when (t.kind) {
                        TrackKind.AUDIO -> t.copy(selected = t.id - 1 == audioTrackIndex.toLong())
                        TrackKind.SUBTITLE -> t.copy(selected = t.id - 1 == subtitleTrackIndex.toLong())
                        else -> t
                    }
                })
            }
        }
    }

    override fun selectSecondSubtitle(id: Long?) = Unit

    /**
     * Nova finds external subtitles by name: files in its subtitle folder whose names start with the video's file name
     * (avos `subtitle_get_files`, after the last '/' of the URL, up to its last '.'). The file Plezy fetched is copied
     * there under that name, then Nova rescans. Added, not selected, as a `sub-add ... auto`.
     */
    override fun addSubtitle(url: String, title: String?, lang: String?) {
        handler.post {
            try {
                val video = openedUrl ?: request?.url ?: return@post
                val dir = subtitleDir()
                val ext = url.substringBefore('?').substringAfterLast('.', "srt").lowercase().take(5).ifEmpty { "srt" }
                externalCount++
                val tag = listOfNotNull(lang, title).joinToString(".") { it.replace(Regex("[^A-Za-z0-9_-]"), "_") }.ifEmpty { "ext" }
                val target = File(dir, "${subtitleStem(video)}.$externalCount.$tag.$ext")
                fun added() {
                    externalSources[target.name] = url
                    Log.i(TAG, "External subtitle ${target.name} (${target.length()} bytes)")
                    player?.takeIf { prepared }?.checkSubtitles()
                }
                when {
                    url.startsWith("/") -> { File(url).copyTo(target, overwrite = true); added() }
                    url.startsWith("file:") -> { File(android.net.Uri.parse(url).path!!).copyTo(target, overwrite = true); added() }
                    else -> {
                        // Downloaded off this thread (it can take up to 30 s on a bad line, and pause, seek and the
                        // surface's release would wait behind it), under a name Nova's scan doesn't match until whole.
                        val headers = request?.headers.orEmpty()
                        val load = state.loadId
                        val part = File(dir, ".fetch-$externalCount.part")
                        Thread({
                            try {
                                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                                c.connectTimeout = 10_000
                                c.readTimeout = 20_000
                                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                                c.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
                                handler.post {
                                    // Another film opened meanwhile: its folder is not this subtitle's.
                                    if (released || load != state.loadId || !part.renameTo(target)) { part.delete(); return@post }
                                    try { added() } catch (t: Throwable) { Log.w(TAG, "External subtitle not added: $t") }
                                }
                            } catch (t: Throwable) {
                                part.delete()
                                Log.w(TAG, "External subtitle failed: $t")
                            }
                        }, "nova-subtitle-fetch").start()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "External subtitle failed: $t")
            }
        }
    }

    /** Nova's copy's name -> the file or URL Plezy added ([addSubtitle]). */
    private val externalSources = HashMap<String, String>()

    /** Plezy's codec names for avos's SUB_FORMAT_* (av.h); an external file by its extension. */
    private fun subtitleCodec(format: Int, path: String?): String? = when (format) {
        1, 2 -> "dvd_subtitle"
        3 -> "dvb_subtitle"
        4 -> "subrip"
        5 -> "xsub"
        6 -> "ssa"
        7 -> "ass"
        9 -> "mov_text"
        10 -> "hdmv_pgs_subtitle"
        11 -> "webvtt"
        else -> when (path?.substringAfterLast('.')?.lowercase()) {
            "srt" -> "subrip"
            "ass" -> "ass"
            "ssa" -> "ssa"
            "vtt" -> "webvtt"
            "sup" -> "hdmv_pgs_subtitle"
            "sub", "idx" -> "dvd_subtitle"
            "smi", "sami" -> "sami"
            else -> null
        }
    }

    /** The URL Nova opened; its file name keys the external subtitles. */
    private var openedUrl: String? = null
    private var externalCount = 0

    private fun subtitleDir() = File(context.cacheDir, "nova-subs").apply { mkdirs() }

    /** What avos compares subtitle file names against: the URL after its last '/', cut at its last '.'. */
    private fun subtitleStem(url: String): String {
        val name = url.substringAfterLast('/')
        return if ('.' in name) name.substringBeforeLast('.') else name
    }

    override fun screenshot(onResult: (saved: Boolean) -> Unit) = onResult(false)

    override fun subtitleSeek(forward: Boolean) = Unit

    /** The video plane carries HDR as the decoder outputs it; nothing to switch. */
    override fun setHdrOutput(enabled: Boolean, onResult: (applied: Boolean) -> Unit) = onResult(true)

    override fun setDolbyVisionConversion(mode: DolbyVisionConversion) = Unit

    override fun release() {
        handler.post {
            released = true
            closePlayer()
            if (current === this) current = null
            if (NovaSettings.onChanged === settingsChanged) NovaSettings.onChanged = null
            main.post { subtitleEngine?.release() }
            thread.quitSafely()
        }
    }

    // ---- AndroidOutputEngine ----

    /** A display switch holding the next file's picture ([holdDecoder]). */
    private class Hold {
        val video = kotlinx.coroutines.CompletableDeferred<VideoInfo?>()
        @Volatile var released = false
    }

    private var hold: Hold? = null
    private var waitingPrepared: Long? = null

    /**
     * Holds the next file's picture while the display switches, a decoder hold: the file opens and is read, its
     * video answers [DecoderHold.video], and playback starts on [DecoderHold.release] (at the latest 10 s later).
     */
    override fun holdDecoder(): DecoderHold {
        val h = Hold()
        handler.post {
            hold?.let { releaseHold(it) }
            hold = h
        }
        handler.postDelayed({ releaseHold(h) }, 10_000)
        return object : DecoderHold {
            override suspend fun video(): VideoInfo? = h.video.await()
            override fun release() { handler.post { releaseHold(h) } }
        }
    }

    private fun releaseHold(h: Hold) {
        if (h.released) return
        h.released = true
        h.video.complete(null)
        if (hold !== h) return
        hold = null
        waitingPrepared?.let {
            waitingPrepared = null
            Log.i(TAG, "Display hold released: playing")
            finishPrepared(it)
        }
    }

    override fun holdForDisplay(held: Boolean) {
        handler.post {
            if (held == heldForDisplay) return@post
            heldForDisplay = held
            // Still waiting on the decoder hold: its release starts playback.
            if (waitingPrepared != null) return@post
            val p = player?.takeIf { prepared } ?: return@post
            if (held) p.pause() else if (!pausedByViewer) p.start()
            publish { it.copy(buffering = held || seeking || bufferingInfo) }
        }
    }

    override fun refreshDecoder() {
        handler.post {
            val p = player?.takeIf { prepared } ?: return@post
            p.seekTo(p.currentPosition)
        }
    }

    override fun setAudioPassthrough(codecs: List<String>) {
        handler.post {
            val wanted = codecs.isNotEmpty()
            if (wanted == passthroughWanted) return@post
            passthroughWanted = wanted
            NovaSettings.lastPassthrough = wanted
            if (reopenForPassthrough()) return@post
            configureAudio()
            val p = player
            if (p != null && prepared) p.refreshAudioOutput() else if (p != null) audioDirty = true
        }
    }

    // ---- native configuration ----

    private fun configureNative() {
        LibAvos.setDecoder(NovaSettings.int(NovaSettings.KEY_DECODER))
        LibAvos.setAudioInterface(NovaSettings.int(NovaSettings.KEY_AUDIO_INTERFACE))
        LibAvos.setAudioDecoder(NovaSettings.int(NovaSettings.KEY_AUDIO_DECODER))
        val cp = NovaSettings.int(NovaSettings.KEY_CODEPAGE)
        LibAvos.setCodepage(if (cp != 0) cp else 1250)
        LibAvos.setSubtitlePath(subtitleDir().path + "/")
        val am = context.getSystemService(AudioManager::class.java)
        am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.let { LibAvos.setOutputSampleRate(it) }
        val mb = NovaSettings.int(NovaSettings.KEY_STREAM_BUFFER)
        if (mb > 0) LibAvos.setStreamBufferSize(mb * 1024 * 1024)
        LibAvos.setDynamicAudioDelay(NovaSettings.bool(NovaSettings.KEY_DYNAMIC_DELAY))
        configureHdr()
        configureAudio()
    }

    private fun configureHdr() {
        CodecDiscovery.resetHdrCapabilities()
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val types = display.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)
        CodecDiscovery.displaySupportsDoVi(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in types)
        CodecDiscovery.displaySupportsHdr10(Display.HdrCapabilities.HDR_TYPE_HDR10 in types)
        CodecDiscovery.displaySupportsHdrHLG(Display.HdrCapabilities.HDR_TYPE_HLG in types)
        CodecDiscovery.displaySupportsHdr10Plus(Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS in types)
        val dovi = NovaSettings.int(NovaSettings.KEY_DOVI_MODE)
        // Automatic too: the mode is kept by the engine across films, so going back to it has to be said.
        CodecDiscovery.setDoViMode(dovi)
        appliedDovi = dovi
        Log.i(TAG, "Display HDR types ${types.joinToString()}")
        // Every engine option as the film opens with it: what the menus and the web remote left set.
        Log.i(TAG, "Engine options: ${NovaSettings.toJson()}")
    }

    /** What the HDMI sink takes, as Nova's CustomApplication.applyAudioOutputToNative works it out. */
    private fun configureAudio(live: Boolean = false): Boolean {
        val am = context.getSystemService(AudioManager::class.java)
        var codecs = 0L
        var maxCh = 0
        var masks: IntArray? = null
        var bestCount = -1
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.type !in HDMI_TYPES) continue
            val enc = d.encodings
            if (enc.size > bestCount) {
                bestCount = enc.size
                codecs = enc.fold(0L) { acc, e -> if (e in 0..63) acc or (1L shl e) else acc }
                maxCh = d.channelCounts.maxOrNull() ?: 0
                masks = d.channelMasks
            }
        }
        // Atmos goes out as plain E-AC3 (its JOC data rides inside, the soundbar still shows Atmos): flagged as
        // E-AC3 JOC, the Amlogic HAL routes it through MS12 and re-wraps it as MAT, which the soundbar drops for
        // seconds at a time. Extra codecs can still ask for JOC.
        codecs = codecs and (1L shl AudioFormat.ENCODING_E_AC3_JOC).inv()
        codecs = codecs or NovaSettings.long(NovaSettings.KEY_EXTRA_CODECS)
        val mode = passthroughMode()
        val pcm = when {
            appChannels == AudioChannels.STEREO -> 2
            appChannels == AudioChannels.SURROUND_51 -> 6
            else -> NovaSettings.int(NovaSettings.KEY_MAX_PCM).takeIf { it > 0 } ?: maxCh
        }
        val downmix = NovaSettings.bool(NovaSettings.KEY_DOWNMIX) || appChannels == AudioChannels.STEREO
        // Setting the passthrough mode shuts the engine's audio output and opens it again. On a playing film that can
        // take the output from under the player's thread (a crash in libavos), so a change of some other option (the
        // Dolby Vision mode, the pulse) leaves the audio alone.
        val wanted = listOf(mode, pcm, codecs, masks?.toList(), downmix)
        if (live && wanted == appliedAudio) return false
        appliedAudio = wanted
        LibAvos.setMaxPcmChannels(pcm)
        LibAvos.setPcmChannelMasks(masks ?: IntArray(0))
        LibAvos.setHdmiSupportedAudioCodecs(codecs)
        // Shuts the engine's audio output and opens it again: on a playing film only when the mode itself changed (the
        // codecs, channels and downmix reach the playing film through refreshAudioOutput). Always before an open.
        if (mode != appliedPassthrough || !(player != null && prepared)) LibAvos.setPassthrough(mode)
        appliedPassthrough = mode
        LibAvos.setMediaCodecAudioCapabilities(CodecDiscovery.getMediaCodecAudioCapabilities(false))
        LibAvos.setSpatializerCapabilities(0)
        LibAvos.setSpatializerEnabled(false)
        LibAvos.setDownmix(if (mode == 0 && downmix) 1 else 0)
        Log.i(TAG, "Audio: passthrough mode $mode, HDMI codecs 0x${codecs.toString(16)}, max PCM $pcm ch")
        return true
    }

    /** The passthrough mode the engine is to use: the web remote's choice, else SlopFlix's own passthrough setting. */
    private fun passthroughMode(): Int {
        val forced = NovaSettings.int(NovaSettings.KEY_PASSTHROUGH)
        return when {
            forced >= 0 -> forced
            // Nova's own IEC 61937 packing: the Amlogic HAL sends it untouched (no MS12, no MAT re-wrap, steady
            // latency). System encapsulation (2) muted the soundbar for seconds and left lips out of sync on the box.
            passthroughWanted -> 1
            else -> 0
        }
    }

    /**
     * A new passthrough mode under a playing film: the engine's setPassthrough shuts its audio output while the player
     * thread still asks it for the mode (a crash in audio_interface_get_passthrough), so the film is reported as an
     * interrupted stream and the session reopens it where it was, in the new mode, as for the Dolby Vision mode.
     */
    private fun reopenForPassthrough(): Boolean {
        val mode = passthroughMode()
        if (mode == appliedPassthrough || appliedPassthrough == Int.MIN_VALUE || player == null || !prepared || released) return false
        Log.i(TAG, "Passthrough mode changed to $mode at ${state.positionSeconds} s: reopening the film where it is")
        publish { s -> s.copy(eof = true, transportFault = true, reopenAsked = true, buffering = false) }
        return true
    }

    /** The audio options last given to the engine ([configureAudio]). */
    private var appliedAudio: List<Any?>? = null

    /** After an audio option changed on a playing film: how long the new output gets before the resync seek. */
    private val AUDIO_RESYNC_MS = 400L

    /** Between closing a film and opening the same film again, while its surface is made again: see [open]. */
    private val SURFACE_RECYCLE_MS = 900L

    /** The passthrough mode last given to the engine. */
    private var appliedPassthrough = Int.MIN_VALUE

    /** The Dolby Vision mode the playing film opened with. */
    private var appliedDovi = Int.MIN_VALUE

    /** Re-applies options the web remote changed; the audio route is rebuilt on the playing file. */
    private fun applyLive() {
        // The Dolby Vision mode is read as a film opens (it picks the decoder): changed under a playing film, the film
        // is reported as an interrupted stream, so the session reopens it where it was, in the new mode.
        val dovi = NovaSettings.int(NovaSettings.KEY_DOVI_MODE)
        if (dovi != appliedDovi && appliedDovi != Int.MIN_VALUE && player != null && prepared && !released) {
            appliedDovi = dovi
            Log.i(TAG, "Dolby Vision mode changed to $dovi at ${state.positionSeconds} s: reopening the film where it is")
            publish { s -> s.copy(eof = true, transportFault = true, reopenAsked = true, buffering = false) }
            return
        }
        if (reopenForPassthrough()) return
        if (configureAudio(live = true)) {
            val p = player?.takeIf { prepared }
            if (p != null) {
                p.refreshAudioOutput()
                // The audio output reopened under a playing film can come back out of step with the picture: a seek
                // to where it plays lines them up again, once the new output has started.
                val load = state.loadId
                handler.postDelayed({
                    val now = player?.takeIf { prepared && !released && state.loadId == load } ?: return@postDelayed
                    try { now.seekTo(now.currentPosition) } catch (t: Throwable) { Log.w(TAG, "Resync after an audio change failed: $t") }
                }, AUDIO_RESYNC_MS)
            }
        }
        main.post { host?.applySettings() }
    }

    // ---- view ----

    internal fun attachSurface(s: Surface) {
        handler.post {
            surface = s
            val p = player ?: return@post
            // The player died while the screen was away: reopened now, where it was (not handed the new surface).
            if (deathPending) return@post reportDeath()
            if (waitingForSurface) prepare(p) else p.setSurface(s)
        }
    }

    /** Waits (briefly) until the native player let go of the Surface being destroyed. */
    internal fun detachSurface() {
        val done = CountDownLatch(1)
        handler.post {
            surface = null
            try { player?.setSurface(null) } catch (_: Throwable) {}
            done.countDown()
        }
        done.await(1, TimeUnit.SECONDS)
    }

    /**
     * The Logs tab's samples, under the diagnostics' property names where Nova has the same thing, so the graphs and the
     * recording read either engine. Nova keeps no dropped-frame counters.
     */
    fun diagProperties(): Map<String, String?> {
        val s = state
        if (!s.loaded) return emptyMap()
        val v = s.video
        val audio = s.tracks.firstOrNull { it.kind == TrackKind.AUDIO && it.selected }
        val cache = s.cacheEndSeconds?.let { (it - s.positionSeconds).coerceAtLeast(0.0) }
        return linkedMapOf(
            "time-pos" to s.positionSeconds.toString(),
            "duration" to s.durationSeconds.toString(),
            "pause" to (if (s.paused) "yes" else "no"),
            "paused-for-cache" to (if (s.buffering) "yes" else "no"),
            "speed" to s.speed.toString(),
            "hwdec-current" to decoderName(),
            "current-vo" to "nova",
            "current-ao" to (if (audioCompressed) "nova-passthrough" else "nova-pcm"),
            "video-codec" to v?.codec,
            "width" to v?.width?.toString(),
            "height" to v?.height?.toString(),
            "container-fps" to v?.fps?.toString(),
            "video-params/gamma" to v?.dynamicRange?.name,
            "audio-codec-name" to audio?.codec,
            "audio-params/channel-count" to audio?.channels?.toString(),
            "demuxer-cache-duration" to cache?.toString(),
            "sid" to (if (subtitleTrackIndex >= 0) (subtitleTrackIndex + 1).toString() else "no"),
            "current-tracks/sub/codec" to s.tracks.firstOrNull { it.kind == TrackKind.SUBTITLE && it.selected }?.codec,
            "current-tracks/sub/external" to s.tracks.firstOrNull { it.kind == TrackKind.SUBTITLE && it.selected }?.external?.toString(),
            "nova-buffer-percent" to bufferPercent.toString(),
            "nova-load-id" to s.loadId.toString(),
        )
    }

    /** For the web remote: a snapshot of what Nova is doing. */
    fun describe(): Map<String, Any?> {
        val s = state
        return linkedMapOf(
            "engine" to "nova",
            "loaded" to s.loaded,
            "position" to s.positionSeconds,
            "duration" to s.durationSeconds,
            "paused" to s.paused,
            "buffering" to s.buffering,
            "decoder" to decoderName(),
            "video" to s.video?.let { "${it.width}x${it.height} ${it.codec ?: ""} ${it.fps ?: ""} ${it.dynamicRange}" },
            "passthrough" to audioCompressed,
            "audio" to s.tracks.firstOrNull { it.kind == TrackKind.AUDIO && it.selected }?.let { "${it.codec ?: ""} ${it.channels ?: ""}ch ${it.language ?: ""}" },
            "audioDelay" to s.audioDelaySeconds,
            "subDelay" to s.subtitleDelaySeconds,
            "subAutoSync" to (autoDelayMs?.let { "$it ms" } ?: if (autoSync != null) "listening" else "off"),
            "bufferPercent" to bufferPercent,
        )
    }
}
