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

    private fun name(profileId: String?) = "home-snapshot-${(profileId ?: "default").replace(Regex("[^A-Za-z0-9_-]"), "_")}.json"

    private fun path(profileId: String?): Path = Path(directory, name(profileId))

    /** Deletes the snapshots of profiles other than [profileIds] (removed, signed out): their Home is not shown again. */
    internal fun keepOnly(profileIds: Collection<String?>) {
        val kept = profileIds.mapTo(HashSet()) { name(it) }
        try {
            for (file in SystemFileSystem.list(Path(directory))) {
                // A snapshot being written (its .tmp) belongs to its profile.
                if (file.name.startsWith("home-snapshot-") && file.name.removeSuffix(".tmp") !in kept) SystemFileSystem.delete(file, mustExist = false)
            }
        } catch (e: Exception) {
            Log.w(TAG) { "Home snapshots not cleared: ${e::class.simpleName}" }
        }
    }

    /** What the cards don't show (cast, crew, tags) is left out: a smaller file, read sooner at the next start. */
    private fun MediaItem.forCard(): MediaItem =
        copy(roles = null, writers = null, directors = null, producers = null, countries = null, labels = null, styles = null, moods = null)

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
        val slim = HomeSnapshot(
            snapshot.onDeck.map { it.forCard() },
            snapshot.hasMore,
            snapshot.hubs.map { hub -> hub.copy(items = hub.items.map { it.forCard() }) },
        )
        try {
            SystemFileSystem.createDirectories(Path(directory))
            SystemFileSystem.sink(temp).buffered().use { it.writeString(json.encodeToString(HomeSnapshot.serializer(), slim)) }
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
