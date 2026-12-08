package com.edde746.plezy.nova

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * What subtitle auto-sync learned, per video file and subtitle file: whether it was on, and the delay it locked on at
 * points of the film. A film opened again (resumed, or reopened after a dropped connection) with the same subtitle
 * starts with auto-sync on and the delay of where it is, at once. Stored under a hash of the two files' paths (no
 * address, no token); the 100 most recent films are kept.
 */
internal object AutoSyncMemory {
    private const val PREFS = "autosync-memory"
    private const val KEEP = 100
    private const val MAX_POINTS = 300
    private const val SAME_POINT_S = 45.0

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

    fun isOn(context: Context, key: String): Boolean = read(context, key)?.optBoolean("on") == true

    @Synchronized
    fun setOn(context: Context, key: String, on: Boolean) {
        val entry = read(context, key) ?: JSONObject()
        if (entry.optBoolean("on") == on && entry.has("on")) return
        write(context, key, entry.put("on", on))
    }

    /** The delays learned: (position s, delay ms), by position. */
    fun points(context: Context, key: String): List<Pair<Double, Int>> {
        val a = read(context, key)?.optJSONArray("p") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { it.getDouble(0) to it.getInt(1) } }
    }

    /** A delay locked on at [position]; replaces what was learned within 45 s of it. */
    @Synchronized
    fun addPoint(context: Context, key: String, position: Double, ms: Int) {
        val kept = points(context, key).filter { kotlin.math.abs(it.first - position) > SAME_POINT_S } + (position to ms)
        val a = JSONArray()
        kept.sortedBy { it.first }.takeLast(MAX_POINTS).forEach { a.put(JSONArray().put(it.first).put(it.second)) }
        write(context, key, (read(context, key) ?: JSONObject().put("on", true)).put("p", a))
    }
}
