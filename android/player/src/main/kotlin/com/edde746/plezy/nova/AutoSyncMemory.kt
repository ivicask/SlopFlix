package com.edde746.plezy.nova

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * What subtitle auto-sync learned, per video file and subtitle file: whether it was on, and the delay it locked on at
 * points of the film. A film opened again (resumed, or reopened after a dropped connection) with the same subtitle
 * starts with auto-sync on and the delay of where it is, at once. Stored under a hash of the video's path and the
 * subtitle's contents (no address, no token); the 100 most recent films are kept.
 */
internal object AutoSyncMemory {
    private const val PREFS = "autosync-memory"
    private const val KEEP = 100
    private const val MAX_POINTS = 300

    /** The path of a URL or file, without host and query: the same for a film whichever address served it. */
    fun pathOf(url: String): String = url.substringBefore('?').let { if ("://" in it) "/" + it.substringAfter("://").substringAfter('/') else it }

    fun key(video: String, subtitle: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest("${pathOf(video)}|${pathOf(subtitle)}".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(context: Context, key: String): JSONObject? = prefs(context).getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    @Synchronized
    private fun write(context: Context, key: String, entry: JSONObject) {
        val p = prefs(context)
        entry.put("t", System.currentTimeMillis())
        val edit = p.edit().putString(key, entry.toString())
        val all = p.all
        if (all.size > KEEP) {
            all.entries.sortedBy { e -> (e.value as? String)?.let { runCatching { JSONObject(it).optLong("t") }.getOrNull() } ?: 0L }
                .take(all.size - KEEP).forEach { edit.remove(it.key) }
        }
        edit.apply()
    }

    /**
     * Moves what [from] holds (a memory kept under an older key) into [to]: its delays where [to] has none within 45 s,
     * and on when either was on. [from] is then gone, so it is moved once.
     */
    @Synchronized
    fun adopt(context: Context, from: String, to: String): Boolean {
        if (from == to) return false
        val old = read(context, from) ?: return false
        val kept = points(context, to)
        val moved = points(context, from).filter { o -> kept.none { kotlin.math.abs(it.at - o.at) <= 45.0 } }
        val on = old.optBoolean("on") || isOn(context, to)
        prefs(context).edit().remove(from).apply()
        setPoints(context, to, kept + moved)
        write(context, to, read(context, to)!!.put("on", on))
        return true
    }

    /** The viewer turned it off for this film and subtitle (not just never turned on). */
    fun isOff(context: Context, key: String): Boolean = read(context, key)?.let { it.has("on") && !it.optBoolean("on") } == true

    fun isOn(context: Context, key: String): Boolean = read(context, key)?.optBoolean("on") == true

    @Synchronized
    fun setOn(context: Context, key: String, on: Boolean) {
        val entry = read(context, key) ?: JSONObject()
        if (entry.optBoolean("on") == on && entry.has("on")) return
        write(context, key, entry.put("on", on))
    }

    /** A delay learned at [at] seconds of the film; not [sure]: a likely one, shown while it was still checking. */
    class Point(val at: Double, val ms: Int, val sure: Boolean = true)

    /** The delays learned, by position. */
    fun points(context: Context, key: String): List<Point> {
        val a = read(context, key)?.optJSONArray("p") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { Point(it.getDouble(0), it.getInt(1), it.optInt(2, 1) != 0) } }
    }

    /** The delays learned, replacing those kept. */
    @Synchronized
    fun setPoints(context: Context, key: String, points: List<Point>) {
        val a = JSONArray()
        points.sortedBy { it.at }.takeLast(MAX_POINTS).forEach { a.put(JSONArray().put(it.at).put(it.ms).put(if (it.sure) 1 else 0)) }
        write(context, key, (read(context, key) ?: JSONObject().put("on", true)).put("p", a))
    }
}
