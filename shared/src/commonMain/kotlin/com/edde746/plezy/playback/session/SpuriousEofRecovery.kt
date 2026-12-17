package com.edde746.plezy.playback.session

import com.edde746.plezy.log.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** How an in-place reload of the video ended. */
enum class ReloadOutcome {
    /** Refused before anything changed (live, closed, nothing playing yet), or ended by the session closing. */
    REJECTED,

    /** A newer attempt took over; its outcome is what shows. */
    SUPERSEDED,

    /** The replacement opened. */
    OPENED,

    /** It failed before the replacement opened: the previous file and its state are back. */
    FAILED,
}

/**
 * An end of file of an online on-demand file, with what tells a real end from a stream that died ([SpuriousEofRecovery]).
 * Positions in the item's time; [partEndMillis] when the open file is one of a stacked item's (it ends at its own span).
 */
data class EofReport(
    val positionMillis: Long,
    val playerDurationMillis: Long,
    val metadataDurationMillis: Long?,
    val partEndMillis: Long? = null,
    val transcoding: Boolean,
    val transportFault: Boolean,
    val fileSizeBytes: Long?,
    val fileFormat: String?,
    /** The server ended the session (an admin's stop) and no viewer action resumed it since. */
    val serverStopped: Boolean,
) {
    /**
     * The transport holds the media itself at a known size, so FFmpeg's HTTP layer would have logged an early end: a
     * sized file whose format isn't a manifest (`hls`, `dash`: their segments fail elsewhere).
     */
    val byteAddressedMedia: Boolean
        get() {
            val bytes = fileSizeBytes ?: return false
            val format = fileFormat ?: return false
            return bytes > 0 && format.split(',').none { it in MANIFEST_FORMATS }
        }

    private companion object {
        val MANIFEST_FORMATS = setOf("hls", "dash")
    }
}

/**
 * Recovery from an end of file that is a network stream dying mid-file: mpv reports that as a clean end. An end short
 * of the duration ([classifyEofSignal]) is the stream dying, unless the file is a sized direct-play one without a
 * transport fault in all of it ([EofReport.byteAddressedMedia]): FFmpeg would have logged a connection that ended short,
 * so that is the container's own end (a remux whose main tracks end before its dubs) and completes as usual.
 *
 * A dying stream reloads in place at the position ([reload]: a fresh resolve, tracks kept, nothing shown) up to
 * [MAX_ATTEMPTS] times; [PROGRESS_RESET_MILLIS] of playback past the recovery point, or another item ([resetBudget]),
 * gives the budget back. Spent or failed, playback parks ([parked]; [onParked] tells the viewer, nothing exits): the
 * viewer's play or seek, or the server coming back, [retry] without spending the budget. Parked, it also retries by
 * itself for [AUTO_RETRY_WINDOW] ([AUTO_RETRY_DELAYS] apart; [beforeAutoRetry] clears what the viewer sees), so a
 * network that went down or changed resumes the video the moment the server answers again. A session the server
 * stopped parks at once and for good: rebuilding it would open a session behind the admin's stop. The caller lets live,
 * local and in-reload ends go to their own handling first.
 */
class SpuriousEofRecovery(
    private val scope: CoroutineScope,
    private val reload: suspend (resumeAtSeconds: Double) -> ReloadOutcome,
    private val beforeAutoRetry: () -> Unit = {},
    private val onParked: () -> Unit,
) {
    private var attempts = 0
    private var baselineMillis: Long? = null
    private var resumeMillis = 0L
    private var parkedSince: TimeMark? = null
    private var autoRetries = 0
    private var autoRetry: Job? = null

    var parked: Boolean = false
        private set

    /** A fresh stream opened: no longer parked. */
    fun clearPark() {
        parked = false
        stopAutoRetry()
    }

    /** Another item: a fresh budget. */
    fun resetBudget() {
        attempts = 0
        baselineMillis = null
    }

    fun onPositionAdvanced(positionMillis: Long) {
        val baseline = baselineMillis ?: return
        if (positionMillis >= baseline + PROGRESS_RESET_MILLIS) resetBudget()
    }

    /** True when [eof] was a dying stream and is handled here (recovering, or parked); false: the video ended. */
    fun interceptEof(eof: EofReport): Boolean {
        if (parked) return true
        val signal = if (eof.partEndMillis != null) {
            classifyEofSignal(eof.positionMillis, 0, eof.partEndMillis)
        } else {
            classifyEofSignal(eof.positionMillis, eof.playerDurationMillis, eof.metadataDurationMillis)
        }
        if (signal != EofSignal.SPURIOUS) return false
        if (!eof.transportFault && !eof.transcoding && eof.byteAddressedMedia) {
            Log.i(TAG) { "end at ${eof.positionMillis} ms short of the duration with no transport fault on a sized ${eof.fileFormat} file: its own end" }
            return false
        }
        Log.w(TAG) { "the stream died at ${eof.positionMillis} ms (transport fault ${eof.transportFault}, transcoding ${eof.transcoding})" }
        onStreamDied(eof.positionMillis, eof.serverStopped)
        return true
    }

    /**
     * The stream died at [positionMillis] (an end short of the duration, or a transcode whose server session is gone):
     * it reloads there, or parks when the budget is spent or the server stopped the session ([serverStopped]). Nothing
     * while parked.
     */
    fun onStreamDied(positionMillis: Long, serverStopped: Boolean) {
        if (parked) return
        resumeMillis = positionMillis
        if (serverStopped) {
            Log.i(TAG) { "the stream died at $positionMillis ms after the server stopped the session: parked" }
            return park(autoRetry = false)
        }
        Log.w(TAG) { "recovery ${attempts + 1}/$MAX_ATTEMPTS at $positionMillis ms" }
        if (attempts >= MAX_ATTEMPTS) return park()
        attempts++
        baselineMillis = positionMillis
        scope.launch { if (reload(positionMillis / 1000.0) == ReloadOutcome.FAILED) park() }
    }

    /** Rebuilds the parked stream at [resumeAtSeconds]: the viewer's play or seek, or the server back online. */
    fun retry(resumeAtSeconds: Double) {
        autoRetry?.cancel()
        autoRetry = null
        resumeMillis = (resumeAtSeconds * 1000).toLong()
        parked = false
        scope.launch { if (reload(resumeAtSeconds) == ReloadOutcome.FAILED) park() }
    }

    private fun park(autoRetry: Boolean = true) {
        parked = true
        onParked()
        if (autoRetry) scheduleAutoRetry()
    }

    private fun scheduleAutoRetry() {
        val since = parkedSince ?: TimeSource.Monotonic.markNow().also { parkedSince = it }
        if (since.elapsedNow() >= AUTO_RETRY_WINDOW) {
            Log.w(TAG) { "the stream stayed down for ${AUTO_RETRY_WINDOW.inWholeMinutes} min: no more retries by itself" }
            return
        }
        val wait = AUTO_RETRY_DELAYS[minOf(autoRetries, AUTO_RETRY_DELAYS.lastIndex)]
        autoRetries++
        autoRetry?.cancel()
        autoRetry = scope.launch {
            delay(wait)
            if (!parked) return@launch
            Log.i(TAG) { "retry $autoRetries by itself at ${resumeMillis} ms" }
            beforeAutoRetry()
            parked = false
            if (reload(resumeMillis / 1000.0) == ReloadOutcome.FAILED) park()
        }
    }

    private fun stopAutoRetry() {
        autoRetry?.cancel()
        autoRetry = null
        parkedSince = null
        autoRetries = 0
    }

    companion object {
        const val MAX_ATTEMPTS = 2
        const val PROGRESS_RESET_MILLIS = 30_000L

        /** How long a parked stream keeps retrying by itself. */
        val AUTO_RETRY_WINDOW: Duration = 5.minutes

        /** The waits between those retries; the last repeats. */
        val AUTO_RETRY_DELAYS: List<Duration> = listOf(3.seconds, 5.seconds, 10.seconds, 15.seconds, 30.seconds)
        private const val TAG = "eof-recovery"
    }
}
