package com.edde746.plezy.webremote

import android.app.ActivityManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.edde746.plezy.PlezyApplication
import com.edde746.plezy.ProductApp
import com.edde746.plezy.app.AppSession
import com.edde746.plezy.app.RootScreen
import com.edde746.plezy.input.PlayerCommand
import com.edde746.plezy.log.Log
import com.edde746.plezy.nova.NovaPlayerEngine
import com.edde746.plezy.nova.NovaSettings
import com.edde746.plezy.playback.TrackKind
import com.edde746.plezy.presentation.player.TrackItem
import com.edde746.plezy.presentation.settings.SettingsPageId
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.settings.WebRemoteInfo
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * The diagnostic build's web remote: while its setting is on (Settings, Advanced, Web Remote:
 * [AppSettings.webRemoteEnabled]) the app serves a page on the local network ([PORTS]) that a phone's browser opens.
 * From it the user
 *
 * - changes every setting the app's settings pages show ([SettingsBridge]) ;
 * - drives the app as the remote control does (keys sent to the activity) and the playing video directly (the
 *   player's own commands: pause, seek, tracks, speed, episodes);
 * - starts and stops a diagnostic recording, watches its samples and log lines live, marks the moment a fault shows
 *   and downloads the recordings ([Diagnostics]).
 *
 * Only addresses of the local network are served ([HttpServer.isLocal]), and a change is taken only from the remote's
 * own page (a JSON request whose origin is this server), so another site open in the phone's browser can't send one.
 * There is no password: whoever is on the home network can open it while the setting is on.
 */
internal class WebRemote(private val application: PlezyApplication, private val product: ProductApp) {
    private val main = Handler(Looper.getMainLooper())
    private val diagnostics = Diagnostics(application, ::describe)
    private val settings = SettingsBridge(application)
    private val browse by lazy { BrowseBridge(product.boot.graph.http) }

    /** The update server's folder URL, kept current for the updater (a setting it reads from its own thread). */
    @Volatile
    private var updateUrl = ""
    private val updates = SelfUpdate(application, { updateUrl }, { application.platform.activity }, { app()?.player?.value != null })
    private val icons = HashMap<Int, ByteArray>()
    private val deviceSettings get() = product.boot.graph.data.deviceSettings
    private val page: ByteArray by lazy { application.assets.open("webremote/index.html").use { it.readBytes() } }

    /** The password the page asks for, or null for none; browsers that gave it hold [sessionToken] as a cookie. */
    @Volatile
    private var password: String? = null

    /** This install's secret (made once, kept in the app's files): the session token can't be worked out elsewhere. */
    private val salt: String by lazy {
        val file = java.io.File(application.filesDir, "webremote.salt")
        file.takeIf { it.exists() }?.readText()?.takeIf { it.length == 64 } ?: ByteArray(32).also(java.security.SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it) }.also(file::writeText)
    }

    /** The cookie a browser that gave [password] holds: stable across restarts, a new one with each new password. */
    private fun sessionToken(password: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest("slopflix-web|$salt|$password".toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Volatile
    private var server: HttpServer? = null
    private var port = 0

    /** Starts and stops the server with the setting, from its stored value on. */
    fun follow() {
        product.boot.graph.scope.launch { deviceSettings.observe(AppSettings.updateServerUrl).collect { updateUrl = it } }
        product.boot.graph.scope.launch {
            // A new password signs every browser out: their cookie was made from the old one.
            deviceSettings.observe(AppSettings.webRemotePassword).collect { password = it }
        }
        updates.start()
        product.boot.graph.scope.launch {
            deviceSettings.observe(AppSettings.webRemoteEnabled).collect { enabled -> if (enabled) start() else stop() }
        }
        product.boot.graph.scope.launch {
            kotlinx.coroutines.flow.combine(
                deviceSettings.observe(AppSettings.webRemoteEnabled),
                deviceSettings.observe(AppSettings.webRemoteAtBoot),
            ) { enabled, atBoot -> enabled to atBoot }.collect { (enabled, atBoot) -> WebRemoteBoot.apply(application, enabled, atBoot) }
        }
    }

    @Synchronized
    private fun start() {
        if (server != null) return
        try {
            val made = HttpServer(::handle)
            port = made.start(PORTS)
            server = made
            diagnostics.start()
            Thread({ announce(made) }, "web-remote-address").apply { isDaemon = true }.start()
            Log.i(TAG) { "web remote listening on port $port" }
        } catch (e: Exception) {
            Log.e(TAG, e) { "web remote could not start" }
        }
    }

    @Synchronized
    private fun stop() {
        val running = server ?: return
        running.stop()
        server = null
        diagnostics.stop()
        WebRemoteInfo.url.value = null
        Log.i(TAG) { "web remote stopped" }
    }

    /** Keeps the address Settings shows current while [made] listens: the network may come up later or change. */
    private fun announce(made: HttpServer) {
        while (server === made) {
            val ip = address()
            WebRemoteInfo.url.value = ip?.let { listOfNotNull("http://$it:$port", hostName(it)?.let { name -> "http://$name:$port" }).joinToString(" or ") }
            try {
                Thread.sleep(10_000)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /**
     * The name the network's DNS gives [ip] (a reverse lookup: the router's own entry for the box), or null where it
     * has none. Android boxes keep no fixed name of their own, so this is whatever the router was told.
     */
    private fun hostName(ip: String): String? = try {
        java.net.InetAddress.getByName(ip).canonicalHostName.trim().trimEnd('.').takeIf { it.isNotEmpty() && it != ip && !it.all { c -> c.isDigit() || c == '.' } }
    } catch (e: Exception) {
        null
    }

    /** This device's IPv4 address on the local network; Ethernet and Wi-Fi before anything else. */
    private fun address(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("eth") || it.name.startsWith("wlan")) 0 else 1 }
            .firstNotNullOfOrNull { network -> network.inetAddresses.toList().firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress }
    } catch (e: Exception) {
        null
    }

    /** The app's launcher icon as a PNG of [size] pixels, for the page's home screen shortcut. */
    @Synchronized
    private fun icon(size: Int): ByteArray = icons.getOrPut(size) {
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val drawable = application.packageManager.getApplicationIcon(application.packageName)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(android.graphics.Canvas(bitmap))
        java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun describe(): String {
        val memory = ActivityManager.MemoryInfo().also { application.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        return listOf(
            "SlopFlix ${application.version} build ${com.edde746.plezy.BuildConfig.DIAG_REV} (diagnostic build, ${application.packageName})",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.DISPLAY}",
            "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.HARDWARE}, ${Build.BOARD})",
            "Web remote: ${WebRemoteInfo.url.value ?: "no address yet"}",
            "ABIs: ${Build.SUPPORTED_ABIS.joinToString()}; process ${if (android.os.Process.is64Bit()) "64" else "32"}-bit",
            "CPU cores: ${Runtime.getRuntime().availableProcessors()}; RAM ${memory.totalMem shr 20} MB; Java heap limit ${Runtime.getRuntime().maxMemory() shr 20} MB",
        ).joinToString("\n")
    }

    private fun app(): AppSession? = (product.root.screen.value as? RootScreen.Main)?.app

    private fun readyApp(): AppSession = app() ?: throw IllegalStateException("SlopFlix is still starting, or nobody is signed in yet")

    /** Runs [block] on the main thread and returns its result; its exception comes back as it was thrown. */
    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask(block)
        main.post(task)
        return try {
            task.get(8, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun handle(request: Request): Response {
        // DNS rebinding: a page on another site whose name is pointed at this device would pass the origin check
        // below (its origin is its own name) and could read the logs too. This device is opened by its address or a
        // home-network name, never a public one.
        if (!isHomeHost(request.headers["host"])) return Response.error(403, "Open the web remote by this device's address")
        if (!signedIn(request) && request.path !in OPEN_PATHS) return Response.error(401, "Password needed")
        if (request.method == "POST") {
            // A change comes from the remote's own page: JSON (a form on another site can't send it) from this origin.
            val origin = request.headers["origin"]
            val host = request.headers["host"]
            if (request.headers["content-type"]?.startsWith("application/json") != true || (origin != null && origin.substringAfter("://") != host)) {
                return Response.error(403, "Not from the web remote's page")
            }
        } else if (request.method != "GET") {
            return Response.error(400, "GET or POST")
        }
        val body by lazy { if (request.body.isEmpty()) JSONObject() else JSONObject(String(request.body, Charsets.UTF_8)) }
        return try {
            when ("${request.method} ${request.path}") {
                // Never from the browser's cache: after an update the old page (its old options) kept showing.
                "GET /", "GET /index.html" -> Response(200, "text/html; charset=utf-8", page, mapOf("Cache-Control" to "no-cache, no-store, must-revalidate"))
                "GET /manifest.webmanifest" -> Response(200, "application/manifest+json", WEB_MANIFEST.toByteArray())
                "GET /icon-192.png" -> Response(200, "image/png", icon(192), mapOf("Cache-Control" to "max-age=86400"))
                "GET /icon-512.png" -> Response(200, "image/png", icon(512), mapOf("Cache-Control" to "max-age=86400"))
                "POST /api/login" -> login(body.optString("password"))
                "GET /api/update" -> Response.json(updates.json())
                "POST /api/update" -> {
                    when (body.optString("action")) {
                        "url" -> {
                            updateUrl = body.getString("url").trim()
                            runBlocking { deviceSettings.set(AppSettings.updateServerUrl, updateUrl) }
                        }
                        "check" -> updates.check()
                        "install" -> updates.install()
                        "allowReopen" -> updates.allowReopen()
                        else -> throw IllegalArgumentException("url, check, install or allowReopen")
                    }
                    Response.json(updates.json())
                }
                "GET /api/status" -> Response.json(status())
                "GET /api/samples" -> Response.json(diagnostics.samplesSince(request.query["after"]?.toLongOrNull() ?: 0))
                "GET /api/logs" -> Response.json(diagnostics.logsSince(request.query["after"]?.toLongOrNull() ?: 0, request.query["limit"]?.toIntOrNull() ?: 500))
                "GET /api/file" -> file(request.query["name"].orEmpty())
                "GET /api/bundle" -> Response(200, "application/zip", headers = mapOf("Content-Disposition" to "attachment; filename=\"slopflix-diagnostics.zip\""), stream = diagnostics::writeBundle)
                "GET /api/logcat" -> Response(200, "text/plain; charset=utf-8", diagnostics.logcat(), mapOf("Content-Disposition" to "attachment; filename=\"plezy-logcat.txt\""))
                "POST /api/record" -> ok { diagnostics.setRecording(body.getBoolean("on")) }
                "POST /api/mark" -> ok { diagnostics.mark(body.optString("text")) }
                "POST /api/clear" -> ok { diagnostics.clear() }
                "POST /api/debug" -> ok { runBlocking { deviceSettings.set(AppSettings.enableDebugLogging, body.getBoolean("on")) } }
                "GET /api/settings" -> settingsPage(request.query["page"] ?: "HUB", request.query["arg"]?.takeIf { it.isNotEmpty() })
                "POST /api/settings" -> settingsAction(body)
                "GET /api/browse/home" -> Response.json(readyApp().let { app -> browse.home(app) { onMain { app.discover.value.load() } } })
                "GET /api/browse/libraries" -> Response.json(browse.libraries(readyApp()))
                "GET /api/browse/library" -> Response.json(
                    runBlocking {
                        browse.library(
                            readyApp(), request.query.getValue("server"), request.query.getValue("id"), request.query["offset"]?.toIntOrNull() ?: 0,
                            request.query["genre"]?.takeIf { it.isNotEmpty() }, request.query["unwatched"] == "1",
                        )
                    },
                )
                "GET /api/browse/categories" -> Response.json(runBlocking { browse.categories(readyApp(), request.query.getValue("server"), request.query.getValue("id")) })
                "GET /api/browse/person" -> Response.json(runBlocking { browse.person(readyApp(), request.query.getValue("server"), request.query.getValue("id")) })
                "GET /api/browse/item" -> Response.json(runBlocking { browse.item(readyApp(), request.query.getValue("server"), request.query.getValue("id")) })
                "GET /api/browse/search" -> Response.json(runBlocking { browse.search(readyApp(), request.query["q"].orEmpty()) })
                "GET /api/img" -> image(request)
                "POST /api/browse/play" -> ok {
                    val app = readyApp()
                    val play = runBlocking { browse.playRequest(app, body.getString("server"), body.getString("id"), body.optBoolean("restart")) }
                    onMain { app.play(play) }
                }
                "GET /api/player/fileinfo" -> Response.json(fileInfo())
                "GET /api/subtitlelook" -> Response.json(subtitleLook())
                "POST /api/subtitlelook" -> {
                    val (size, position) = WebRemoteInfo.subtitleLook.value
                    val newSize = if (body.has("size")) body.getInt("size") else size + body.optInt("sizeBy")
                    val newPosition = if (body.has("position")) body.getInt("position") else position + body.optInt("positionBy")
                    WebRemoteInfo.setSubtitleLook?.invoke(newSize, newPosition)
                    Response.json(subtitleLook())
                }
                "GET /api/theme" -> Response.json(theme())
                "GET /api/player" -> Response.json(player())
                "GET /api/nova" -> Response.json(JSONObject().put("settings", NovaSettings.toJson()).put("state", NovaPlayerEngine.current?.describe()?.let { JSONObject(it) } ?: JSONObject.NULL))
                // Diagnostic build: Nova's native debug switches (`dbgs 1`, `dbga 0`...), nothing else of its shell.
                "POST /api/nova/avsh" -> {
                    val cmd = body.optString("cmd").trim()
                    if (!Regex("^dbg[a-z]{1,8} [0-9]$").matches(cmd)) Response.json(JSONObject().put("error", "only dbgX N"))
                    else {
                        com.archos.medialib.LibAvos.avsh(cmd)
                        Response.json(JSONObject().put("ran", cmd))
                    }
                }
                "POST /api/nova" -> Response.json(JSONObject().put("changed", org.json.JSONArray(NovaSettings.update(body))).put("settings", NovaSettings.toJson()))
                "POST /api/player" -> ok { playerCommand(body) }
                "GET /api/boxpicture" -> Response.json(BoxPicture.json())
                "POST /api/boxpicture" -> Response.json(BoxPicture.set(body))
                "GET /api/volume" -> Response.json(volume())
                "POST /api/volume" -> Response.json(setVolume(body))
                "POST /api/key" -> ok { key(body.getString("key")) }
                "POST /api/text" -> ok { type(body.getString("text")) }
                else -> Response.error(404, "Not found")
            }
        } catch (e: Exception) {
            Response.json(JSONObject().put("error", e.message ?: e.toString()), 400)
        }
    }

    /** Whether [request] may use the remote: no password set, or a browser that gave it (its session cookie). */
    private fun signedIn(request: Request): Boolean {
        if (password == null) return true
        val cookie = request.headers["cookie"] ?: return false
        val token = cookie.split(';').map(String::trim).firstOrNull { it.startsWith("$COOKIE=") }?.substringAfter('=') ?: return false
        return java.security.MessageDigest.isEqual(token.toByteArray(), sessionToken(password ?: return true).toByteArray())
    }

    /** The password checked (a wrong one waits a second, against guessing); right, a session cookie for this browser. */
    private fun login(typed: String): Response {
        val expected = password ?: return Response.json(JSONObject().put("ok", true))
        val match = java.security.MessageDigest.isEqual(typed.toByteArray(), expected.toByteArray())
        if (!match) {
            Thread.sleep(1000)
            return Response.json(JSONObject().put("error", "Wrong password"), 401)
        }
        val token = sessionToken(expected)
        return Response(
            200, "application/json; charset=utf-8", JSONObject().put("ok", true).toString().toByteArray(),
            mapOf("Set-Cookie" to "$COOKIE=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000"),
        )
    }

    /** A Host header that names this device on the home network: an IP address, localhost, or a local name. */
    private fun isHomeHost(header: String?): Boolean {
        val raw = (header ?: return false).trim().lowercase()
        if (raw.startsWith("[")) return raw.contains("]") // an IPv6 literal
        val host = raw.substringBefore(':')
        if (host == "localhost" || Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host)) return true
        if (!Regex("""^[a-z0-9-]+(\.[a-z0-9-]+)*$""").matches(host)) return false
        return '.' !in host || LOCAL_SUFFIXES.any { host.endsWith(it) }
    }

    private inline fun ok(block: () -> Unit): Response {
        block()
        return Response.json(JSONObject().put("ok", true))
    }

    private fun status(): JSONObject {
        val files = JSONArray()
        for (file in diagnostics.files()) files.put(JSONObject().put("name", file.name).put("size", file.length()).put("time", file.lastModified()))
        return JSONObject()
            .put("device", describe())
            .put("recording", diagnostics.recording)
            .put("debugLogging", runBlocking { deviceSettings.value(AppSettings.enableDebugLogging) })
            .put("sampleMs", Diagnostics.SAMPLE_MS)
            .put("sample", diagnostics.latestSample() ?: JSONObject.NULL)
            .put("files", files)
            .put("ready", app() != null)
    }

    private fun file(name: String): Response {
        val file = diagnostics.files().firstOrNull { it.name == name } ?: return Response.error(404, "No such file")
        diagnostics.flush()
        return Response(
            200, "text/plain; charset=utf-8", headers = mapOf("Content-Disposition" to "attachment; filename=\"${file.name}\""),
            stream = { out -> file.inputStream().use { it.copyTo(out) } },
        )
    }

    /** A poster or a still, fetched by the app from its server; the browser may keep it for a day. */
    private fun image(request: Request): Response {
        val width = (request.query["w"]?.toIntOrNull() ?: 240).coerceIn(40, 800)
        val height = (request.query["h"]?.toIntOrNull() ?: 360).coerceIn(40, 800)
        val (bytes, type) = runBlocking { browse.image(readyApp(), request.query.getValue("server"), request.query.getValue("path"), width, height) }
            ?: return Response.error(404, "No image")
        return Response(200, type, bytes, mapOf("Cache-Control" to "private, max-age=86400"))
    }

    // Settings

    private fun settingsPage(page: String, arg: String?): Response {
        val id = SettingsPageId.valueOf(page)
        var json = onMain { settings.page(readyApp(), id, arg) }
        // A page just made reads its settings first: its rows come a moment later.
        var waits = 0
        while (json.optBoolean("loading") && waits++ < 8) {
            Thread.sleep(150)
            val next = onMain { settings.page(readyApp(), id, arg) }
            // The events went out with the first reading.
            val events = json.getJSONArray("events")
            val more = next.getJSONArray("events")
            for (i in 0 until more.length()) events.put(more.get(i))
            json = next.put("events", events)
        }
        return Response.json(json)
    }

    private fun settingsAction(body: JSONObject): Response {
        val id = SettingsPageId.valueOf(body.optString("page", "HUB"))
        val arg = if (body.isNull("arg")) null else body.optString("arg").takeIf { it.isNotEmpty() }
        val error = onMain { settings.action(readyApp(), id, arg, body) }
        // The store writes and rebuilds its rows on the main thread a moment later.
        Thread.sleep(180)
        val json = onMain { settings.page(readyApp(), id, arg) }
        error?.let { json.put("error", it) }
        return Response.json(json)
    }

    // The playing video

    private fun tracks(items: List<TrackItem>): JSONArray {
        val array = JSONArray()
        for (item in items) {
            array.put(JSONObject().put("id", item.id ?: JSONObject.NULL).put("label", item.label).put("detail", item.detail ?: JSONObject.NULL).put("selected", item.selected))
        }
        return array
    }

    /** The player's subtitle search (the server's subtitle providers), as its sheet on the TV has it. */
    private fun subtitleSearchJson(search: com.edde746.plezy.presentation.player.SubtitleSearchState): JSONObject {
        val languages = JSONArray()
        for (choice in search.languages) {
            val code = (choice.command as? PlayerCommand.SearchSubtitles)?.language ?: continue
            languages.put(JSONObject().put("code", code).put("label", choice.label).put("selected", choice.selected))
        }
        val results = JSONArray()
        for (result in search.results) results.put(JSONObject().put("key", result.key).put("label", result.label).put("detail", result.detail ?: JSONObject.NULL))
        return JSONObject().put("language", search.language).put("code", search.languageCode).put("languages", languages).put("title", search.title)
            .put("searching", search.searching).put("results", results).put("downloading", search.downloading ?: JSONObject.NULL)
            .put("message", search.message ?: JSONObject.NULL)
    }

    /**
     * Everything known about the playing file: what Nova reports (the opened URL with its secrets taken out, the tracks,
     * the video and audio as decoded and as output, the decoder), and what the server
     * reports (every version, part and stream: path, size, codecs, profiles, colour, languages). The server's side goes
     * as the app's own text form ([com.edde746.plezy.model.MediaFileInfo]'s toString, which names every field), which
     * the page lays out.
     */
    private fun fileInfo(): JSONObject {
        val session = onMain { app()?.player?.value?.session } ?: return JSONObject().put("active", false)
        val json = JSONObject().put("active", true)
        val engine = NovaPlayerEngine.current?.let { nova -> nova.describe() + nova.diagProperties() }
        if (engine != null) {
            val values = JSONObject()
            for ((name, value) in engine) {
                val text = value?.toString()
                if (text.isNullOrEmpty()) continue
                values.put(name, com.edde746.plezy.log.Redactor.redact(text))
            }
            json.put("engine", values)
            val path = (engine["url"] ?: engine["path"])?.toString().orEmpty()
            json.put("delivery", if ("transcode" in path.substringBefore('?')) "Transcoding on the server" else if (path.startsWith("http")) "Direct play (streamed from the server)" else "Local file (download)")
        }
        val server = try {
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { session.loadFileInfo() } } }
        } catch (e: Exception) {
            json.put("serverError", e.message ?: e.toString())
            null
        }
        server?.let { json.put("server", com.edde746.plezy.log.Redactor.redact(it.toString())) }
        return json
    }

    private fun subtitleLook(): JSONObject {
        val (size, position) = WebRemoteInfo.subtitleLook.value
        return JSONObject().put("size", size).put("position", position).put("minSize", 10).put("maxSize", 80).put("maxPosition", 150)
    }

    /** The app's colours as it shows them now (its theme, System read as dark), so the page looks like the app. */
    private fun theme(): JSONObject {
        val app = app() ?: return JSONObject()
        val palette = app.appearance.value.theme.paletteFor(systemDark = true)
        fun css(argb: Long): String {
            val a = (argb shr 24 and 0xFF) / 255.0
            return "rgba(${argb shr 16 and 0xFF},${argb shr 8 and 0xFF},${argb and 0xFF},${Math.round(a * 1000) / 1000.0})"
        }
        return JSONObject().put("bg", css(palette.bg)).put("surface", css(palette.surface)).put("outline", css(palette.outline))
            .put("text", css(palette.text)).put("muted", css(palette.textMuted)).put("accent", css(palette.accent)).put("onAccent", css(palette.onAccent))
            .put("dark", palette.isDark)
    }

    private fun player(): JSONObject {
        val json = onMain {
            val playback = app()?.player?.value
            if (playback == null) {
                JSONObject().put("active", false)
            } else {
                val state = playback.store.state.value
                JSONObject().put("active", true).put("title", state.title).put("subtitle", state.subtitle ?: JSONObject.NULL)
                    .put("status", state.status.name).put("paused", state.paused).put("speed", state.speedLabel)
                    .put("seekable", state.seekable).put("info", state.playbackInfo != null)
                    .put("subSearch", state.subtitleSearch?.let(::subtitleSearchJson) ?: JSONObject.NULL).put("audio", tracks(state.audioTracks)).put("subs", tracks(state.subtitleTracks))
            }
        }
        val nova = NovaPlayerEngine.current
        if (json.optBoolean("active") && nova != null) {
            val d = nova.describe()
            json.put("engine", "nova")
            (d["position"] as? Double)?.let { json.put("pos", it) }
            (d["duration"] as? Double)?.let { json.put("dur", it) }
            json.put("subDelay", d["subDelay"]).put("audioDelay", d["audioDelay"])
            json.put("autoSync", WebRemoteInfo.subtitleAutoSync.value).put("autoSyncStatus", WebRemoteInfo.subtitleAutoSyncStatus.value)
                .put("autoSyncUnsupported", WebRemoteInfo.subtitleAutoSyncUnsupported.value ?: JSONObject.NULL)
            json.put("pulse", com.edde746.plezy.nova.NovaVideoView.activePulse).put("hwdec", d["decoder"]).put("vo", "nova (video plane)")
            json.put("nova", JSONObject(d))
        }
        return json
    }

    private fun playerCommand(body: JSONObject) {
        if (body.getString("cmd") == "info") return togglePlaybackInfo()
        if (body.getString("cmd") == "autoSync") {
            if (WebRemoteInfo.subtitleAutoSyncUnsupported.value != null) return
            WebRemoteInfo.subtitleAutoSync.value = body.optBoolean("value", !WebRemoteInfo.subtitleAutoSync.value)
            return
        }
        fun number() = body.getDouble("value")
        fun trackId(): Long? = if (body.isNull("value")) null else body.getLong("value")
        val command: PlayerCommand = when (val name = body.getString("cmd")) {
            "toggle" -> PlayerCommand.TogglePause
            "play" -> PlayerCommand.Play
            "pause" -> PlayerCommand.Pause
            "seekBy" -> PlayerCommand.SeekBy(number())
            "seekTo" -> PlayerCommand.SeekTo(number())
            "nextEpisode" -> PlayerCommand.NextEpisode
            "previousEpisode" -> PlayerCommand.PreviousEpisode
            "nextChapter" -> PlayerCommand.NextChapter
            "previousChapter" -> PlayerCommand.PreviousChapter
            "skipSegment" -> PlayerCommand.SkipSegment
            "audio" -> PlayerCommand.SelectTrack(TrackKind.AUDIO, trackId())
            "subtitle" -> PlayerCommand.SelectTrack(TrackKind.SUBTITLE, trackId())
            "toggleSubtitles" -> PlayerCommand.ToggleSubtitles
            "speed" -> PlayerCommand.SetSpeed(number())
            "subtitleDelay" -> PlayerCommand.AdjustSubtitleDelay(number())
            "audioDelay" -> PlayerCommand.AdjustAudioDelay(number())
            "info" -> PlayerCommand.ToggleInfo
            // The search runs at once, in the language given, for the title typed (blank: the video's own).
            "subtitleSearch" -> PlayerCommand.SearchSubtitles(body.getString("language"), body.optString("title").takeIf { it.isNotBlank() }, now = true)
            "subtitleDownload" -> PlayerCommand.DownloadSubtitle(body.getString("value"))
            else -> throw IllegalArgumentException("No such player command: $name")
        }
        onMain { (app()?.player?.value ?: throw IllegalStateException("Nothing is playing")).store.dispatch(command) }
    }

    /**
     * Turns the playback info over the video on or off. With Auto-hide Playback Info on (the default) the info shows
     * only while the player's controls do, so a toggle from the phone showed nothing: turning it on from here also
     * turns that setting off, so the info stays on screen, and shows the controls once.
     */
    private fun togglePlaybackInfo() {
        val turnedOn = onMain {
            val store = (app()?.player?.value ?: throw IllegalStateException("Nothing is playing")).store
            val wasOn = store.state.value.playbackInfo != null
            store.dispatch(PlayerCommand.ToggleInfo)
            !wasOn
        }
        if (turnedOn) {
            runBlocking { deviceSettings.set(AppSettings.autoHidePlaybackInfo, false) }
            onMain { app()?.player?.value?.store?.dispatch(PlayerCommand.ShowControls) }
        }
    }

    // The remote control

    private fun key(name: String) {
        val code = KEYS[name] ?: throw IllegalArgumentException("No such key: $name")
        onMain {
            val activity = application.platform.activity ?: throw IllegalStateException("SlopFlix isn't on screen")
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                activity.dispatchKeyEvent(
                    KeyEvent(now, now, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD),
                )
            }
        }
    }

    private val audio get() = application.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /**
     * The box's media volume. `fixed`: its HDMI output has no volume of its own; steps go to the TV or soundbar over
     * HDMI-CEC, if it takes them, and neither its level nor its mute can be read back.
     */
    private fun volume(): JSONObject = JSONObject().put("vol", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        .put("max", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).put("muted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
        .put("fixed", audio.isVolumeFixed || hdmiAtFullVolume())

    /**
     * Android holds an HDMI output at full volume when the TV or soundbar sets the level, yet [AudioManager.isVolumeFixed]
     * says false there. The output's volume behaviour isn't public, so it is told by HDMI output at the maximum: a box
     * that does set its own volume leaves the maximum at the first step down.
     */
    private fun hdmiAtFullVolume(): Boolean {
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        return outputs.any { it in HDMI_OUTPUTS } && AudioDeviceInfo.TYPE_BLUETOOTH_A2DP !in outputs &&
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) == audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    }

    /** `by`: +1/-1 steps; `mute`: toggle. Shown on the TV with the system's own volume bar. */
    private fun setVolume(body: JSONObject): JSONObject {
        val direction = when {
            body.optBoolean("mute") -> AudioManager.ADJUST_TOGGLE_MUTE
            body.optInt("by") > 0 -> AudioManager.ADJUST_RAISE
            body.optInt("by") < 0 -> AudioManager.ADJUST_LOWER
            else -> AudioManager.ADJUST_SAME
        }
        onMain { audio.adjustSuggestedStreamVolume(direction, AudioManager.STREAM_MUSIC, AudioManager.FLAG_SHOW_UI) }
        return volume()
    }

    /** Types [text] into what has the focus (a search field), as a keyboard would. */
    private fun type(text: String) {
        onMain {
            val activity = application.platform.activity ?: throw IllegalStateException("SlopFlix isn't on screen")
            val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
            if (events != null) {
                for (event in events) activity.dispatchKeyEvent(event)
            } else {
                // Characters no key makes (other scripts): the text as one event.
                @Suppress("DEPRECATION")
                activity.dispatchKeyEvent(KeyEvent(SystemClock.uptimeMillis(), text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
            }
        }
    }

    companion object {
        private const val TAG = "webremote"
        private const val COOKIE = "sf_session"
        /** What a browser without the password may still load: the page (it asks for the password) and its icons. */
        /** Outputs whose level the TV or soundbar sets; 29 is TYPE_HDMI_EARC (Android 12). */
        private val HDMI_OUTPUTS = setOf(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, 29)
        private val OPEN_PATHS = setOf("/", "/index.html", "/manifest.webmanifest", "/icon-192.png", "/icon-512.png", "/api/login")
        private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain")
        private val WEB_MANIFEST = JSONObject().put("name", "SlopFlix Web Remote").put("short_name", "SlopFlix Remote").put("start_url", "/").put("scope", "/")
            .put("display", "standalone").put("background_color", "#111418").put("theme_color", "#111418")
            .put("icons", JSONArray().put(JSONObject().put("src", "/icon-192.png").put("sizes", "192x192").put("type", "image/png"))
                .put(JSONObject().put("src", "/icon-512.png").put("sizes", "512x512").put("type", "image/png"))).toString()
        private val PORTS = 8765..8770
        private val KEYS = mapOf(
            "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN, "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT, "ok" to KeyEvent.KEYCODE_DPAD_CENTER, "back" to KeyEvent.KEYCODE_BACK,
            "menu" to KeyEvent.KEYCODE_MENU, "playpause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "stop" to KeyEvent.KEYCODE_MEDIA_STOP,
            "rewind" to KeyEvent.KEYCODE_MEDIA_REWIND, "forward" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            "next" to KeyEvent.KEYCODE_MEDIA_NEXT, "previous" to KeyEvent.KEYCODE_MEDIA_PREVIOUS, "search" to KeyEvent.KEYCODE_SEARCH,
            "delete" to KeyEvent.KEYCODE_DEL, "enter" to KeyEvent.KEYCODE_ENTER, "info" to KeyEvent.KEYCODE_INFO,
        )
    }
}
