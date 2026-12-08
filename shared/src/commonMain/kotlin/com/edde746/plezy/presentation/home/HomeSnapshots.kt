package com.edde746.plezy.presentation.home

import com.edde746.plezy.log.Log
import com.edde746.plezy.model.MediaHub
import com.edde746.plezy.model.MediaItem
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What Home last showed: Continue Watching and the hubs, as fetched. */
@Serializable
internal class HomeSnapshot(
    val onDeck: List<MediaItem>,
    val hasMore: Boolean,
    val hubs: List<MediaHub>,
    val version: Int = VERSION,
) {
    companion object {
        /** Bumped when the model changes so an older snapshot is not read as this one. */
        const val VERSION = 1
    }
}

/**
 * Home's rows as last shown, one file per profile in [directory]: shown at once when the app starts, while the servers
 * are asked again ([DiscoverStore]). Only a quicker first screen; the fetched rows always replace it.
 */
class HomeSnapshots(private val directory: String) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

    private fun path(profileId: String?): Path =
        Path(directory, "home-snapshot-${(profileId ?: "default").replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")

    internal fun read(profileId: String?): HomeSnapshot? {
        val path = path(profileId)
        return try {
            if (!SystemFileSystem.exists(path)) return null
            val text = SystemFileSystem.source(path).buffered().use { it.readString() }
            json.decodeFromString(HomeSnapshot.serializer(), text).takeIf { it.version == HomeSnapshot.VERSION }
        } catch (e: Exception) {
            Log.w(TAG) { "Home snapshot not read: ${e::class.simpleName}" }
            runCatching { SystemFileSystem.delete(path, mustExist = false) }
            null
        }
    }

    internal fun write(profileId: String?, snapshot: HomeSnapshot) {
        val path = path(profileId)
        val temp = Path(directory, path.name + ".tmp")
        try {
            SystemFileSystem.createDirectories(Path(directory))
            SystemFileSystem.sink(temp).buffered().use { it.writeString(json.encodeToString(HomeSnapshot.serializer(), snapshot)) }
            SystemFileSystem.atomicMove(temp, path)
        } catch (e: Exception) {
            Log.w(TAG) { "Home snapshot not saved: ${e::class.simpleName}" }
            runCatching { SystemFileSystem.delete(temp, mustExist = false) }
        }
    }

    private companion object {
        const val TAG = "HomeSnapshots"
    }
}
