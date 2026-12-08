package com.edde746.plezy.webremote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * The diagnostic build reopens itself after its own updater replaced it: Android ends the app to install the update and
 * tells the new copy so (`ACTION_MY_PACKAGE_REPLACED`). Only an update the app's own updater started reopens it
 * ([expect], a mark that lasts [WINDOW_MS]); a manual install leaves the device alone.
 *
 * Android 10 and later let an app in the background open a screen only when it may draw over other apps
 * ([canOpen]: Settings, Apps, Special access, Display over other apps). Without that the reopen is tried anyway (older
 * versions and some TV boxes allow it) and a notification offers it ("SlopFlix was updated: tap to open").
 */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val expected = preferences.getLong(KEY_EXPECTED_AT, 0)
        preferences.edit().remove(KEY_EXPECTED_AT).apply()
        if (expected == 0L || System.currentTimeMillis() - expected > WINDOW_MS) return
        val launch = launchIntent(context) ?: return
        try {
            context.startActivity(launch)
            Log.i(TAG, "reopened after the update (may open: ${canOpen(context)})")
        } catch (e: Exception) {
            Log.w(TAG, "could not reopen after the update", e)
        }
        if (!canOpen(context)) notify(context, launch)
    }

    private fun notify(context: Context, launch: Intent) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(context.applicationInfo.icon)
                .setContentTitle("SlopFlix was updated")
                .setContentText("Tap to open it again")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            // Notifications are off for the app: the user opens it from the launcher.
            Log.i(TAG, "no update notification: $e")
        }
    }

    companion object {
        private const val TAG = "selfupdate"
        private const val PREFERENCES = "plezy_web_remote"
        private const val KEY_EXPECTED_AT = "update_expected_at"
        private const val CHANNEL = "plezy_diag_updates"
        const val NOTIFICATION_ID = 8765

        /** An install confirmed later than this after it was started doesn't reopen the app. */
        private const val WINDOW_MS = 15 * 60 * 1000L

        /** The updater is about to hand an update to Android: the app reopens once it is installed. */
        fun expect(context: Context) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putLong(KEY_EXPECTED_AT, System.currentTimeMillis()).commit()
        }

        /** Android lets this app open its screen from the background (it may draw over other apps, or predates the rule). */
        fun canOpen(context: Context): Boolean = Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(context)

        /** The app's start screen: the TV launcher's entry on a TV, the launcher's otherwise. */
        fun launchIntent(context: Context): Intent? {
            val packages = context.packageManager
            val intent = packages.getLeanbackLaunchIntentForPackage(context.packageName) ?: packages.getLaunchIntentForPackage(context.packageName)
            return intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }
}
