package com.edde746.plezy.webremote

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import com.edde746.plezy.BuildConfig
import com.edde746.plezy.log.Log
import com.edde746.plezy.settings.WebRemoteInfo
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SlopFlix's own updates, from a folder URL ([AppSettings.updateServerUrl]; by default the newest GitHub release).
 * The folder holds `update.json` and the APKs it names:
 *
 * ```
 * { "rev": 51, "version": "1.0.0 (build 51)", "notes": "what changed",
 *   "apks": { "armeabi-v7a": { "file": "SlopFlix-armeabi-v7a.apk", "sha256": "…", "size": 45586078 } } }
 * ```
 *
 * `rev` is the build's revision ([BuildConfig.DIAG_REV], which also raises the versionCode): a higher one is an update.
 * The check runs whenever the app comes to the screen (launch, or back from the home screen), at most once every
 * [CHECK_MINUTES] minutes, and on demand ([check]). An update found shows in Settings (Advanced) and the web remote,
 * and as an Install / Later prompt when nothing is playing; [install] downloads this device's APK, checks its size and SHA-256
 * against the file and hands it to Android's installer, which asks the user to confirm: an app can't install silently.
 * Android installs it only when it is signed with the key this build is signed with.
 */
internal class SelfUpdate(
    private val context: Context,
    private val baseUrl: () -> String,
    /** Plezy's activity when it is on screen. */
    private val activity: () -> android.app.Activity?,
    /** True while something is playing: the prompt never interrupts playback. */
    private val playing: () -> Boolean,
) {
    class Offer(val rev: Int, val version: String, val notes: String, val file: String, val sha256: String, val size: Long)

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "self-update").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    @Volatile var offer: Offer? = null
        private set

    /** What the last check or install said, for the web remote. */
    @Volatile var status: String = "Not checked yet"
        private set(value) {
            field = value
            WebRemoteInfo.updateStatus.value = value
        }

    @Volatile var busy = false
        private set

    @Volatile private var lastCheck = 0L
    /** The build the prompt is waiting to offer (it was found while something played or the app was off screen). */
    @Volatile private var promptRev = 0
    private var dialog: android.app.AlertDialog? = null

    fun start() {
        WebRemoteInfo.ownUpdates = true
        // The app is open: the note left by an update that could not reopen it has nothing more to say.
        runCatching { context.getSystemService(android.app.NotificationManager::class.java)?.cancel(UpdatedReceiver.NOTIFICATION_ID) }
        WebRemoteInfo.installUpdate = { install() }
        (context.applicationContext as android.app.Application).registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) = onScreen()
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) { if (dialog?.ownerActivity === a) dialog = null }
        })
        // The activity may already be on screen when this starts.
        worker.schedule({ onScreen() }, 15, TimeUnit.SECONDS)
    }

    /** The app came to the screen: check (throttled), or offer an update found earlier. */
    private fun onScreen() {
        if (baseUrl().isBlank()) return
        if (System.currentTimeMillis() - lastCheck >= CHECK_MINUTES * 60_000) {
            lastCheck = System.currentTimeMillis()
            worker.execute { check(announce = true) }
        } else if (promptRev != 0) {
            main.postDelayed({ prompt() }, 3000)
        }
    }

    /** Install / Later, on the TV, when nothing is playing. Main thread. */
    private fun prompt() {
        val found = offer ?: return
        if (found.rev != promptRev || busy || dialog?.isShowing == true) return
        val a = activity()
        if (a == null || a.isFinishing || a.isDestroyed || runCatching { playing() }.getOrDefault(true)) return
        val notes = if (found.notes.isNotBlank()) "\n\n${found.notes}" else ""
        dialog = android.app.AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("SlopFlix update")
            .setMessage("Build ${found.rev} is ready (this is build ${BuildConfig.DIAG_REV}).$notes")
            .setPositiveButton("Install") { _, _ -> promptRev = 0; install() }
            .setNegativeButton("Later") { _, _ -> promptRev = 0 }
            .setOnCancelListener { promptRev = 0 }
            .create().apply { setOwnerActivity(a); show(); getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.requestFocus() }
    }

    fun json(): JSONObject {
        val found = offer
        return JSONObject().put("rev", BuildConfig.DIAG_REV).put("url", baseUrl()).put("status", status).put("busy", busy)
            .put("canReopen", UpdatedReceiver.canOpen(context))
            .put("available", found?.let { JSONObject().put("rev", it.rev).put("version", it.version).put("notes", it.notes).put("sizeMb", it.size / 1048576) } ?: JSONObject.NULL)
    }

    /** Opens Android's screen where the user lets this app open itself after an update (Display over other apps). */
    fun allowReopen() {
        main.post {
            try {
                context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                status = "On the device: turn on \"Display over other apps\" for SlopFlix"
            } catch (e: Exception) {
                status = "This device has no such setting: after an update, open SlopFlix from the launcher"
            }
        }
    }

    /** Asks the server now; returns the update, or null when this build is the newest (or the check failed: [status]). */
    @Synchronized
    fun check(announce: Boolean = false): Offer? {
        val base = baseUrl().trim().trimEnd('/')
        if (base.isEmpty()) {
            status = "No update server set"
            return null
        }
        return try {
            val manifest = JSONObject(String(fetch("$base/update.json", 256 * 1024), Charsets.UTF_8))
            val rev = manifest.getInt("rev")
            val apks = manifest.getJSONObject("apks")
            val abi = Build.SUPPORTED_ABIS.firstOrNull { apks.has(it) }
            val found = if (rev > BuildConfig.DIAG_REV && abi != null) {
                val apk = apks.getJSONObject(abi)
                Offer(rev, manifest.optString("version"), manifest.optString("notes"), apk.getString("file"), apk.getString("sha256").lowercase(), apk.optLong("size"))
            } else {
                null
            }
            offer = found
            status = when {
                found != null -> "Update available: build ${found.rev} (this is build ${BuildConfig.DIAG_REV})"
                abi == null && rev > BuildConfig.DIAG_REV -> "Build $rev has no APK for this device (${Build.SUPPORTED_ABIS.joinToString()})"
                else -> "Up to date (build ${BuildConfig.DIAG_REV})"
            }
            WebRemoteInfo.update.value = found?.let { "build ${it.rev}" + if (it.notes.isNotBlank()) ": ${it.notes}" else "" }
            Log.i(TAG) { status }
            if (found != null && announce) {
                // Offered once per opening of the app; while something plays, it waits for the next one.
                promptRev = found.rev
                main.post { prompt() }
            } else if (found == null) {
                promptRev = 0
            }
            found
        } catch (e: Exception) {
            status = "Update check failed: ${e.message ?: e}"
            Log.w(TAG, e) { "update check failed" }
            null
        }
    }

    /** Downloads the update and opens Android's installer for it; progress and failures show in [status]. Any thread. */
    fun install() {
        if (busy) return
        busy = true
        worker.execute {
            try {
                status = "Checking for an update"
                val found = check() ?: return@execute
                if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
                    // Android asks once that this app may install apps; the user then starts the install again.
                    status = "Allow SlopFlix to install apps in the screen that opened on the TV, then press Install again"
                    main.post {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }
                    return@execute
                }
                val directory = File(context.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
                val apk = File(directory, "slopflix-${found.rev}.apk")
                download("${baseUrl().trim().trimEnd('/')}/${found.file}", apk, found.size)
                status = "Checking the download"
                val digest = sha256(apk)
                if (digest != found.sha256) throw IllegalStateException("the download doesn't match update.json (SHA-256 $digest)")
                val archive = context.packageManager.getPackageArchiveInfo(apk.path, 0)
                if (archive?.packageName != context.packageName) throw IllegalStateException("the file is not a SlopFlix APK (${archive?.packageName})")
                installSession(apk)
            } catch (e: Exception) {
                status = "Update failed: ${e.message ?: e}"
                Log.w(TAG, e) { "update failed" }
            } finally {
                busy = false
            }
        }
    }

    /**
     * Installs [apk] through Android's own installer (a [PackageInstaller] session this app writes and commits), never
     * through whatever app the device opens APKs with: a third-party installer (XAPK installers and the like) can't read
     * a file another app shares, and isn't needed. Android asks the user to confirm ([onStatus] opens its dialog).
     */
    private fun installSession(apk: File) {
        registerStatusReceiver()
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 26) setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                status = "Preparing the install"
                session.openWrite("slopflix.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 128 * 1024) }
                    session.fsync(out)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val callback = PendingIntent.getBroadcast(context, id, Intent(ACTION_STATUS).setPackage(context.packageName), flags)
                UpdatedReceiver.expect(context)
                session.commit(callback.intentSender)
            }
            status = "Confirm the install on the screen"
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    @Volatile private var receiverRegistered = false

    private fun registerStatusReceiver() {
        if (receiverRegistered) return
        receiverRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onStatus(intent)
        }
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(receiver, filter)
    }

    /** What the installer reports: the confirmation to show, the result. */
    private fun onStatus(intent: Intent) {
        val code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (code) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                status = "Confirm the install on the screen"
                try {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    status = "Open SlopFlix on the device and press Install again to confirm"
                    Log.w(TAG, e) { "the install confirmation could not open" }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> status = "Installed"
            PackageInstaller.STATUS_FAILURE_ABORTED -> status = "The install was cancelled"
            else -> {
                status = "Install failed: ${message ?: "status $code"}"
                Log.w(TAG) { "install failed: status $code, $message" }
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("Cache-Control", "no-cache")
        if (connection.responseCode != 200) {
            val code = connection.responseCode
            connection.disconnect()
            throw IllegalStateException("$url answered $code")
        }
        return connection
    }

    private fun fetch(url: String, limit: Int): ByteArray {
        val connection = open(url)
        try {
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size > limit) throw IllegalStateException("$url is too large")
            return bytes
        } finally {
            connection.disconnect()
        }
    }

    private fun download(url: String, to: File, size: Long) {
        val connection = open(url)
        try {
            connection.inputStream.use { input ->
                to.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        if (done > MAX_APK_BYTES) throw IllegalStateException("the download is larger than an APK should be")
                        status = "Downloading: ${done / 1048576} MB" + if (size > 0) " of ${size / 1048576} MB" else ""
                    }
                    if (size > 0 && done != size) throw IllegalStateException("the download is $done bytes, update.json says $size")
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "selfupdate"
        private const val ACTION_STATUS = "app.slopflix.INSTALL_STATUS"
        private const val CHECK_MINUTES = 30L
        private const val MAX_APK_BYTES = 300L * 1024 * 1024
    }
}
