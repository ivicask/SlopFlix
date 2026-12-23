package com.edde746.plezy.webremote

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.edde746.plezy.log.Log
import com.edde746.plezy.log.LogBuffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The diagnostic build's recorder, for a fault that shows after a while and goes with a restart (stutter after 20
 * minutes): what the app would otherwise forget when it restarts.
 *
 * - Every log record ([Log], the engine's lines among them, already redacted) goes to a file of this run in `files/diag/`,
 *   which a restart keeps; the last runs' files stay until they pass [MAX_TOTAL_BYTES].
 * - Every [SAMPLE_MS] a sample is taken and written there as an `S/stats` line: the process's memory, CPU, threads and
 *   file descriptors, the garbage collector's counts, the system's free memory and thermal state, the SoC's
 *   temperatures and CPU frequencies where readable, how long the main thread kept a message waiting, and, while a
 *   video plays, Nova's dropped frames, audio underruns, A/V sync, frame rates and cache.
 * - A jump of the player's counters between two samples, a blocked main thread, a thermal status change and the system's
 *   memory pressure each write a warning line, and the web remote's Mark button writes one where the user saw it.
 *
 * The web remote reads the recent log lines ([logsSince]) and samples ([samplesSince]) from memory and downloads the
 * files ([writeBundle]).
 */
internal class Diagnostics(private val context: Context, private val describe: () -> String) {
    class Line(val seq: Long, val time: Long, val level: Char, val tag: String, val message: String)

    val directory = File(context.filesDir, "diag")
    private val started = System.currentTimeMillis()
    private val startedUptime = SystemClock.elapsedRealtime()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()
    private val lines = ArrayDeque<Line>()
    private val samples = ArrayDeque<JSONObject>()
    private var seq = 0L
    private var writer: BufferedWriter? = null
    private var written = 0L
    private var part = 0
    private var sessionName = ""
    private val preferences = context.getSharedPreferences("plezy_web_remote", Context.MODE_PRIVATE)
    private var installed = false
    private var ticks: List<java.util.concurrent.ScheduledFuture<*>> = emptyList()

    /** Log lines and samples are being written to a file ([setRecording]); kept across restarts. */
    @Volatile
    var recording = false
        private set

    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "diag-sampler").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val mainDelayMax = AtomicLong()
    private var lastCpuMs = Process.getElapsedCpuTime()
    private var lastWallMs = SystemClock.elapsedRealtime()
    private var lastCounters: Map<String, Double> = emptyMap()
    private var lastThermal = -1
    private var lastSid: String? = null
    private var sampleCount = 0

    // Nova's frame log (its native `dbgs 1` debug switch: a line per frame put on screen), read by [captureLogcat].
    private var novaDebugOn = false
    private var novaFrames = 0
    private var novaFirstWall = 0L
    private var novaLastWall = 0L
    private var novaPrevFrameMs = -1L
    private var novaDrops = 0L

    // The wall time of Nova's last log line of any kind, and how much of this sample its log was silent. Its player
    // thread logs every ~20 ms while it plays (audio writes, frames), so a silence longer than [LOG_SILENCE_MS] is
    // lines lost, not frames: logd drops a busy writer's lines while a new reader attaches (measured on the Amlogic box,
    // 0.4-2 s at each `logcat` start, the video meanwhile reaching the compositor at full rate). A gap in the frame
    // times across such a silence is not counted as dropped, and the silence is left out of the shown frame rate.
    private var novaLastLineWall = 0L
    private var novaSilentMs = 0L
    private var novaLogGap = false
    private var novaAvSumMs = 0L
    private var novaAvCount = 0
    private var novaLoadId: String? = null
    private val novaFrameLine = Regex("""_put_frame_in_sink: frame_time=(-?\d+)""")
    private val novaSyncLine = Regex("""video_sync_diag: .* diff=(-?\d+) .* sink_delay=(-?\d+)""")
    private val logStamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** The newest system log line already read ([captureLogcat]), as logcat stamps it (`MM-dd HH:mm:ss.SSS`). */
    private var logcatSince = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    /** The compositor's refusals to say when a subtitle-layer frame was shown, since the recorder started. */
    private var subtitleLayerErrors = 0

    /** Whether this app may read the kernel's memory pressure; each refused read writes an audit line to the system log. */
    private var pressureReadable = true
    private val thermalZones: List<Pair<String, File>> by lazy { findThermalZones() }
    private val cpuFreqFiles: List<File> by lazy {
        (0 until Runtime.getRuntime().availableProcessors()).map { File("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq") }.filter { it.canRead() }
    }

    /**
     * Starts following the log and sampling (the web remote was turned on): in memory, and to a file while a
     * recording runs, which one left running by the last run does again.
     */
    fun start() {
        if (!installed) {
            installed = true
            // What was logged before the recorder started.
            for (entry in LogBuffer.snapshot()) record(entry.epochMillis, entry.level.name[0], entry.tag, entry.message + (entry.error?.let { "\n$it" } ?: ""))
            val previous = Log.sink
            Log.sink = Log.Sink { level, tag, message, error ->
                previous.write(level, tag, message, error)
                if (ticks.isNotEmpty()) record(System.currentTimeMillis(), level.name[0], tag, if (error != null) "$message\n$error" else message)
            }
            context.registerComponentCallbacks(object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    if (ticks.isNotEmpty()) append('W', "diag", "System memory pressure: onTrimMemory($level)")
                }

                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                @Deprecated("Deprecated in Java")
                override fun onLowMemory() {
                    if (ticks.isNotEmpty()) append('W', "diag", "System memory pressure: onLowMemory")
                }
            })
        }
        if (ticks.isNotEmpty()) return
        ticks = listOf(
            clock.scheduleWithFixedDelay({ runCatching { sample() }.onFailure { append('W', "diag", "sample failed: $it") } }, SAMPLE_MS, SAMPLE_MS, TimeUnit.MILLISECONDS),
            clock.scheduleWithFixedDelay({ probeMainThread() }, PROBE_MS, PROBE_MS, TimeUnit.MILLISECONDS),
        )
        if (preferences.getBoolean(KEY_RECORDING, false)) setRecording(true)
    }

    /** Stops sampling and closes the recording's file (the web remote was turned off); the recording resumes with [start]. */
    fun stop() {
        for (tick in ticks) tick.cancel(false)
        ticks = emptyList()
        stopLogReader()
        synchronized(lock) { closeWriter() }
        recording = false
    }

    /**
     * Starts a recording: a new file in [directory], which begins with the device's description and what memory still
     * holds of the log and the samples from before, so a recording started once the fault shows has the minutes that
     * led to it. Stopping closes the file.
     */
    fun setRecording(on: Boolean) {
        preferences.edit().putBoolean(KEY_RECORDING, on).apply()
        synchronized(lock) {
            if (on == (writer != null)) return
            if (!on) {
                write("${stamp.format(Date())} I/diag: Recording stopped\n", flush = true)
                closeWriter()
                recording = false
                return
            }
            directory.mkdirs()
            prune()
            sessionName = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            part = 0
            openWriter()
            write("${stamp.format(Date())} I/diag: Recording started; the app started ${stamp.format(Date(started))}\n${describe()}\n--- earlier log lines and samples kept in memory ---\n", flush = false)
            val earlier = lines.map { it.time to "${stamp.format(Date(it.time))} ${it.level}/${it.tag}: ${it.message}\n" } +
                samples.map { it.optLong("t") to "${stamp.format(Date(it.optLong("t")))} S/stats: $it\n" }
            for ((_, text) in earlier.sortedBy { it.first }) write(text, flush = false)
            write("--- live from here ---\n", flush = true)
            recording = writer != null
        }
    }

    private fun closeWriter() {
        runCatching { writer?.close() }
        writer = null
    }

    /** A line the user asked for: where they saw the fault. */
    fun mark(text: String) = append('W', "MARK", text.ifBlank { "marked from the web remote" }.take(300))

    fun append(level: Char, tag: String, message: String) = record(System.currentTimeMillis(), level, tag, message)

    private fun record(time: Long, level: Char, tag: String, message: String) {
        synchronized(lock) {
            lines.addLast(Line(++seq, time, level, tag, message))
            while (lines.size > MAX_LINES) lines.removeFirst()
            write("${stamp.format(Date(time))} $level/$tag: $message\n", flush = level == 'E' || tag == "MARK")
        }
    }

    private var lastFlush = 0L

    private fun write(text: String, flush: Boolean) {
        val out = writer ?: return
        try {
            out.write(text)
            written += text.length
            // To flash at most once a minute (errors and marks at once): a flush per 5 s sample and per warning wrote
            // pages and the journal all the time a recording ran.
            val now = System.currentTimeMillis()
            if (flush || now - lastFlush >= FLUSH_MS) {
                out.flush()
                lastFlush = now
            }
            if (written > MAX_FILE_BYTES) {
                out.close()
                part++
                openWriter()
                // A recording left running stays within the limit: the oldest files go as new parts come.
                prune()
            }
        } catch (e: Exception) {
            writer = null
        }
    }

    private fun openWriter() {
        written = 0
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(File(directory, "plezy-$sessionName${if (part > 0) "-part$part" else ""}.log"), true), Charsets.UTF_8), 32 * 1024)
        } catch (e: Exception) {
            null
        }
    }

    /** The oldest files go until the rest fit [MAX_TOTAL_BYTES] and [MAX_FILES]. */
    private fun prune() {
        val files = files().toMutableList()
        while (files.size > MAX_FILES || files.sumOf { it.length() } > MAX_TOTAL_BYTES) {
            if (files.isEmpty()) break
            files.removeAt(files.lastIndex).delete()
        }
    }

    /** The log files, newest first. */
    fun files(): List<File> = directory.listFiles { file -> file.isFile && file.name.endsWith(".log") }?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun flush() {
        synchronized(lock) { runCatching { writer?.flush() } }
    }

    /** Deletes the recordings' files but the one being written. */
    fun clear() {
        val current = if (recording) "plezy-$sessionName" else "|"
        for (file in files()) if (!file.name.startsWith(current)) file.delete()
    }

    fun logsSince(after: Long, limit: Int): JSONObject {
        val picked = synchronized(lock) { lines.filter { it.seq > after }.takeLast(limit) }
        val array = JSONArray()
        for (line in picked) array.put(JSONObject().put("seq", line.seq).put("t", line.time).put("l", line.level.toString()).put("tag", line.tag).put("m", line.message))
        return JSONObject().put("lines", array).put("last", synchronized(lock) { seq })
    }

    fun samplesSince(after: Long): JSONArray {
        val picked = synchronized(lock) { samples.filter { it.optLong("t") > after } }
        return JSONArray(picked)
    }

    fun latestSample(): JSONObject? = synchronized(lock) { samples.lastOrNull() }

    /** A zip of every log file, this process's logcat and the device's description. */
    fun writeBundle(out: OutputStream) {
        flush()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("device.txt"))
            zip.write(describe().toByteArray())
            zip.closeEntry()
            for (file in files()) {
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("logcat.txt"))
            zip.write(logcat())
            zip.closeEntry()
        }
    }

    /** What logcat shows this app: its own process's lines, the media framework's about it among them. */
    fun logcat(): ByteArray = try {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "20000").redirectErrorStream(true).start()
        val bytes = process.inputStream.use { it.readBytes() }
        process.destroy()
        bytes
    } catch (e: Exception) {
        "logcat could not be read: $e".toByteArray()
    }

    private fun probeMainThread() {
        val posted = SystemClock.uptimeMillis()
        main.post {
            val delay = SystemClock.uptimeMillis() - posted
            if (delay > mainDelayMax.get()) mainDelayMax.set(delay)
            if (delay > MAIN_BLOCKED_MS) append('W', "diag", "Main thread blocked for $delay ms")
        }
    }

    private fun sample() {
        val now = System.currentTimeMillis()
        val json = JSONObject().put("t", now).put("up", (SystemClock.elapsedRealtime() - startedUptime) / 1000)

        // The process.
        val status = procStatus()
        status["VmRSS"]?.let { json.put("rssMb", it / 1024) }
        status["VmHWM"]?.let { json.put("rssPeakMb", it / 1024) }
        status["VmSwap"]?.let { json.put("swapMb", it / 1024) }
        status["Threads"]?.let { json.put("threads", it) }
        val runtime = Runtime.getRuntime()
        json.put("javaMb", (runtime.totalMemory() - runtime.freeMemory()) shr 20)
        json.put("javaMaxMb", runtime.maxMemory() shr 20)
        json.put("nativeMb", Debug.getNativeHeapAllocatedSize() shr 20)
        File("/proc/self/fd").list()?.let { names ->
            json.put("fds", names.size)
            // What the open files are, every sixth sample: a count that climbs names its kind.
            if (sampleCount++ % 6 == 0) fileKinds(names)?.let { json.put("fdKinds", it) }
        }
        Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()?.let { json.put("gcCount", it) }
        Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull()?.let { json.put("gcMs", it) }
        Debug.getRuntimeStat("art.gc.blocking-gc-count")?.toLongOrNull()?.let { json.put("gcBlocking", it) }
        val cpu = Process.getElapsedCpuTime()
        val wall = SystemClock.elapsedRealtime()
        val cores = Runtime.getRuntime().availableProcessors()
        json.put("cores", cores)
        if (wall > lastWallMs) {
            val ofOneCore = (cpu - lastCpuMs) * 100.0 / (wall - lastWallMs)
            json.put("cpuPct", Math.round(ofOneCore * 10) / 10.0)
            // The same as a share of the whole box: all cores busy is 100.
            json.put("appCpuPct", Math.round(ofOneCore / cores * 10) / 10.0)
        }
        boxCpuPercent()?.let { json.put("boxCpuPct", it) }
        lastCpuMs = cpu
        lastWallMs = wall
        json.put("mainDelayMs", mainDelayMax.getAndSet(0))

        // The system.
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        json.put("sysFreeMb", memory.availMem shr 20).put("sysLowMem", memory.lowMemory)
        json.put("sysTotalMb", memory.totalMem shr 20).put("sysUsedMb", (memory.totalMem - memory.availMem) shr 20)
        // The box's swap (zram on TV boxes): memory squeezed out of RAM, which costs CPU to bring back.
        val meminfo = procMeminfo()
        val swapTotal = meminfo["SwapTotal"]
        val swapFree = meminfo["SwapFree"]
        if (swapTotal != null && swapFree != null && swapTotal > 0) json.put("swapTotalMb", swapTotal / 1024).put("swapUsedMb", (swapTotal - swapFree) / 1024)
        memoryPressure()?.let { json.put("memPressure", it) }

        // This process's warnings from the system log: kept in the recording (the box's own log rotates within
        // minutes), and the subtitle layer's compositor errors counted.
        captureLogcat(json)
        if (Build.VERSION.SDK_INT >= 29) {
            val power = context.getSystemService(PowerManager::class.java)
            val thermal = power.currentThermalStatus
            json.put("thermal", thermal)
            if (thermal != lastThermal) {
                if (lastThermal >= 0) append('W', "diag", "Thermal status changed: $lastThermal -> $thermal (0 none, 1 light, 2 moderate, 3 severe, 4 critical)")
                lastThermal = thermal
            }
            // No getThermalHeadroom: asked every sample, Android 14's thermal service keeps adding polls of its own (on an
            // Amlogic box without a skin sensor hundreds of failed reads a second, most of a core in system_server).
        }
        val temps = JSONObject()
        for ((type, file) in thermalZones) readLong(file)?.let { temps.put(type, if (it > 1000) it / 1000.0 else it.toDouble()) }
        if (temps.length() > 0) json.put("temps", temps)
        val freqs = cpuFreqFiles.mapNotNull { readLong(it)?.div(1000) }
        if (freqs.isNotEmpty()) json.put("cpuMhz", JSONArray(freqs))

        // The subtitle fonts, where the renderer maps them from their files (a font it reads whole shows in nativeMb instead).
        fontMappings()?.let { (count, kb) -> json.put("fontMaps", count).put("fontMapKb", kb) }

        // Frame rate switching: what the playback asked for and what the display shows now.
        try {
            val now = com.edde746.plezy.output.DeviceOutput.display(context)?.current
            val st = com.edde746.plezy.output.OutputStatus
            JSONObject().apply {
                now?.let { put("screenHz", it.refreshRate).put("screen", "${it.width}x${it.height}") }
                st.matching?.let { put("matching", it) }
                st.wanted?.let { put("wantHz", it.refreshRate) }
                st.fps?.let { put("fps", it) }
                put("result", st.result)
                // The box's AI-SR level: it applies it to video lower than the screen (by height alone).
                BoxPicture.aisrLevel()?.let { put("aisr", it) }
            }.let { json.put("output", it) }
        } catch (_: Exception) {}

        // The playback.
        val nova = com.edde746.plezy.nova.NovaPlayerEngine.current?.diagProperties()?.takeIf { it.isNotEmpty() }?.let { novaStats(it) }
        val stats = nova
        if (stats != null) {
            val player = JSONObject()
            for ((name, value) in stats) {
                if (value == null) continue
                val number = value.toDoubleOrNull()
                if (number != null && number.isFinite()) player.put(name, number) else player.put(name, value)
            }
            json.put("player", player)
            val counters = COUNTERS.mapNotNull { name -> stats[name]?.toDoubleOrNull()?.let { name to it } }.toMap()
            val jumps = counters.mapNotNull { (name, value) ->
                val before = lastCounters[name] ?: return@mapNotNull null
                val delta = value - before
                json.put("d:$name", delta)
                if (delta >= JUMP_THRESHOLD) "$name +${delta.toLong()}" else null
            }
            if (jumps.isNotEmpty()) {
                append('W', "diag", "Frames lost in the last ${SAMPLE_MS / 1000} s at ${stats["time-pos"]} s: ${jumps.joinToString()} (avsync ${stats["avsync"]}, cache ${stats["demuxer-cache-duration"]} s, rss ${json.opt("rssMb")} MB, cpu ${json.opt("cpuPct")} %)")
            }
            lastCounters = counters
            val sid = stats["sid"]
            if (lastSid != null && sid != lastSid) {
                append('W', "diag", "Subtitle track changed: $lastSid -> $sid (codec ${stats["current-tracks/sub/codec"]}); native ${json.opt("nativeMb")} MB, rss ${json.opt("rssMb")} MB, font maps ${json.opt("fontMaps")} / ${json.opt("fontMapKb")} kB")
            }
            lastSid = sid
        } else {
            lastSid = null
            lastCounters = emptyMap()
        }

        synchronized(lock) {
            samples.addLast(json)
            while (samples.size > MAX_SAMPLES) samples.removeFirst()
            write("${stamp.format(Date(now))} S/stats: $json\n", flush = false)
        }
    }

    /** `/proc/self/status` values in kB (or a count), by key. */
    private fun procStatus(): Map<String, Long> = try {
        File("/proc/self/status").readLines().mapNotNull { line ->
            val key = line.substringBefore(':')
            if (key !in STATUS_KEYS) null else line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()?.let { key to it }
        }.toMap()
    } catch (e: Exception) {
        emptyMap()
    }

    /** `/proc/meminfo` values in kB, by key; empty where it can't be read. */
    private fun procMeminfo(): Map<String, Long> = try {
        File("/proc/meminfo").readLines().mapNotNull { line ->
            line.substringAfter(':', "").trim().substringBefore(' ').toLongOrNull()?.let { line.substringBefore(':') to it }
        }.toMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private var lastBoxCpu: Pair<Long, Long>? = null

    /** The whole box's CPU use since the last sample, in percent of all cores (`/proc/stat`); null where apps may not read it. */
    private fun boxCpuPercent(): Double? = try {
        val fields = File("/proc/stat").useLines { it.first() }.split(' ').filter { it.isNotEmpty() }.drop(1).map { it.toLong() }
        val total = fields.sum()
        val idle = fields[3] + fields.getOrElse(4) { 0 }
        val before = lastBoxCpu
        lastBoxCpu = total to idle
        if (before == null || total <= before.first) null else Math.round((1 - (idle - before.second).toDouble() / (total - before.first)) * 1000) / 10.0
    } catch (e: Exception) {
        null
    }

    /** How much of the last 10 s something waited for memory, in percent (the kernel's pressure stall figure); null where unreadable. */
    private fun memoryPressure(): Double? = if (!pressureReadable) null else try {
        File("/proc/pressure/memory").readLines().firstOrNull { it.startsWith("some") }?.substringAfter("avg10=")?.substringBefore(' ')?.toDoubleOrNull()
    } catch (e: Exception) {
        pressureReadable = false
        null
    }

    /** How many mappings of the subtitle font files the process holds, and their resident size in kB; null where unreadable. */
    private fun fontMappings(): Pair<Int, Long>? = try {
        var count = 0
        var kb = 0L
        var inFont = false
        File("/proc/self/smaps").forEachLine { line ->
            if (line.isNotEmpty() && (line[0].isDigit() || line[0] in 'a'..'f') && '-' in line.substringBefore(' ')) {
                inFont = "subtitle-fonts" in line
                if (inFont) count++
            } else if (inFont && line.startsWith("Rss:")) {
                kb += line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0
            }
        }
        count to kb
    } catch (e: Exception) {
        null
    }

    /** The open file descriptors [names] counted by what they point at (sockets, pipes, graphics buffers, files by place). */
    private fun fileKinds(names: Array<String>): JSONObject? = try {
        val counts = HashMap<String, Int>()
        for (name in names) {
            val target = try { android.system.Os.readlink("/proc/self/fd/$name") } catch (e: Exception) { "unreadable" }
            val kind = when {
                target.startsWith("socket:") -> "network sockets"
                target.startsWith("pipe:") -> "pipes"
                target.startsWith("anon_inode:") -> when (val what = target.substringAfter(':').trim('[', ']')) {
                    "eventfd", "eventpoll", "timerfd", "signalfd" -> "event and timer handles"
                    "dmabuf", "sync_file" -> "graphics and video buffers"
                    else -> "other handles ($what)"
                }
                target.startsWith("/dmabuf") -> "graphics and video buffers"
                target.startsWith("/dev/ashmem") || target.startsWith("/memfd") -> "shared memory"
                target.startsWith("/dev/") -> "devices (${target.substringAfter("/dev/").substringBefore('/')})"
                ".apk" in target -> "the app's own package"
                "subtitle-fonts" in target -> "subtitle fonts"
                "/databases/" in target || target.endsWith(".db") || target.endsWith("-wal") || target.endsWith("-shm") -> "databases"
                "/cache/" in target -> "cache files"
                target.startsWith("/data/") -> "app data files"
                target.startsWith("/system") || target.startsWith("/apex") || target.startsWith("/vendor") || target.startsWith("/product") -> "system files"
                else -> "other"
            }
            counts[kind] = (counts[kind] ?: 0) + 1
        }
        JSONObject().also { json -> counts.entries.sortedByDescending { it.value }.forEach { json.put(it.key, it.value) } }
    } catch (e: Exception) {
        null
    }

    /**
     * Reads this process's system log lines written since the last sample: the subtitle layer's compositor errors
     * (`eglGetFrameTimestampsANDROID ... EGL_BAD_ACCESS`: the compositor no longer knows when one of its frames was
     * shown) are counted into [json] (`subErr`, `subErrTotal`) and warned about when they climb; the graphics, codec
     * and audio warnings are copied into the recording as `logcat` lines.
     */
    /** [props] with what Nova's frame log and audio output tell since the last sample, under the diagnostics' names. */
    private fun novaStats(props: Map<String, String?>): Map<String, String?> {
        val out = LinkedHashMap(props)
        val load = props["nova-load-id"]
        if (load != novaLoadId) {
            novaLoadId = load
            novaDrops = 0
            novaPrevFrameMs = -1
            novaLastLineWall = 0
            novaLogGap = false
        }
        out["frame-drop-count"] = novaDrops.toString()
        val span = novaLastWall - novaFirstWall - novaSilentMs
        out["estimated-vf-fps"] = if (novaFrames > 1 && span > 0) ((novaFrames - 1) * 1000.0 / span).toString() else "0"
        novaSilentMs = 0
        if (novaAvCount > 0) out["avsync"] = (novaAvSumMs.toDouble() / novaAvCount / 1000.0).toString()
        try {
            com.archos.medialib.LibAvos.currentAudioTrack()?.let { out["audio-underruns"] = it.underrunCount.toString() }
        } catch (_: Throwable) {}
        novaFrames = 0
        novaAvSumMs = 0
        novaAvCount = 0
        return out
    }

    // The system log as it comes ([ensureLogReader]): one logcat left running, its lines queued for each sample.
    private val logLines = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile private var logReader: java.lang.Process? = null
    private var logReaderDebug: Boolean? = null

    /**
     * Keeps one logcat reading this process's lines as they are written, with Nova's at debug level when [debug]. A
     * `logcat -d -T <time>` at every sample made the log daemon search its whole buffer for the new lines, the longer the
     * fuller it got, and while it searched Nova's line for each frame waited: its video thread woke up to 90 ms late and
     * skipped 1–3 frames at every sample (a TV box, 24 fps). A reader left running is handed each line as it comes.
     */
    private fun ensureLogReader(debug: Boolean) {
        val running = logReader
        val alive = running != null && try { running.exitValue(); false } catch (_: IllegalThreadStateException) { true }
        if (alive && logReaderDebug == debug) return
        running?.destroy()
        logReaderDebug = debug
        val process = try {
            ProcessBuilder(
                "logcat", "-v", "threadtime", "-T", logcatSince, "--pid=${Process.myPid()}", "*:W", "Choreographer:I",
                // Nova's native player: its decisions (decoder, passthrough, audio route) at debug level when debug logging is on.
                if (debug) "avos_player:D" else "avos_player:W",
                "libavos:I",
            ).redirectErrorStream(true).start()
        } catch (e: Exception) {
            logReader = null
            return
        }
        logReader = process
        Thread({
            try {
                process.inputStream.bufferedReader().forEachLine { if (logLines.size < MAX_QUEUED_LOG_LINES) logLines.add(it) }
            } catch (_: Exception) {}
        }, "diag-logcat").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private fun stopLogReader() {
        logReader?.destroy()
        logReader = null
        logReaderDebug = null
        logLines.clear()
    }

    private fun captureLogcat(json: JSONObject) {
        // Nova has no frame counters: its frame log (a line per frame, heavy) stands in for them, only while Debug
        // logging is on or a recording runs; off again after.
        val wantNovaDebug = recording || com.edde746.plezy.log.Log.minLevel == com.edde746.plezy.log.Log.Level.DEBUG
        if (wantNovaDebug != novaDebugOn && com.edde746.plezy.nova.NovaPlayerEngine.current != null) {
            try {
                com.archos.medialib.LibAvos.avsh(if (wantNovaDebug) "dbgs 1" else "dbgs 0")
                novaDebugOn = wantNovaDebug
            } catch (_: Throwable) {}
        }
        val fps = com.edde746.plezy.nova.NovaPlayerEngine.current?.diagProperties()?.get("container-fps")?.toDoubleOrNull()
        val frameMs = if (fps != null && fps > 1) 1000.0 / fps else 41.7
        ensureLogReader(novaDebugOn || com.edde746.plezy.log.Log.minLevel == com.edde746.plezy.log.Log.Level.DEBUG)
        val lines = ArrayList<String>(logLines.size)
        while (true) lines += logLines.poll() ?: break
        var errors = 0
        var newest = logcatSince
        for (line in lines) {
            if (line.length < 33 || !line[0].isDigit()) continue
            val stamp = line.substring(0, 18)
            if (stamp <= logcatSince) continue
            if (stamp > newest) newest = stamp
            if ("eglGetFrameTimestamps" in line) {
                errors++
                continue
            }
            if ("avc:" in line) continue
            if ("avos_player" in line) {
                val lineWall = try { logStamp.parse(stamp)?.time ?: 0L } catch (_: Exception) { 0L }
                if (lineWall > 0) {
                    val quiet = lineWall - novaLastLineWall
                    if (novaLastLineWall > 0 && quiet > LOG_SILENCE_MS) {
                        // The frames' lines in the silence were lost: the next frame gap is not counted.
                        novaLogGap = true
                        if (novaFrames > 0) novaSilentMs += quiet
                    }
                    novaLastLineWall = lineWall
                }
                novaFrameLine.find(line)?.let { m ->
                    val t = m.groupValues[1].toLong()
                    val wall = lineWall
                    if (novaFrames == 0) novaFirstWall = wall
                    novaFrames++
                    novaLastWall = wall
                    val prev = novaPrevFrameMs
                    // A gap of more than 1.5 frames is frames not shown; a jump back or of over a second is a seek.
                    // Across a silence of the log the frames' lines were lost, not the frames.
                    val lost = novaLogGap
                    novaLogGap = false
                    if (!lost && prev >= 0 && t > prev && t - prev < 1000) {
                        val missing = Math.round((t - prev) / frameMs) - 1
                        if ((t - prev) > frameMs * 1.5 && missing > 0) novaDrops += missing
                    }
                    novaPrevFrameMs = t
                    continue
                }
                novaSyncLine.find(line)?.let { m ->
                    novaAvSumMs += m.groupValues[1].toLong() - m.groupValues[2].toLong()
                    novaAvCount++
                    continue
                }
                if ("video_sched_diag" in line || "waiting for audio sync" in line || "audiotrack_write" in line ||
                    "skipping compress filter" in line || "audio_time_apply" in line
                ) continue
            }
            val body = line.substring(31).trim()
            if (SYSTEM_TAGS.any { body.startsWith(it) }) append('L', "logcat", body.take(400))
        }
        logcatSince = newest
        subtitleLayerErrors += errors
        json.put("subErr", errors).put("subErrTotal", subtitleLayerErrors)
        if (errors >= SUBTITLE_LAYER_WARN) {
            append('W', "diag", "Subtitle layer falling behind: $errors compositor frame-timestamp errors in the last ${SAMPLE_MS / 1000} s ($subtitleLayerErrors since the recorder started)")
        }
    }

    private fun readLong(file: File): Long? = try {
        file.readText().trim().toLongOrNull()
    } catch (e: Exception) {
        null
    }

    /** The thermal zones this app may read (many devices allow none), as type to its temp file. */
    private fun findThermalZones(): List<Pair<String, File>> = (0 until 24).mapNotNull { index ->
        val zone = File("/sys/class/thermal/thermal_zone$index")
        val temp = File(zone, "temp")
        if (readLong(temp) == null) return@mapNotNull null
        val type = try { File(zone, "type").readText().trim() } catch (e: Exception) { "zone$index" }
        "$type#$index" to temp
    }

    companion object {
        const val SAMPLE_MS = 5_000L

        /** The longest a recorded line waits in memory before it is written. */
        private const val FLUSH_MS = 60_000L

        /** The most log lines kept between two samples (a sample late or skipped). */
        private const val MAX_QUEUED_LOG_LINES = 20_000

        /** A silence of Nova's log longer than this is lines lost (see [novaSilentMs]); it logs every ~20 ms as it plays. */
        private const val LOG_SILENCE_MS = 250L
        private const val PROBE_MS = 500L
        private const val MAIN_BLOCKED_MS = 700L
        private const val MAX_LINES = 5_000
        private const val MAX_SAMPLES = 2_880 // 4 hours
        private const val MAX_FILE_BYTES = 24L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 96L * 1024 * 1024
        private const val MAX_FILES = 12

        /** Compositor errors in one sample that are worth a warning line. */
        private const val SUBTITLE_LAYER_WARN = 3

        /** The system log tags (as `<level> <tag>`) copied into the recording: graphics, composition, codecs and audio. */
        private val SYSTEM_TAGS = listOf(
            "E libEGL", "W libEGL", "E Surface", "W Surface", "E BufferQueue", "W BufferQueue", "E BLASTBufferQueue", "W BLASTBufferQueue",
            "E SurfaceFlinger", "W SurfaceFlinger", "E Codec2", "W Codec2", "E CCodec", "W CCodec", "E MediaCodec", "W MediaCodec",
            "E AudioTrack", "W AudioTrack", "E OpenGLRenderer", "W OpenGLRenderer", "I Choreographer", "W Choreographer",
            "D avos_player", "I avos_player", "W avos_player", "E avos_player", "I libavos", "W libavos", "E libavos",
        )
        private const val KEY_RECORDING = "recording"

        /** A counter's rise between two samples that is logged as lost frames. */
        private const val JUMP_THRESHOLD = 5.0
        private val STATUS_KEYS = setOf("VmRSS", "VmHWM", "VmSwap", "Threads")
        private val COUNTERS = listOf("frame-drop-count", "decoder-frame-drop-count", "vo-delayed-frame-count", "mistimed-frame-count", "audio-underruns")
    }
}
