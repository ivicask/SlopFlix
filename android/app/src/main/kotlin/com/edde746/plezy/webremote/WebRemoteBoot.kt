package com.edde746.plezy.webremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.edde746.plezy.log.Log

/**
 * Diagnostic build: the web remote at boot. While both Web Remote and "Web Remote at boot" are on, [WebRemoteBootReceiver]
 * is enabled: booting starts the app's process, whose [WebRemote] starts the server from the stored setting, and
 * [WebRemoteService] keeps that process in the foreground so Android doesn't freeze or kill the server.
 */
internal object WebRemoteBoot {
    private const val TAG = "WebRemoteBoot"

    /** Called whenever either setting changes. */
    fun apply(context: Context, enabled: Boolean, atBoot: Boolean) {
        val on = enabled && atBoot
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, WebRemoteBootReceiver::class.java),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        val service = Intent(context, WebRemoteService::class.java)
        try {
            if (on) context.startForegroundService(service) else context.stopService(service)
        } catch (e: Exception) {
            Log.w(TAG, e) { "web remote service not ${if (on) "started" else "stopped"}" }
        }
        Log.i(TAG) { "web remote at boot: $on" }
    }
}

class WebRemoteBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i("WebRemoteBoot") { "boot: starting the web remote (${intent.action})" }
        try {
            context.startForegroundService(Intent(context, WebRemoteService::class.java))
        } catch (e: Exception) {
            Log.w("WebRemoteBoot", e) { "web remote service not started at boot" }
        }
    }
}

/** Keeps the app's process (and with it the web remote's server) running while the app is in the background. */
class WebRemoteService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Web Remote", NotificationManager.IMPORTANCE_MIN))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("SlopFlix web remote")
            .setContentText("Running on port 8765")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID, notification)
        }
        return START_STICKY
    }

    private companion object {
        const val CHANNEL = "web_remote"
        const val ID = 8765
    }
}
