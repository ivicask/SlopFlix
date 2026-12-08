package com.edde746.plezy.player

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.edde746.plezy.music.engine.AudioEvent
import com.edde746.plezy.music.engine.AudioMedia
import com.edde746.plezy.music.engine.AudioPlayer
import com.edde746.plezy.music.engine.AudioPlayerState
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The music player: Android's own [MediaPlayer] (no extra native code in the APK). Gapless advance chains the armed
 * entry with [MediaPlayer.setNextMediaPlayer]; the platform starts it the moment the playing one ends, and the player
 * reports [AudioEvent.TrackTransition].
 *
 * Everything runs on one looper thread of its own: the commands (one at a time, in call order) and the players'
 * callbacks, which [MediaPlayer] delivers on the looper of the thread that created it.
 */
class SystemAudioPlayer(context: Context) : AudioPlayer {
    private val appContext = context.applicationContext
    private val thread = HandlerThread("music-player").apply { start() }
    private val handler = Handler(thread.looper)
    private val dispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            handler.post(block)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private val eventChannel = Channel<AudioEvent>(Channel.UNLIMITED)

    override val events: Flow<AudioEvent> = eventChannel.receiveAsFlow()

    @Volatile
    override var state: AudioPlayerState = AudioPlayerState()
        private set

    @Volatile
    override var outgoingSourcePosition: Duration? = null
        private set

    @Volatile
    override var disposed: Boolean = false
        private set

    private var current: MediaPlayer? = null
    private var armed: Pair<MediaPlayer, AudioMedia>? = null
    private var volume = 1f
    private var verbose = false
    private var ticker: Job? = null

    override suspend fun open(media: AudioMedia, play: Boolean) = serial {
        releaseArmed()
        releaseCurrent()
        outgoingSourcePosition = null
        val start = media.start ?: Duration.ZERO
        takePlayhead(start)
        setBuffering(true)
        val player = try {
            prepare(media)
        } catch (e: Exception) {
            setBuffering(false)
            throw e
        }
        current = player
        if (start > Duration.ZERO) player.seekTo(start.inWholeMilliseconds.toInt())
        reportDuration(player)
        setBuffering(false)
        if (play) player.start()
        setPlaying(play)
        startTicker()
        log { "opened ${uriTail(media.uri)}" }
    }

    override suspend fun play() = serial {
        val player = current ?: error("nothing is open")
        player.start()
        if (state.completed) state = state.copy(completed = false)
        setPlaying(true)
    }

    override suspend fun pause() = serial {
        current?.takeIf { it.isPlaying }?.pause()
        setPlaying(false)
    }

    override suspend fun stop() = serial {
        releaseArmed()
        releaseCurrent()
        ticker?.cancel()
        setPlaying(false)
        state = AudioPlayerState()
    }

    override suspend fun seek(position: Duration) = serial {
        val player = current ?: error("nothing is open")
        player.seekTo(position.inWholeMilliseconds.toInt())
        state = state.copy(position = position, completed = false)
        emit(AudioEvent.Position(position))
        emit(AudioEvent.PlayheadJump(position))
    }

    override suspend fun setNext(media: AudioMedia?) = serial {
        releaseArmed()
        if (media == null) return@serial
        val next = prepare(media)
        val player = current
        if (player == null) {
            next.release()
            error("nothing is playing to follow")
        }
        player.setNextMediaPlayer(next)
        armed = next to media
        log { "armed ${uriTail(media.uri)}" }
    }

    override suspend fun setVolume(percent: Double) = serial {
        volume = (percent / 100.0).coerceIn(0.0, 1.0).toFloat()
        current?.setVolume(volume, volume)
        armed?.first?.setVolume(volume, volume)
        Unit
    }

    /** The system routes music; the device name stays the app's setting. */
    override suspend fun setAudioDevice(name: String) = serial { }

    /** Music is decoded; compressed music formats have no receiver to pass to. */
    override suspend fun setAudioPassthrough(enabled: Boolean) = serial { }

    override suspend fun setVerboseLogging(verbose: Boolean) = serial { this.verbose = verbose }

    override suspend fun dispose() {
        if (disposed) return
        withContext(dispatcher + NonCancellable) {
            mutex.withLock {
                disposed = true
                ticker?.cancel()
                releaseArmed()
                releaseCurrent()
            }
        }
        eventChannel.close()
        scope.cancel()
        thread.quitSafely()
    }

    // -- players ------------------------------------------------------------------------------------------------------

    /** A player for [media], prepared; throws with the platform's error when it cannot open it. */
    private suspend fun prepare(media: AudioMedia): MediaPlayer {
        val player = MediaPlayer()
        val ready = CompletableDeferred<Unit>()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            )
            val uri = media.uri
            when {
                uri.startsWith("/") -> player.setDataSource(uri)
                uri.startsWith("http://") || uri.startsWith("https://") -> player.setDataSource(appContext, Uri.parse(uri), media.headers)
                else -> player.setDataSource(appContext, Uri.parse(uri))
            }
            player.setVolume(volume, volume)
            player.setOnPreparedListener { ready.complete(Unit) }
            player.setOnErrorListener { _, what, extra ->
                if (!ready.isCompleted) {
                    ready.completeExceptionally(IllegalStateException("MediaPlayer could not open ${uriTail(uri)} ($what/$extra)"))
                } else {
                    failed(player, what, extra)
                }
                true
            }
            player.setOnCompletionListener { completed(it) }
            player.setOnInfoListener { mp, what, _ ->
                if (mp === current) {
                    when (what) {
                        MediaPlayer.MEDIA_INFO_BUFFERING_START -> setBuffering(true)
                        MediaPlayer.MEDIA_INFO_BUFFERING_END -> setBuffering(false)
                    }
                }
                false
            }
            player.prepareAsync()
            ready.await()
            return player
        } catch (e: Throwable) {
            player.release()
            throw if (e is Exception) e else IllegalStateException(e)
        }
    }

    private fun completed(player: MediaPlayer) {
        if (player !== current || disposed) return
        val arm = armed
        if (arm != null) {
            // The platform already started the armed player: it takes the playhead.
            armed = null
            outgoingSourcePosition = state.duration.takeIf { it > Duration.ZERO } ?: state.position
            current = arm.first
            player.release()
            takePlayhead(Duration.ZERO)
            emit(AudioEvent.PlayheadJump(Duration.ZERO))
            reportDuration(arm.first)
            log { "advanced gaplessly into ${uriTail(arm.second.uri)}" }
            emit(AudioEvent.TrackTransition(arm.second.uri))
            return
        }
        state = state.copy(completed = true, playing = false, position = state.duration.takeIf { it > Duration.ZERO } ?: state.position)
        emit(AudioEvent.Playing(false))
        emit(AudioEvent.Completed(true))
    }

    private fun failed(player: MediaPlayer, what: Int, extra: Int) {
        if (player === current) {
            setPlaying(false)
            emit(AudioEvent.Error("MediaPlayer error $what/$extra"))
        } else if (armed?.first === player) {
            Log.w(TAG, "Armed entry failed ($what/$extra); dropped")
            current?.setNextMediaPlayer(null)
            armed = null
            player.release()
        }
    }

    private fun releaseArmed() {
        val arm = armed ?: return
        armed = null
        runCatching { current?.setNextMediaPlayer(null) }
        arm.first.release()
    }

    private fun releaseCurrent() {
        current?.release()
        current = null
    }

    // -- reports ------------------------------------------------------------------------------------------------------

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                delay(POSITION_INTERVAL)
                val player = current ?: continue
                if (!player.isPlaying) continue
                val position = runCatching { player.currentPosition }.getOrNull()?.milliseconds ?: continue
                state = state.copy(position = position)
                emit(AudioEvent.Position(position))
            }
        }
    }

    private fun reportDuration(player: MediaPlayer) {
        val ms = runCatching { player.duration }.getOrDefault(-1)
        if (ms <= 0) return
        val duration = ms.milliseconds
        state = state.copy(duration = duration)
        emit(AudioEvent.DurationChanged(duration))
    }

    private fun takePlayhead(start: Duration) {
        state = state.copy(position = start, duration = Duration.ZERO, completed = false)
        emit(AudioEvent.Position(start))
    }

    private fun setPlaying(playing: Boolean) {
        if (state.playing == playing) return
        state = state.copy(playing = playing)
        emit(AudioEvent.Playing(playing))
    }

    private fun setBuffering(buffering: Boolean) {
        if (state.buffering == buffering) return
        state = state.copy(buffering = buffering)
        emit(AudioEvent.Buffering(buffering))
    }

    private fun emit(event: AudioEvent) {
        eventChannel.trySend(event)
    }

    private suspend fun <T> serial(block: suspend () -> T): T {
        check(!disposed) { "the music player is disposed" }
        return withContext(dispatcher + NonCancellable) {
            mutex.withLock {
                check(!disposed) { "the music player is disposed" }
                block()
            }
        }
    }

    private inline fun log(message: () -> String) {
        if (verbose) Log.d(TAG, message()) else Log.i(TAG, message())
    }

    private fun uriTail(uri: String): String = uri.substringBefore('?').takeLast(48)

    private companion object {
        const val TAG = "SystemAudioPlayer"
        val POSITION_INTERVAL = 500.milliseconds
    }
}
