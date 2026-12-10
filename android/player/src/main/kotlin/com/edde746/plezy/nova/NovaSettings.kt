package com.edde746.plezy.nova

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Every Nova engine option, kept in SharedPreferences ("nova") and changed from the web remote ([toJson]/[update]).
 * Read at each file's open; a few apply at once to the playing file ([NovaPlayerEngine.applyLive]).
 */
object NovaSettings {
    private var prefs: SharedPreferences? = null

    /** Passthrough: -1 auto (1 when the app wants passthrough), 0 off, 1 Nova IEC, 2 system (AudioTrack encoded), 3 AC3 re-encode. */
    const val KEY_PASSTHROUGH = "passthrough"

    /** Video decoder: 0 any (hardware first), 1 software, 4 MediaCodec only. */
    const val KEY_DECODER = "decoder"

    /** Audio decoder: 0 auto, 1 FFmpeg, 2 MediaCodec. */
    const val KEY_AUDIO_DECODER = "audioDecoder"

    /** Audio output: 0 any, 1 AudioTrack, 2 OpenSL ES. */
    const val KEY_AUDIO_INTERFACE = "audioInterface"

    /** Downmix multichannel PCM to stereo. */
    const val KEY_DOWNMIX = "downmix"

    /** Max PCM channels; 0 takes the HDMI sink's report. */
    const val KEY_MAX_PCM = "maxPcmChannels"

    /** Extra HDMI encodings to claim (bitmask of 1 shl AudioFormat encoding), ORed with what the sink reports. */
    const val KEY_EXTRA_CODECS = "extraCodecs"

    /** Network stream buffer in MiB; 0 is Nova's default. */
    const val KEY_STREAM_BUFFER = "streamBufferMb"

    /** Nova's dynamic audio delay (sink latency compensation). */
    const val KEY_DYNAMIC_DELAY = "dynamicAudioDelay"

    /** Rewrite https plex.direct LAN URLs to plain http on the LAN address. */
    const val KEY_PLAIN_HTTP = "plainHttp"

    /** Subtitle codepage for non-UTF-8 text subtitles; 0 follows the locale (1250 for hr). */
    const val KEY_CODEPAGE = "codepage"

    /**
     * The frame pulse ([NovaVideoView]): 0 automatic (on for TV devices), 1 off, 2 on, drawn by the render thread,
     * 3 on, drawn from the app's own thread.
     */
    const val KEY_PULSE = "framePulse"

    /** Subtitle size scale in percent. */
    const val KEY_SUB_SCALE = "subScale"

    /** Dolby Vision: 0 auto, other values passed to CodecDiscovery.setDoViMode. */
    const val KEY_DOVI_MODE = "doviMode"

    private val defaults: Map<String, Any> = linkedMapOf(
        KEY_PASSTHROUGH to -1,
        KEY_DECODER to 0,
        KEY_AUDIO_DECODER to 1,
        KEY_AUDIO_INTERFACE to 0,
        KEY_DOWNMIX to false,
        KEY_MAX_PCM to 0,
        KEY_EXTRA_CODECS to 0,
        KEY_STREAM_BUFFER to 0,
        KEY_DYNAMIC_DELAY to true,
        KEY_PLAIN_HTTP to true,
        KEY_CODEPAGE to 0,
        KEY_PULSE to 0,
        KEY_SUB_SCALE to 100,
        KEY_DOVI_MODE to 0,
    )

    /** Notified after [update] changed something (the engine re-applies live options). */
    @Volatile var onChanged: (() -> Unit)? = null

    fun init(context: Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("nova", Context.MODE_PRIVATE)
    }

    /** Values the app's settings pushed ([applyFromApp]); they win over the local copy. */
    private val values = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** Stores a change in the app's settings (set by the app), so its menus and this stay one value. */
    @Volatile var writer: ((key: String, value: Any) -> Unit)? = null

    /** The app's settings changed: [changed] by key name. */
    fun applyFromApp(changed: Map<String, Any?>) {
        var any = false
        for ((k, v) in changed) {
            if (v == null || k !in defaults) continue
            if (values[k] != v) { values[k] = v; any = true }
            prefs?.edit()?.let { e ->
                when (v) { is Boolean -> e.putBoolean(k, v); is Int -> e.putInt(k, v); is Long -> e.putLong(k, v); is String -> e.putString(k, v) }
                e.apply()
            }
        }
        if (any) onChanged?.invoke()
    }

    private fun raw(key: String): Any? {
        values[key]?.let { return it }
        val d = defaults[key]
        val p = prefs ?: return d
        if (!p.contains(key)) return d
        return when (d) {
            is Boolean -> p.getBoolean(key, d)
            is Int -> p.getInt(key, d)
            is Long -> p.getLong(key, d)
            is String -> p.getString(key, d)
            else -> d
        }
    }

    fun int(key: String): Int = (raw(key) as? Number)?.toInt() ?: 0
    fun long(key: String): Long = (raw(key) as? Number)?.toLong() ?: 0L
    fun bool(key: String): Boolean = raw(key) as? Boolean ?: false

    /** Whether Plezy last asked for passthrough (its audio passthrough setting and the output's codecs). */
    var lastPassthrough: Boolean
        get() = prefs?.getBoolean("last_passthrough", false) ?: false
        set(value) { prefs?.edit()?.putBoolean("last_passthrough", value)?.apply() }
    fun string(key: String): String = raw(key)?.toString() ?: ""

    fun toJson(): JSONObject {
        val o = JSONObject()
        for (k in defaults.keys) o.put(k, raw(k))
        return o
    }

    /** Applies the known keys of [values]; returns the keys changed. */
    fun update(values: JSONObject): List<String> {
        val p = prefs ?: return emptyList()
        val e = p.edit()
        val changed = ArrayList<String>()
        for (k in values.keys()) {
            val d = defaults[k] ?: continue
            val typed: Any = when (d) {
                is Boolean -> values.getBoolean(k)
                is Int -> values.getInt(k)
                is Long -> values.getLong(k)
                else -> values.getString(k)
            }
            when (typed) { is Boolean -> e.putBoolean(k, typed); is Int -> e.putInt(k, typed); is Long -> e.putLong(k, typed); is String -> e.putString(k, typed) }
            this.values[k] = typed
            writer?.invoke(k, typed)
            changed += k
        }
        e.apply()
        // Said in the log, so a change made from the web remote can be seen to have arrived.
        if (changed.isNotEmpty()) android.util.Log.i("NovaSettings", "Engine options changed: ${changed.joinToString { "$it=${this.values[it]}" }}")
        if (changed.isNotEmpty()) onChanged?.invoke()
        return changed
    }
}
