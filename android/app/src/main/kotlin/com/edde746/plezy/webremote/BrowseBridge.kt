package com.edde746.plezy.webremote

import com.edde746.plezy.app.AppSession
import com.edde746.plezy.backend.MediaBackend
import com.edde746.plezy.model.LibraryFilter
import com.edde746.plezy.model.LibraryQuery
import com.edde746.plezy.model.MediaFilterField
import com.edde746.plezy.model.MediaHub
import com.edde746.plezy.model.MediaItem
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.model.ServerId
import com.edde746.plezy.playback.session.PlayRequest
import com.edde746.plezy.presentation.home.DiscoverLoad
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.time.Duration

/**
 * The servers' content for the web remote's Browse tab, read where the app's own screens read it: the home screen's
 * Continue Watching and hubs ([AppSession.discover]), the libraries ([com.edde746.plezy.servers.LibrariesStore]), and a
 * server's client ([MediaBackend]) for a library's titles and genres, a title's seasons and episodes, and search. A play
 * goes through [AppSession.play], as a play on the TV does, so the player opens on the TV.
 *
 * Artwork is fetched by the app and passed on ([image]): the server's address and token stay on the device.
 * The suspending calls run on the web server's thread; [play]'s last step is the caller's, on the main thread.
 */
internal class BrowseBridge(private val http: HttpClient) {
    /** Continue Watching and the home screen's hubs, as the home screen has them now. */
    fun home(app: AppSession, loadIfNeeded: () -> Unit): JSONObject {
        val state = app.discover.value.state.value
        if (state.onDeckLoad == DiscoverLoad.INITIAL) loadIfNeeded()
        val rows = JSONArray()
        if (state.onDeck.isNotEmpty()) rows.put(JSONObject().put("title", "Continue Watching").put("items", items(state.onDeck)))
        for (hub in state.hubs) if (hub.items.isNotEmpty()) rows.put(hubJson(hub))
        return JSONObject().put("rows", rows).put("loading", state.isLoading || state.areHubsLoading).put("error", state.error ?: JSONObject.NULL)
    }

    fun libraries(app: AppSession): JSONObject {
        val array = JSONArray()
        for (library in app.servers.libraries.state.value.libraries) {
            if (library.hidden || library.serverId == null) continue
            array.put(
                JSONObject().put("server", library.serverId).put("id", library.id).put("title", library.title)
                    .put("kind", library.kind.id).put("serverName", library.serverName ?: JSONObject.NULL),
            )
        }
        return JSONObject().put("libraries", array)
    }

    /** One page of a library's titles, optionally of one genre or the unwatched ones, and on its first page its hubs. */
    suspend fun library(app: AppSession, server: String, id: String, offset: Int, genre: String?, unwatched: Boolean): JSONObject {
        val client = client(app, server)
        val kind = app.servers.libraries.state.value.libraries.firstOrNull { it.serverId == server && it.id == id }?.kind
        val filters = listOfNotNull(
            genre?.let { LibraryFilter(MediaFilterField.GENRE, listOf(it)) },
            if (unwatched) LibraryFilter(MediaFilterField.UNWATCHED, listOf("1")) else null,
        )
        val page = client.fetchLibraryPagedContent(id, LibraryQuery(offset = offset, limit = PAGE, filters = filters), kind)
        return JSONObject().put("items", items(page.items.map { it.onServer(server) })).put("total", page.totalCount).put("offset", offset).put("page", PAGE)
    }

    /** A library's categories: its genres, and its hubs (Recently Added, ...) as rows. */
    suspend fun categories(app: AppSession, server: String, id: String): JSONObject {
        val client = client(app, server)
        val library = app.servers.libraries.state.value.libraries.firstOrNull { it.serverId == server && it.id == id }
        val genres = JSONArray()
        runCatching { client.fetchLibraryGenres(id, library?.kind ?: MediaKind.UNKNOWN) }.getOrDefault(emptyList())
            .forEach { genres.put(JSONObject().put("title", it.title).put("value", it.filterValue)) }
        val rows = JSONArray()
        runCatching { client.fetchLibraryHubs(id, library?.title.orEmpty(), libraryKind = library?.kind) }.getOrDefault(emptyList())
            .forEach { hub -> if (hub.items.isNotEmpty()) rows.put(hubJson(hub.copy(items = hub.items.map { it.onServer(server) }))) }
        return JSONObject().put("genres", genres).put("rows", rows)
    }

    /** A title with what is under it: a show's seasons, a season's episodes, a collection's titles. */
    suspend fun item(app: AppSession, server: String, id: String): JSONObject {
        val client = client(app, server)
        val item = (client.fetchItem(id) ?: throw IllegalArgumentException("The server no longer has this title")).onServer(server)
        val json = itemJson(item).put("summary", item.summary ?: JSONObject.NULL).put("genres", JSONArray(item.genres ?: emptyList<String>()))
            .put("rating", item.contentRating ?: JSONObject.NULL).put("playable", item.kind in PLAYABLE || item.kind in CONTAINERS)
        if (item.kind in CONTAINERS || item.kind == MediaKind.COLLECTION || item.kind == MediaKind.FOLDER) {
            val children = runCatching { client.fetchChildren(id) }.getOrDefault(emptyList())
            json.put("children", items(children.map { it.onServer(server) }))
        }
        // The cast, as the title's page on the TV lists it; a member without a person id can't open a page.
        val cast = JSONArray()
        for (role in item.roles.orEmpty()) {
            val personId = role.id?.takeIf { it.isNotBlank() } ?: continue
            if (role.tag.isBlank()) continue
            cast.put(JSONObject().put("id", personId).put("name", role.tag).put("role", role.role ?: JSONObject.NULL).put("thumb", role.thumbPath ?: JSONObject.NULL))
        }
        return json.put("cast", cast)
    }

    /** Every title of [server]'s library that the person [id] appears in (the TV's actor page lists the same). */
    suspend fun person(app: AppSession, server: String, id: String): JSONObject {
        val client = client(app, server)
        val found = ArrayList<MediaItem>()
        var total = 0
        while (found.size < PERSON_MAX) {
            val page = client.fetchPersonMediaPage(id, found.size, PAGE)
            total = page.totalCount
            found += page.items.map { it.onServer(server) }
            if (page.items.isEmpty() || found.size >= total) break
        }
        return JSONObject().put("items", items(found)).put("total", maxOf(total, found.size))
    }

    /** Titles for [query] on every server that is online, each asked at once, a slow one left out. */
    suspend fun search(app: AppSession, query: String): JSONObject {
        val found = coroutineScope {
            app.servers.manager.visibleOnlineClients.map { (serverId, client) ->
                async {
                    withTimeoutOrNull(SEARCH_TIMEOUT_MS) { runCatching { client.searchItems(query, limit = 60) }.getOrDefault(emptyList()) }
                        .orEmpty().map { it.onServer(serverId.value) }
                }
            }.awaitAll().flatten()
        }
        return JSONObject().put("items", items(found.filter { it.kind in SEARCHED }))
    }

    /**
     * What a Play of the title [id] plays: the title itself, a show's next episode (else its first), a season's first.
     * [restart] starts it over; otherwise it resumes where it was left.
     */
    suspend fun playRequest(app: AppSession, server: String, id: String, restart: Boolean): PlayRequest {
        val client = client(app, server)
        val item = client.fetchItem(id) ?: throw IllegalArgumentException("The server no longer has this title")
        val (played, showPlay) = when (item.kind) {
            MediaKind.SHOW -> (client.fetchItemWithOnDeck(id).onDeckEpisode ?: firstPlayable(client, id)) to true
            MediaKind.SEASON -> firstPlayable(client, id) to false
            in PLAYABLE -> item to false
            else -> throw IllegalArgumentException("${item.title ?: "This"} can't be played from here: open it on the TV with the Remote tab")
        }
        return PlayRequest.Item(ServerId(server), played.id, item = played.onServer(server), startPosition = if (restart) Duration.ZERO else null, showPlay = showPlay)
    }

    private suspend fun firstPlayable(client: MediaBackend, id: String): MediaItem =
        client.fetchPlayableDescendantsPage(id, start = 0, size = 1).items.firstOrNull() ?: throw IllegalArgumentException("Nothing to play in it")

    /** The artwork at [path] of [server], at most [width] by [height], with its content type. */
    suspend fun image(app: AppSession, server: String, path: String, width: Int, height: Int): Pair<ByteArray, String>? {
        val client = client(app, server)
        val url = if (path.startsWith("http://") || path.startsWith("https://")) client.externalImageUrl(path, width, height) else client.thumbnailUrl(path, width, height)
        if (url.isEmpty()) return null
        val response = http.get(url) { for ((name, value) in client.streamHeaders) header(name, value) }
        if (!response.status.isSuccess()) return null
        val type = response.contentType()?.let { "${it.contentType}/${it.contentSubtype}" }?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
        return response.bodyAsBytes() to type
    }

    private fun client(app: AppSession, server: String): MediaBackend =
        app.servers.manager.client(ServerId(server)) ?: throw IllegalArgumentException("That server isn't connected")

    /** Items of a server's own answer don't always name their server; the web page needs it with every item. */
    private fun MediaItem.onServer(server: String): MediaItem = if (serverId == null) copy(serverId = server) else this

    private fun hubJson(hub: MediaHub): JSONObject =
        JSONObject().put("title", hub.title).put("items", items(hub.items.map { item -> hub.serverId?.let { item.onServer(it) } ?: item }))

    private fun items(list: List<MediaItem>): JSONArray {
        val array = JSONArray()
        for (item in list) if (item.serverId != null) array.put(itemJson(item))
        return array
    }

    private fun itemJson(item: MediaItem): JSONObject {
        val episode = item.kind == MediaKind.EPISODE
        val title = item.title ?: ""
        // An episode on a shelf reads as its show, then "S2 E5 · title".
        val heading = if (episode) item.grandparentTitle ?: title else title
        val detail = when {
            episode -> listOfNotNull(
                if (item.parentIndex != null && item.index != null) "S${item.parentIndex} E${item.index}" else null,
                title.takeIf { item.grandparentTitle != null },
            ).joinToString(" · ")
            item.kind == MediaKind.SEASON -> listOfNotNull(item.parentTitle, item.leafCount?.let { "$it episodes" }).joinToString(" · ")
            item.kind == MediaKind.SHOW -> listOfNotNull(item.year?.toString(), item.leafCount?.let { "$it episodes" }).joinToString(" · ")
            else -> listOfNotNull(item.year?.toString(), item.durationMs?.takeIf { it > 0 }?.let { "${it / 60_000} min" }).joinToString(" · ")
        }
        val duration = item.durationMs ?: 0
        val progress = item.viewOffsetMs?.takeIf { duration > 0 && it > 0 }?.let { (it * 100 / duration).toInt().coerceIn(1, 100) }
        val watched = when {
            item.leafCount != null && item.leafCount!! > 0 -> item.viewedLeafCount == item.leafCount
            else -> (item.viewCount ?: 0) > 0
        }
        return JSONObject().put("server", item.serverId).put("id", item.id).put("kind", item.kind.id).put("title", heading).put("detail", detail)
            .put("poster", (if (episode) item.grandparentThumbPath ?: item.parentThumbPath else null) ?: item.thumbPath ?: item.parentThumbPath ?: item.grandparentThumbPath ?: JSONObject.NULL)
            .put("still", (if (episode) item.thumbPath else item.artPath) ?: JSONObject.NULL)
            .put("progress", progress ?: JSONObject.NULL).put("watched", watched)
            .put("quality", com.edde746.plezy.presentation.detail.cardQualityLine(item) ?: JSONObject.NULL)
    }

    companion object {
        private const val PAGE = 60
        private const val PERSON_MAX = 600
        private const val SEARCH_TIMEOUT_MS = 12_000L
        private val PLAYABLE = setOf(MediaKind.MOVIE, MediaKind.EPISODE, MediaKind.CLIP)
        private val CONTAINERS = setOf(MediaKind.SHOW, MediaKind.SEASON)
        private val SEARCHED = PLAYABLE + CONTAINERS + MediaKind.COLLECTION
    }
}
