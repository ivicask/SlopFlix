package com.edde746.plezy.webremote

import com.edde746.plezy.log.Log
import org.json.JSONObject

/**
 * The picture processing of an Amlogic box (its maker's settings app hides it): AI-SR, the chip's upscaling of video
 * below the output's resolution, AI-PQ, its picture tuning by scene, and AI Color, each Off (0) to High (3), and the
 * AI-SR demo, the picture split with AI-SR on one side only. Set through the vendor's SystemControl service with its
 * own client (`droidlogic.software.core`, a `uses-library` that is not required): the box's policy lets apps call it.
 * Each change is saved by the service, so it stays after a restart, as the settings app's own does. Nothing on other
 * devices: [json] says unsupported. Firmware may keep the service to system apps (Homatics' of December 2026 does): the
 * client is there but reaches nothing, and [json] says blocked.
 */
internal object BoxPicture {
    private const val TAG = "BoxPicture"

    /** The demo's module in SystemControl's PQ module demo calls (the settings app's AI-SR demo switch). */
    private const val DEMO_AISR = 1

    private val manager: Any? by lazy {
        try {
            Class.forName("com.droidlogic.app.SystemControlManager").getMethod("getInstance").invoke(null)
        } catch (e: Throwable) {
            Log.i(TAG) { "no Amlogic picture controls: $e" }
            null
        }
    }

    /** Set once the service didn't answer: [aisrLevel], asked with every diagnostics sample, then leaves it alone. */
    @Volatile private var blocked = false

    /** Whether the service answers; asked anew each time the page asks. */
    private fun reachable(): Boolean = (call("GetAisrMode") is Int).also { blocked = !it }

    private fun call(name: String, vararg args: Int): Any? {
        val m = manager ?: return null
        return try {
            m.javaClass.getMethod(name, *Array(args.size) { Int::class.javaPrimitiveType!! }).invoke(m, *args.toTypedArray())
        } catch (e: Throwable) {
            Log.w(TAG) { "$name failed: ${e.cause ?: e}" }
            null
        }
    }

    private fun has(name: String): Boolean = call(name) as? Boolean ?: false

    /** The AI-SR level the box applies now (0 off to 3 high), or null without the controls. */
    fun aisrLevel(): Int? = if (manager == null || blocked) null else (call("GetAisrMode") as? Int).also { blocked = it == null }

    fun json(): JSONObject {
        if (manager == null) return JSONObject().put("supported", false)
        if (!reachable()) return JSONObject().put("supported", false).put("blocked", true)
        return JSONObject()
            .put("supported", true)
            .put("hasAisr", has("hasAisrFunc"))
            .put("hasAipq", has("hasAipqFunc"))
            .put("hasAicolor", has("hasAiColorFunc"))
            .put("aisr", call("GetAisrMode") ?: JSONObject.NULL)
            .put("aipq", call("GetAipqMode") ?: JSONObject.NULL)
            .put("aicolor", call("GetAiColor") ?: JSONObject.NULL)
            .put("demo", (call("GetPQModuleDemoState", DEMO_AISR) as? Int)?.let { it == 1 } ?: JSONObject.NULL)
    }

    /** Sets what [body] names (aisr, aipq, aicolor: 0 to 3; demo: true or false) and returns the state after. */
    fun set(body: JSONObject): JSONObject {
        if (manager == null) throw IllegalStateException("This device has no Amlogic picture controls")
        if (!reachable()) throw IllegalStateException("This box's firmware doesn't let apps change its AI picture settings")
        fun level(key: String) = body.getInt(key).also { require(it in 0..3) { "$key: 0 to 3" } }
        if (body.has("aisr")) call("SetAisrMode", level("aisr"), 1).also { Log.i(TAG) { "AI-SR ${body.getInt("aisr")}: $it" } }
        if (body.has("aipq")) call("SetAipqMode", level("aipq"), 1).also { Log.i(TAG) { "AI-PQ ${body.getInt("aipq")}: $it" } }
        if (body.has("aicolor")) call("SetAiColor", level("aicolor"), 1).also { Log.i(TAG) { "AI Color ${body.getInt("aicolor")}: $it" } }
        if (body.has("demo")) call("SetPQModuleDemoState", DEMO_AISR, if (body.getBoolean("demo")) 1 else 0).also { Log.i(TAG) { "AI-SR demo ${body.getBoolean("demo")}: $it" } }
        return json()
    }
}
