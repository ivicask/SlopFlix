package com.edde746.plezy.presentation.libraries

import com.edde746.plezy.app.AppServers
import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.LibraryQuery
import com.edde746.plezy.model.LibrarySort
import com.edde746.plezy.model.MediaItem
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.model.MediaLibrary
import com.edde746.plezy.model.ServerId
import com.edde746.plezy.settings.AppSettings

/** SlopFlix: how a library tells about its new items. */
enum class NewItemAlert(val id: String, val label: String) {
    OFF("off", "Off"),
    SOUND("sound", "With sound"),
    VIBRATE("vibrate", "Vibrate only"),
    SILENT("silent", "Silent"),
    ;

    companion object {
        fun of(id: String?): NewItemAlert = entries.firstOrNull { it.id == id } ?: OFF
    }
}

/** One new item to notify about. */
data class NewItemNotice(
    val alert: NewItemAlert,
    val library: String,
    val title: String,
    val detail: String?,
    val key: String,
)

/**
 * SlopFlix: notifications about new items, per library ([AppSettings.newItemAlerts]). A check asks each such library's
 * server for its newest items (episodes in a show library) and reports those added after the newest one the last check
 * saw ([AppSettings.newItemSeen]); a library's first check only notes where it stands, so turning it on doesn't report
 * the whole library.
 */
object NewItemAlerts {
    private const val TAG = "NewItemAlerts"
    private const val NEWEST = 25

    fun parse(raw: String): Map<String, String> = raw.lineSequence().mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab <= 0) null else line.substring(0, tab) to line.substring(tab + 1)
    }.toMap()

    fun format(map: Map<String, String>): String = map.entries.joinToString("\n") { "${it.key}\t${it.value}" }

    fun alerts(raw: String): Map<String, NewItemAlert> =
        parse(raw).mapValues { NewItemAlert.of(it.value) }.filterValues { it != NewItemAlert.OFF }

    suspend fun set(settings: DeviceSettingsRepository, library: MediaLibrary, alert: NewItemAlert) {
        val map = parse(settings.value(AppSettings.newItemAlerts)).toMutableMap()
        if (alert == NewItemAlert.OFF) map.remove(library.globalKey) else map[library.globalKey] = alert.id
        settings.set(AppSettings.newItemAlerts, format(map))
        // Turned on again later, it starts from where the library stands then.
        if (alert == NewItemAlert.OFF) {
            val seen = parse(settings.value(AppSettings.newItemSeen)).toMutableMap()
            if (seen.remove(library.globalKey) != null) settings.set(AppSettings.newItemSeen, format(seen))
        }
    }

    /** The new items in every library that has alerts on, oldest first; notes the newest seen. */
    suspend fun check(servers: AppServers, settings: DeviceSettingsRepository): List<NewItemNotice> {
        val alerts = alerts(settings.value(AppSettings.newItemAlerts))
        if (alerts.isEmpty()) return emptyList()
        val seen = parse(settings.value(AppSettings.newItemSeen)).toMutableMap()
        val notices = ArrayList<NewItemNotice>()
        for ((key, alert) in alerts) {
            val library = servers.libraries.libraryByGlobalKey(key) ?: continue
            val client = ServerId.tryParse(library.serverId)?.let { servers.manager.client(it) } ?: continue
            val kind = if (library.kind == MediaKind.SHOW) MediaKind.EPISODE else library.kind.takeIf { it != MediaKind.UNKNOWN }
            val items = try {
                client.fetchLibraryPagedContent(library.id, LibraryQuery(kind = kind, limit = NEWEST, sort = LibrarySort("addedAt")), library.kind).items
            } catch (e: Exception) {
                Log.w(TAG) { "${library.title}: ${e.message}" }
                continue
            }
            val newest = items.mapNotNull { it.addedAt }.maxOrNull() ?: continue
            val before = seen[key]?.toLongOrNull()
            seen[key] = maxOf(newest, before ?: 0).toString()
            if (before == null) continue
            items.filter { (it.addedAt ?: 0) > before }.sortedBy { it.addedAt }.forEach { item ->
                notices += NewItemNotice(alert, library.title, heading(item), detail(item), "$key/${item.id}")
            }
        }
        settings.set(AppSettings.newItemSeen, format(seen))
        Log.i(TAG) { "Checked ${alerts.size} libraries: ${notices.size} new" }
        return notices
    }

    private fun heading(item: MediaItem): String = when (item.kind) {
        MediaKind.EPISODE -> item.grandparentTitle ?: item.title.orEmpty()
        else -> listOfNotNull(item.title, item.year?.let { "($it)" }).joinToString(" ")
    }

    private fun detail(item: MediaItem): String? = when (item.kind) {
        MediaKind.EPISODE -> {
            val number = if (item.parentIndex != null && item.index != null) "S${item.parentIndex} E${item.index}" else null
            listOfNotNull(number, item.title).joinToString(" · ").ifEmpty { null }
        }
        else -> null
    }
}
