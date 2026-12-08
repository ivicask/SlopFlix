package com.edde746.plezy.nova

/**
 * Subtitle auto-sync's speech reader (libslopsync, android/player/native/autosync): SlopFlix's own FFmpeg reads a
 * stretch of the playing file's audio over its own connection and marks speech in it, one byte per 20 ms. One read at a
 * time; [abort] ends the one running.
 */
internal object SpeechReader {
    private val lock = Any()

    /** Whether the library loaded (absent from a build: auto-sync says so and stays off). */
    val available: Boolean = try {
        System.loadLibrary("slopsync")
        true
    } catch (t: Throwable) {
        Log.w("AutoSync", "Speech reader not loaded: $t")
        false
    }

    /** The speech mask of [duration] seconds from [start] of audio track [audioIndex] (0-based), or null; [info] says how it went. */
    fun read(url: String, headers: Map<String, String>, audioIndex: Int, start: Double, duration: Double, limitMs: Int): ByteArray? {
        if (!available) return null
        val lines = headers.entries.joinToString("") { (k, v) -> "$k: $v\r\n" }
        return synchronized(lock) { nativeRead(url, lines, audioIndex, start, duration, limitMs) }
    }

    fun info(): String = if (available) nativeInfo() else "speech reader not loaded"

    fun abort() { if (available) nativeAbort() }

    @JvmStatic private external fun nativeRead(url: String, headers: String, audioIndex: Int, start: Double, duration: Double, limitMs: Int): ByteArray?
    @JvmStatic private external fun nativeInfo(): String
    @JvmStatic private external fun nativeAbort()
}
