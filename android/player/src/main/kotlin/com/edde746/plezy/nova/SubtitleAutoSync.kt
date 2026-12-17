package com.edde746.plezy.nova

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Experimental subtitle auto-sync: compares speech in the film's audio with the subtitle file's line times and steers
 * the subtitle delay while the film plays.
 *
 * How, without knowing what is said: only *when* people talk. A minute of dialogue has its own rhythm of talk and
 * pauses, and the subtitle lines' times have the same one; the matcher slides one over the other to where they agree.
 *
 * The audio is read at the playhead ([SpeechReader], its own connection): two minutes first (and after a seek), then
 * a minute every 30 s until sure, every 90 s after; a high-bitrate film gives shorter stretches, read at a held-back
 * rate. Each read scores every hypothesis "the subtitles' times t show at r·t + b": r among the usual
 * frame-rate mix-ups (subtitles timed for 25 fps on a 23.976 fps film...), b the offset within ±60 s; speech and
 * subtitle lines are ±1 per 100 ms and the score is their agreement. The last 3 reads' scores are summed: subtitles
 * made for another cut are off by different amounts scene by scene, so older reads would hold it back. Sure: the best
 * stands out (z ≥ 5, ahead by 1.5 standard deviations of any hypothesis giving a delay here more than 1 s away), or
 * the same delay here won 3 fits in a row (2 to follow a change once locked). Then refined at 20 ms, and the delay it
 * gives at the playhead, p − (p − b)/r, goes to the player every 2 s. Tested against real audio on a stepped and a
 * synced subtitle file and their deliberately broken copies (shifted, PAL-drifted).
 *
 * Everything it does goes to the log under AutoSync: each read's time, CPU, memory and bytes, and each fit.
 */
internal class SubtitleAutoSync(
    private val url: String,
    private val headers: Map<String, String>,
    private val audioIndex: Int,
    private val subtitlePath: String,
    /** Delays learned before for this film and subtitle ([AutoSyncMemory]). */
    remembered: List<AutoSyncMemory.Point>,
    /** The delays learned, whenever they change, to remember. */
    private val save: (List<AutoSyncMemory.Point>) -> Unit,
    private val position: () -> Double,
    private val playing: () -> Boolean,
    /** The delay to show the subtitles with, ms, positive later; null: none (the viewer's own). */
    private val apply: (Int?) -> Unit,
    private val status: (String) -> Unit,
) {
    @Volatile private var stopped = false
    private val thread = Thread({ run() }, "subtitle-autosync")

    fun start() { thread.start() }

    fun stop() {
        stopped = true
        SpeechReader.abort()
        thread.interrupt()
    }

    /** One read: where, its speech mask, and its agreement with every hypothesis (ratio × offset). */
    private class Window(val start: Double, val mask: ByteArray, val scores: Array<DoubleArray>) {
        val length get() = mask.size * FRAME_S
        /** How clearly this read alone picks a hypothesis; below [MIN_READ_Z] it heard no usable talk. */
        val ownZ: Double = run {
            var n = 0; var mean = 0.0; var m2 = 0.0; var best = Double.NEGATIVE_INFINITY
            for (row in scores) for (v in row) { n++; val d = v - mean; mean += d / n; m2 += d * (v - mean); if (v > best) best = v }
            val sd = sqrt(m2 / n)
            if (sd > 1e-9) (best - mean) / sd else 0.0
        }
    }

    /** One fit: the best hypothesis of the last reads and how clearly it won. */
    private class Pick(val r: Double, val b: Double, val z: Double, val margin: Double)

    private lateinit var cueMask: ByteArray        // the subtitle file's lines, 1 per 20 ms of its own time
    private lateinit var cueStarts: DoubleArray
    private val windows = ArrayList<Window>()
    private var model: Pair<Double, Double>? = null  // r, b
    private var applied: Int? = null
    private val recent = ArrayList<Pick>()
    private var reads = 0
    private val memory = remembered.toMutableList()
    private var lastSurePos: Double? = null
    /** Sure once; before that, a likely delay ([fit]) is shown while it keeps checking. */
    private var locked = false

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        try {
            if (!SpeechReader.available) return say("Speech reader missing from this build")
            val cues = parseCues(File(subtitlePath))
            if (cues.size < 6) return say("Too few lines in the subtitle file (${cues.size})")
            buildCueMask(cues)
            Log.i(TAG, "Started: ${cues.size} lines, ${File(subtitlePath).extension} file, audio track ${audioIndex + 1}")
            if (memory.isNotEmpty()) {
                Log.i(TAG, "Remembered ${memory.size} delays for this film and subtitle: " + memory.joinToString { "${it.at.roundToInt()} s ${it.ms} ms" + if (it.sure) "" else " (likely)" })
                say("Remembered (${memory.size} points), listening…")
            } else {
                say("Listening…")
            }
            var lastRead = 0L
            var lastSteer = 0L
            var lastPos = Double.NaN
            var lastTick = 0L
            while (!stopped) {
                val now = SystemClock.elapsedRealtime()
                // A seek: what was heard before says nothing about here (subtitles for another cut are off scene by
                // scene), and waiting out the interval left the old delay up for a minute and a half. Listened to at once.
                // Not a skip of 10 or 30 s: that stays inside what was heard, and each would start a 2-minute read.
                val here = position()
                if (!lastPos.isNaN() && (here < lastPos - SEEK_S || here > lastPos + (now - lastTick) / 1000.0 * 3.0 + SEEK_S)) {
                    Log.i(TAG, "Seek from ${lastPos.roundToInt()} s to ${here.roundToInt()} s: listening here at once")
                    windows.clear()
                    recent.clear()
                    lastRead = 0L
                }
                lastPos = here
                lastTick = now
                val every = if (!locked) UNSURE_EVERY_MS else SURE_EVERY_MS
                if (playing() && (lastRead == 0L || now - lastRead >= every)) {
                    lastRead = now
                    readAt(position())
                }
                if (now - lastSteer >= STEER_MS) {
                    lastSteer = now
                    steer()
                }
                Thread.sleep(500)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            Log.w(TAG, "Stopped by an error: $t")
            say("Stopped: ${t.message ?: t}")
        } finally {
            Log.i(TAG, "Stopped after $reads reads")
        }
    }

    private fun say(text: String) {
        Log.d(TAG, "Status: $text")
        status(text)
    }

    // ---- Reading the audio ----

    private fun readAt(at: Double) {
        // The first read takes 2 minutes from just before the playhead (the file is all there, ahead too): one read
        // is then usually enough for a likely delay. Later ones a minute at the playhead.
        val first = windows.isEmpty()
        val start = maxOf(0.0, if (first) at - 15.0 else at)
        val length = if (first) FIRST_WINDOW_S else WINDOW_S
        if (windows.any { abs(it.start - start) < 20.0 }) return
        val heap0 = Debug.getNativeHeapAllocatedSize()
        val cpu0 = Debug.threadCpuTimeNanos()
        val t0 = SystemClock.elapsedRealtime()
        val mask = SpeechReader.read(url, headers, audioIndex, start, length, READ_LIMIT_MS)
        val wall = SystemClock.elapsedRealtime() - t0
        val cpu = (Debug.threadCpuTimeNanos() - cpu0) / 1_000_000
        val heap = (Debug.getNativeHeapAllocatedSize() - heap0) / 1024
        val rt = Runtime.getRuntime()
        Log.d(TAG, "Read ${start.roundToInt()} s +${length.toInt()} s: ${if (mask != null) "ok" else "failed"} in $wall ms, CPU $cpu ms, " +
            "native heap ${if (heap >= 0) "+" else ""}$heap KB (now ${Debug.getNativeHeapAllocatedSize() / 1048576} MB), " +
            "app heap ${(rt.totalMemory() - rt.freeMemory()) / 1048576} MB; ${SpeechReader.info()}")
        if (stopped) return
        if (mask == null) Log.w(TAG, "Read failed: ${SpeechReader.info()}")
        if (mask == null) return say("Audio read failed: ${SpeechReader.info().substringAfter("error ").take(60)}")
        val cpuFit0 = Debug.threadCpuTimeNanos()
        windows += Window(start, mask, scoresOf(start, mask)).also { Log.d(TAG, "Read alone: z ${String.format(java.util.Locale.ROOT, "%.1f", it.ownZ)}" + if (it.ownZ < MIN_READ_Z) ", no usable talk: left out" else "") }
        // Only the last reads count: subtitles made for another cut are off by different amounts scene by scene.
        while (windows.size > RECENT_READS) windows.removeAt(0)
        reads++
        fit(at)
        Log.d(TAG, "Scoring and fit took ${(Debug.threadCpuTimeNanos() - cpuFit0) / 1_000_000} ms CPU (read $reads)")
    }

    // ---- Matching ----

    private fun cueAt(fileSeconds: Double): Int {
        val i = (fileSeconds / FRAME_S).toInt()
        return if (fileSeconds >= 0 && i < cueMask.size && cueMask[i].toInt() != 0) 1 else -1
    }

    /** One read's agreement, per 100 ms, with every hypothesis. */
    private fun scoresOf(start: Double, mask: ByteArray): Array<DoubleArray> {
        val per = (BIN_S / FRAME_S).roundToInt()
        val bins = mask.size / per
        val speech = IntArray(bins) { k ->
            var n = 0
            for (f in k * per until (k + 1) * per) if (mask[f].toInt() != 0) n++
            if (n * 2 >= per) 1 else -1
        }
        val scores = Array(RATIOS.size) { DoubleArray(SHIFTS) }
        for ((i, r) in RATIOS.withIndex()) {
            val row = scores[i]
            for (j in 0 until SHIFTS) {
                val b = shift(j)
                var sum = 0
                for (k in 0 until bins) {
                    val v = start + (k + 0.5) * BIN_S
                    sum += speech[k] * cueAt((v - b) / r)
                }
                row[j] = sum.toDouble()
            }
        }
        return scores
    }

    private fun shift(j: Int) = -MAX_SHIFT_S + j * BIN_S

    private fun delayAt(p: Double, r: Double, b: Double) = p - (p - b) / r

    private fun fit(p: Double) {
        // A read without usable talk adds no evidence: the fit would rest on the same reads as the last one and agree
        // with it by itself, which once counted as "steady" and locked a +141 s delay heard from music alone.
        if (windows.last().ownZ < MIN_READ_Z) {
            Log.d(TAG, "Fit at ${p.roundToInt()} s skipped: nothing new heard")
            if (!locked) say("Listening… (little talk here)")
            return
        }
        // Reads without usable talk (titles, music, silence) only add noise to the sum: left out (the last read
        // stands in when none has talk). On real audio this halved the wait after a quiet stretch.
        val used = windows.filter { it.ownZ >= MIN_READ_Z }.ifEmpty { listOf(windows.last()) }
        val scores = Array(RATIOS.size) { i -> DoubleArray(SHIFTS) { j -> used.sumOf { it.scores[i][j] } } }
        var n = 0
        var mean = 0.0
        var m2 = 0.0
        var bestI = 0
        var bestJ = 0
        for (i in RATIOS.indices) for (j in 0 until SHIFTS) {
            val s = scores[i][j]
            n++
            val d = s - mean
            mean += d / n
            m2 += d * (s - mean)
            if (s > scores[bestI][bestJ]) { bestI = i; bestJ = j }
        }
        val sd = sqrt(m2 / n).coerceAtLeast(1e-9)
        val r = RATIOS[bestI]
        val b = shift(bestJ)
        val best = scores[bestI][bestJ]
        val delay = delayAt(p, r, b)
        // The best hypothesis that would show the subtitles here more than a second away from the best one's.
        var rival = Double.NEGATIVE_INFINITY
        var rivalDelay = 0.0
        for (i in RATIOS.indices) for (j in 0 until SHIFTS) {
            val d = delayAt(p, RATIOS[i], shift(j))
            if (abs(d - delay) > 1.0 && scores[i][j] > rival) { rival = scores[i][j]; rivalDelay = d }
        }
        val z = (best - mean) / sd
        val margin = (best - rival) / sd
        val lines = cueStarts.count { t -> val v = r * t + b; used.any { v >= it.start && v < it.start + it.length } }
        // Sure: a clear winner, or the same delay here (within 0.3 s) won the last fits, 3 of them before the first
        // lock, 2 to follow a change after it.
        recent += Pick(r, b, z, margin)
        if (recent.size > 3) recent.removeAt(0)
        fun agree(n: Int, minZ: Double, minMargin: Double): Boolean {
            if (recent.size < n) return false
            val last = recent.takeLast(n)
            val ds = last.map { delayAt(p, it.r, it.b) }
            return ds.max() - ds.min() <= 0.3 && last.all { it.z >= minZ && it.margin >= minMargin }
        }
        val steady = if (!locked) agree(3, 3.0, 0.5) else agree(2, 2.5, 0.2)
        // After the first lock a strong fit (z ≥ 4, well ahead) is enough on its own to follow a step: it was waiting
        // for z 5 while the delay stood 3.6 s off for minutes on a subtitle re-timed scene by scene.
        val strong = locked && z >= FOLLOW_Z && margin >= MIN_MARGIN
        // Once locked, a jump far from the delay in use (more than BIG_JUMP_S here) needs a clear winner: agreeing fits
        // and a strong one follow the steps of a re-timed subtitle, not a leap across minutes.
        val current = model?.let { delayAt(p, it.first, it.second) }
        val leap = locked && current != null && abs(delay - current) > BIG_JUMP_S
        val clear = z >= MIN_Z && margin >= MIN_MARGIN
        val sure = lines >= MIN_LINES && (clear || (!leap && (strong || steady)))
        if (leap && !sure && (strong || steady)) Log.d(TAG, "A jump of ${fmt(delay - current!!)} s held back: not a clear winner")
        Log.d(TAG, "Fit at ${p.roundToInt()} s: ratio ${RATIO_NAMES[bestI]}, offset ${fmt(b)} s -> delay here ${fmt(delay)} s; " +
            "z ${String.format(java.util.Locale.ROOT, "%.1f", z)}, margin ${String.format(java.util.Locale.ROOT, "%.1f", margin)} (next best ${fmt(rivalDelay)} s), $lines lines heard; ${if (sure) (if (steady) "sure (steady)" else "sure") else "not sure"}")
        // Before the first lock, a clear enough best (z ≥ 2.5, ahead by 0.8) is shown at once as likely: tested on
        // real audio (2-minute reads every 20 s of an episode, two subtitles), it showed as many as z ≥ 3 / 0.4 with
        // fewer wrong, and caught the last talk before the credits that z ≥ 3 left unsynced.
        val likely = !locked && lines >= MIN_LINES && z >= LIKELY_Z && margin >= LIKELY_MARGIN
        if (!sure) {
            if (likely) {
                model = r to refine(r, b)
                Log.i(TAG, "Likely: ${fmt(delay)} s, checking")
                // Kept too, as likely, so a film left before it was sure reopens with it: the newest likely one here
                // (a wrong guess doesn't stay), and a sure delay replaces it.
                if (memory.none { it.sure && abs(it.at - p) <= SAME_POINT_S }) {
                    val ms = (delayAt(p, r, model!!.second) * 1000).roundToInt()
                    memory.removeAll { abs(it.at - p) <= SAME_POINT_S }
                    memory += AutoSyncMemory.Point(p, ms, sure = false)
                    save(memory.toList())
                }
            } else if (!locked) {
                // No number while unsure: a guess from a stretch without talk looks like a wrong delay.
                say(if (lines < MIN_LINES) "Listening… (little talk here, $lines lines)" else "Listening… (not sure yet, read $reads)")
            }
            return
        }
        locked = true
        val fine = refine(r, b)
        model = r to fine
        lastSurePos = p
        val lockedMs = (delayAt(p, r, fine) * 1000).roundToInt()
        // Likely delays around here that the sure fit puts more than a second elsewhere were wrong guesses.
        memory.removeAll {
            abs(it.at - p) <= SAME_POINT_S ||
                (!it.sure && abs(it.at - p) <= 300.0 && abs(it.ms - delayAt(it.at, r, fine) * 1000) > 1000)
        }
        memory += AutoSyncMemory.Point(p, lockedMs, sure = true)
        save(memory.toList())
        Log.i(TAG, "Model: subtitle time t shows at ${RATIO_NAMES[bestI]}·t ${fmt(fine)} s (refined from ${fmt(b)} s)")
    }

    /** The offset at 20 ms within ±0.2 s of [b], scored on every read's speech frames. */
    private fun refine(r: Double, b: Double): Double {
        var bestB = b
        var bestScore = Int.MIN_VALUE
        var step = -10
        while (step <= 10) {
            val bb = b + step * FRAME_S
            var sum = 0
            for (w in windows) for (f in w.mask.indices) {
                val v = w.start + (f + 0.5) * FRAME_S
                sum += (if (w.mask[f].toInt() != 0) 1 else -1) * cueAt((v - bb) / r)
            }
            if (sum > bestScore) { bestScore = sum; bestB = bb }
            step++
        }
        return bestB
    }

    /**
     * The delay for the playhead: the live fit while it was sure within 2 minutes of here; else what was learned
     * within 90 s of here (resumed, sought, or a part whose step the live fit hasn't followed yet); else the live fit.
     */
    private fun steer() {
        val p = position()
        val live = model
        val fresh = live != null && lastSurePos.let { it != null && abs(p - it) <= 120.0 }
        val near = memory.minByOrNull { abs(it.at - p) }?.takeIf { abs(it.at - p) <= 90.0 }
        val (ms, how) = when {
            fresh -> (delayAt(p, live!!.first, live.second) * 1000).roundToInt() to "live"
            near != null -> near.ms to (if (near.sure) "remembered" else "likely")
            // Far from where the fit was last sure: its delay there, held. A speed ratio carried on past the evidence
            // drifted the delay the wrong way.
            live != null -> (delayAt(lastSurePos ?: p, live.first, live.second) * 1000).roundToInt() to "live"
            // No fit yet and nothing learned near here: the nearest delay learned elsewhere in the film beats none
            // (a subtitle that is off is usually off by about the same all along). Shown as likely until a fit.
            else -> memory.filter { it.sure }.ifEmpty { memory }.minByOrNull { abs(it.at - p) }?.let { it.ms to "likely" } ?: return
        }
        val last = applied
        if (last != null && abs(ms - last) < MIN_STEP_MS) return
        applied = ms
        apply(ms)
        val r = if (how == "live") live!!.first else 1.0
        val ratio = RATIO_NAMES[RATIOS.indices.first { RATIOS[it] == r }]
        say("Delay ${fmt(ms / 1000.0)} s" + (if (r != 1.0) " (fps $ratio)" else "") +
            if (how == "remembered") " (remembered)" else if (how == "likely" || !locked) " (likely, checking)" else "")
        // Small follow-up steps (a drift followed) only with Debug logging; the first and big changes always.
        val line = "Applied ${ms} ms at ${p.roundToInt()} s, $how" + if (last != null) " (was $last ms)" else ""
        if (last == null || abs(ms - last) >= 500) Log.i(TAG, line) else Log.d(TAG, line)
    }

    // ---- The subtitle file ----

    private class Cue(val start: Double, val end: Double)

    private fun buildCueMask(cues: List<Cue>) {
        val end = cues.maxOf { it.end } + 1.0
        cueMask = ByteArray((end / FRAME_S).toInt() + 1)
        for (c in cues) {
            val a = (c.start / FRAME_S).toInt().coerceAtLeast(0)
            val z = (c.end / FRAME_S).toInt().coerceAtMost(cueMask.size - 1)
            for (i in a..z) cueMask[i] = 1
        }
        cueStarts = DoubleArray(cues.size) { cues[it].start }
    }

    /** SRT, WebVTT and ASS/SSA lines; lines of only sound notes ([door closes], ♪ ...) and empty ones left out. */
    private fun parseCues(file: File): List<Cue> {
        val bytes = file.readBytes()
        fun bom(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it].toInt() and 0xFF == b[it] }
        // UTF-16 by its mark (as Windows tools save it); else UTF-8, where another codepage's letters come out wrong
        // but the times, all this needs, are plain digits.
        val text = when {
            bom(0xFF, 0xFE) -> String(bytes, Charsets.UTF_16LE)
            bom(0xFE, 0xFF) -> String(bytes, Charsets.UTF_16BE)
            else -> String(bytes, Charsets.UTF_8)
        }.removePrefix("\uFEFF")
        val out = ArrayList<Cue>()
        val ass = text.contains("[Events]")
        if (ass) {
            for (line in text.lineSequence()) {
                if (!line.startsWith("Dialogue:")) continue
                val parts = line.substringAfter(':').split(',', limit = 10)
                if (parts.size < 10) continue
                val a = assTime(parts[1].trim()) ?: continue
                val z = assTime(parts[2].trim()) ?: continue
                if (spoken(parts[9].replace(ASS_OVERRIDE, "").replace("\\N", " "))) out += Cue(a, z)
            }
        } else {
            val blocks = text.replace("\r", "").split(BLANK_LINE)
            for (block in blocks) {
                val lines = block.lines()
                val at = lines.indexOfFirst { "-->" in it }
                if (at < 0) continue
                val (l, r) = lines[at].split("-->", limit = 2)
                val a = srtTime(l.trim()) ?: continue
                val z = srtTime(r.trim().substringBefore(' ')) ?: continue
                if (spoken(lines.drop(at + 1).joinToString(" "))) out += Cue(a, z)
            }
        }
        return out.filter { it.end > it.start }.sortedBy { it.start }
    }

    private fun spoken(raw: String): Boolean {
        val t = raw.replace(TAG_MARKUP, "").replace(SOUND_NOTE, "").replace("♪", "").replace("♫", "").trim()
        return t.any { it.isLetterOrDigit() }
    }

    private fun srtTime(s: String): Double? {
        val m = SRT_TIME.find(s) ?: return null
        val (h, mi, se, ms) = m.destructured
        return (h.ifEmpty { "0" }.toInt() * 3600 + mi.toInt() * 60 + se.toInt()) + ms.padEnd(3, '0').toInt() / 1000.0
    }

    private fun assTime(s: String): Double? {
        val m = ASS_TIME.find(s) ?: return null
        val (h, mi, se, frac) = m.destructured
        return h.toInt() * 3600 + mi.toInt() * 60 + se.toInt() + frac.toInt() / (if (frac.length == 2) 100.0 else if (frac.length == 1) 10.0 else 1000.0)
    }

    companion object {
        private const val TAG = "AutoSync"
        private const val FRAME_S = 0.02
        private const val BIN_S = 0.1
        private const val WINDOW_S = 60.0
        private const val READ_LIMIT_MS = 70_000
        private const val SAME_POINT_S = 45.0
        private const val SEEK_S = 45.0
        private val ASS_OVERRIDE = Regex("""\{[^}]*\}""")
        private val BLANK_LINE = Regex("\n\\s*\n")
        private val TAG_MARKUP = Regex("<[^>]*>")
        private val SOUND_NOTE = Regex("""\[[^\]]*\]|\([^)]*\)""")
        private val SRT_TIME = Regex("""^(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})$""")
        private val ASS_TIME = Regex("""^(\d+):(\d{1,2}):(\d{1,2})[.](\d{1,3})$""")
        private const val MAX_SHIFT_S = 60.0
        private val SHIFTS = (2 * MAX_SHIFT_S / BIN_S).roundToInt() + 1
        private const val UNSURE_EVERY_MS = 30_000L
        private const val MIN_READ_Z = 2.0
        private const val FIRST_WINDOW_S = 120.0
        private const val LIKELY_Z = 2.5
        private const val LIKELY_MARGIN = 0.8
        private const val SURE_EVERY_MS = 90_000L
        private const val RECENT_READS = 3
        private const val STEER_MS = 2_000L
        private const val MIN_STEP_MS = 40
        private const val MIN_Z = 5.0
        private const val FOLLOW_Z = 4.0
        private const val MIN_MARGIN = 1.5
        private const val MIN_LINES = 6
        /** Past this (s) from the delay in use, a locked fit moves only on a clear winner. */
        private const val BIG_JUMP_S = 10.0
        private val RATIOS = doubleArrayOf(1.0, 25 / 23.976, 23.976 / 25, 25 / 24.0, 24 / 25.0, 24 / 23.976, 23.976 / 24)
        private val RATIO_NAMES = arrayOf("1", "25/23.976", "23.976/25", "25/24", "24/25", "24/23.976", "23.976/24")

        private fun fmt(s: Double) = (if (s >= 0) "+" else "−") + String.format(java.util.Locale.ROOT, "%.2f", abs(s))
    }
}
