package com.edde746.plezy.newitems

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.edde746.plezy.PlezyApplication
import com.edde746.plezy.R
import com.edde746.plezy.app.RootScreen
import com.edde746.plezy.log.Log
import com.edde746.plezy.presentation.libraries.NewItemAlert
import com.edde746.plezy.presentation.libraries.NewItemAlerts
import com.edde746.plezy.presentation.libraries.NewItemNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * SlopFlix: checks the libraries that notify about new items ([NewItemAlerts]) every 30 minutes (15 on a TV, which runs
 * on mains power) while the device has a network and its battery is not low, starting the app's core in the background when it isn't running, and posts a notification per new item on
 * the library's channel: with sound, vibrate only or silent ([NewItemNotifications]).
 */
internal class NewItemsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val application = applicationContext as PlezyApplication
        val product = withContext(Dispatchers.Main) { application.product }
        val app = withTimeoutOrNull(30.seconds) { product.root.screen.mapNotNull { (it as? RootScreen.Main)?.app }.first() }
            ?: return Result.success().also { Log.i(TAG) { "No signed-in app to check" } }
        val libraries = app.servers.libraries
        if (!libraries.hasLoaded) withTimeoutOrNull(30.seconds) { libraries.loadLibraries() }
        val notices = NewItemAlerts.check(app.servers, app.graph.data.deviceSettings)
        NewItemNotifications(applicationContext).post(notices)
        return Result.success()
    }

    companion object {
        private const val TAG = "NewItemsWorker"
        private const val WORK = "new_items"

        /** Checks while any library notifies; stops otherwise. */
        fun schedule(context: Context, on: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!on) {
                work.cancelUniqueWork(WORK)
                return
            }
            val tv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            val request = PeriodicWorkRequestBuilder<NewItemsWorker>(if (tv) 15 else 30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .build()
            work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}

/** The new-item notifications, one channel per way of telling, so each can also be changed in the system's settings. */
internal class NewItemNotifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    private fun ensureChannels() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(SOUND, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("New items").setDescription("New films and episodes, with sound").build(),
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(VIBRATE, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("New items (vibrate only)").setDescription("New films and episodes, vibrating without sound")
                .setSound(null, null).setVibrationEnabled(true).setVibrationPattern(longArrayOf(0, 250, 150, 250)).build(),
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(SILENT, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("New items (silent)").setDescription("New films and episodes, without sound or vibration")
                .setSound(null, null).setVibrationEnabled(false).build(),
        )
    }

    fun post(notices: List<NewItemNotice>) {
        if (notices.isEmpty() || !manager.areNotificationsEnabled()) return
        ensureChannels()
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(Intent.ACTION_VIEW, Uri.parse("slopflix://open")).setPackage(context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // A library that got many at once (a season, a scan of a new disk) gets one notification saying how many.
        for ((library, items) in notices.groupBy { it.library }) {
            val channel = channelFor(items.first().alert)
            val notes = if (items.size > MANY) {
                listOf(Triple("${items.size} new items in $library", items.takeLast(3).joinToString(", ") { it.title }, "$library/many"))
            } else {
                items.map { Triple(it.title, listOfNotNull(it.detail, library).joinToString(" · "), it.key) }
            }
            for ((title, text, key) in notes) {
                val notification = NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setGroup(GROUP)
                    .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                    .build()
                try {
                    manager.notify(key.hashCode(), notification)
                } catch (e: SecurityException) {
                    return
                }
            }
        }
    }

    private fun channelFor(alert: NewItemAlert) = when (alert) {
        NewItemAlert.VIBRATE -> VIBRATE
        NewItemAlert.SILENT -> SILENT
        else -> SOUND
    }

    private companion object {
        const val SOUND = "new_items_sound"
        const val VIBRATE = "new_items_vibrate"
        const val SILENT = "new_items_silent"
        const val GROUP = "new_items"
        const val MANY = 5
    }
}
