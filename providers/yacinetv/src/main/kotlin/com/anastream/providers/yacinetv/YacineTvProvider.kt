package com.anastream.providers.yacinetv

import com.anastream.app.data.model.MediaCategory
import com.anastream.app.data.model.MediaContent
import com.anastream.app.data.model.MediaDetails
import com.anastream.app.data.model.MediaEpisode
import com.anastream.app.data.model.MediaSeason
import com.anastream.app.data.model.MediaVideo
import com.anastream.app.data.sources.DetailedMediaSource
import com.anastream.app.domain.model.ContentFilterList
import com.anastream.app.domain.model.ContentItem
import com.anastream.app.domain.model.ContentPage
import com.anastream.app.domain.model.HomeSection
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionProvider
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class YacineTvProvider : ExtensionProvider {
    override fun createSource(host: ExtensionHost): DetailedMediaSource = YacineTvSource(YacineApi())
}

internal class YacineTvSource(
    private val api: YacineApi
) : DetailedMediaSource {
    override val id: String = SOURCE_ID
    override val displayName: String = DISPLAY_NAME
    override val baseUrl: String
        get() = api.activeBaseUrl

    private val homeLock = Mutex()
    private var cachedHome: List<HomeSection> = emptyList()
    private var homeLoadedAt: Long = 0L
    private var homeBaseUrl: String = ""

    private data class Category(val id: String, val name: String, val children: Int)

    override suspend fun fetchHomeSections(): List<HomeSection> = homeLock.withLock {
        val currentBase = baseUrl
        if (cachedHome.isNotEmpty() && homeBaseUrl == currentBase &&
            System.currentTimeMillis() - homeLoadedAt < HOME_CACHE_TTL_MS
        ) {
            return@withLock cachedHome
        }
        coroutineScope {
            val events = async { api.get("/events")?.let { parseItems(it, event = true) }.orEmpty() }
            val categories = categories(api.get("/categories"))
            val sections = categories.map { category ->
                async {
                    val items = categoryItems(category.id, category.children)
                    if (items.isEmpty()) null else HomeSection(category.id, category.name, items, false)
                }
            }.awaitAll().filterNotNull()
            val matches = events.await()
            val result = if (matches.isEmpty()) {
                sections
            } else {
                listOf(HomeSection(EVENTS_SECTION_ID, "Live Matches / مباريات اليوم", matches, false)) + sections
            }
            if (result.isNotEmpty()) {
                cachedHome = result
                homeLoadedAt = System.currentTimeMillis()
                homeBaseUrl = baseUrl
            }
            result
        }
    }

    override suspend fun fetchSectionPage(sectionId: String, page: Int): ContentPage {
        if (page != 1) return ContentPage(emptyList(), false)
        val items = if (sectionId == EVENTS_SECTION_ID) {
            api.get("/events")?.let { parseItems(it, event = true) }.orEmpty()
        } else {
            categoryItems(sectionId)
        }
        return ContentPage(items, false)
    }

    private suspend fun categoryItems(
        categoryId: String,
        childCount: Int = 0,
        suffix: String = "",
        visited: Set<String> = emptySet()
    ): List<ContentItem> = coroutineScope {
        if (categoryId.isBlank() || categoryId in visited || visited.size >= 5) return@coroutineScope emptyList()
        if (childCount == 0) {
            val channels = api.get("/categories/$categoryId/channels")
                ?.let { parseItems(it, suffix = suffix) }
                .orEmpty()
            if (channels.isNotEmpty()) return@coroutineScope channels
        }
        val children = categories(api.get("/categories/$categoryId"))
        val nested = children.map { child ->
            async {
                val quality = child.name.substringAfterLast('(', "")
                    .substringBefore(')')
                    .trim()
                    .ifBlank { child.name }
                categoryItems(child.id, child.children, "($quality)", visited + categoryId)
            }
        }.awaitAll().flatten()
        if (nested.isNotEmpty() || childCount == 0) {
            nested.distinctBy { it.url }
        } else {
            api.get("/categories/$categoryId/channels")?.let { parseItems(it, suffix = suffix) }.orEmpty()
        }
    }

    override suspend fun search(
        page: Int,
        query: String,
        filters: ContentFilterList
    ): List<MediaContent> {
        if (page != 1 || query.isBlank()) return emptyList()
        val term = query.trim()
        val allSections = fetchHomeSections()
        val matches = allSections.firstOrNull { it.id == EVENTS_SECTION_ID }?.items.orEmpty()
            .filter { it.title.contains(term, ignoreCase = true) || it.url.contains(term, ignoreCase = true) }
        val channels = allSections.filter { it.id != EVENTS_SECTION_ID }
            .flatMap { it.items }
            .distinctBy { it.url }
            .filter { it.title.contains(term, ignoreCase = true) }
        return (matches + channels).distinctBy { it.url }.map { it.toMedia() }
    }

    override fun getFilterList(): ContentFilterList = emptyList()

    override suspend fun fetchPopular(page: Int): List<MediaContent> =
        if (page == 1) channelItems().map { it.toMedia() } else emptyList()

    override suspend fun fetchLatest(page: Int, category: MediaCategory): List<MediaContent> =
        if (category == MediaCategory.ANIME) emptyList() else fetchPopular(page)

    override suspend fun fetchMainSlider(): List<MediaContent> =
        fetchHomeSections().firstOrNull()?.items?.take(8)?.map { it.toMedia() }.orEmpty()

    override suspend fun fetchHomeLatestEpisodes(): List<MediaContent> = emptyList()

    private suspend fun channelItems(): List<ContentItem> = fetchHomeSections()
        .filter { it.id != EVENTS_SECTION_ID }
        .flatMap { it.items }
        .distinctBy { it.url }

    override suspend fun fetchVideoLinks(url: String): List<MediaVideo> {
        val uri = runCatching { URI(url) }.getOrNull() ?: return emptyList()
        val type = uri.host?.takeIf { it in setOf("channel", "event") }
            ?: uri.path.orEmpty().trim('/').substringBefore('/').takeIf { it in setOf("channel", "event") }
            ?: return emptyList()
        val itemId = if (uri.host == type) {
            uri.path.orEmpty().trim('/')
        } else {
            uri.path.orEmpty().trim('/').substringAfter('/', "")
        }
        if (itemId.isBlank() || !itemId.all(Char::isDigit)) return emptyList()
        return api.get("/$type/$itemId")?.let { parseStreams(it) }.orEmpty()
    }

    internal fun parseStreams(root: JSONObject): List<MediaVideo> {
        val array = root.optJSONArray("data") ?: root.optJSONArray("links") ?: return emptyList()
        return array.rows().mapIndexedNotNull { index, stream ->
            if (stream.flag("locked") || stream.flag("premium_only")) return@mapIndexedNotNull null
            val raw = stream.text("url")?.replace("www.elahmad.coo", "www.elahmad.com") ?: return@mapIndexedNotNull null
            val parsed = YacineRouting.parseHttpUri(raw) ?: return@mapIndexedNotNull null
            val normalizedUrl = parsed.toASCIIString()
            val headers = linkedMapOf<String, String>()
            stream.optJSONObject("headers")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!obj.isNull(key)) {
                        val str = obj.opt(key)?.toString()?.takeIf { it.isNotBlank() }
                        if (str != null) headers[key] = str
                    }
                }
            }
            fun fallback(name: String, value: String?) {
                if (!value.isNullOrBlank() && headers.keys.none { it.equals(name, ignoreCase = true) }) {
                    headers[name] = value
                }
            }
            fallback("User-Agent", stream.text("user_agent"))
            fallback("Referer", stream.text("referer") ?: stream.text("referrer"))
            fallback("User-Agent", YacineApi.API_USER_AGENT)
            val quality = stream.text("name") ?: "Server ${index + 1}"
            MediaVideo(url = normalizedUrl, quality = quality, resolution = quality, headers = headers)
        }.distinctBy { it.url to it.headers }
    }

    internal fun parseItems(root: JSONObject, event: Boolean = false, suffix: String = ""): List<ContentItem> =
        root.optJSONArray("data")?.rows().orEmpty().mapNotNull { item ->
            val itemId = item.text("id") ?: return@mapNotNull null
            if (item.flag("is_hide") || item.flag("locked") || item.flag("premium_only")) return@mapNotNull null
            val team1 = item.optJSONObject("team_1")
            val team2 = item.optJSONObject("team_2")
            val team1Name = team1?.text("name").orEmpty()
            val team2Name = team2?.text("name").orEmpty()
            val title = if (event) {
                if (team1Name.isNotBlank() && team2Name.isNotBlank()) "$team1Name vs $team2Name"
                else item.text("champions") ?: item.text("title").orEmpty()
            } else {
                item.text("title") ?: item.text("name").orEmpty()
            }
            if (title.isBlank()) return@mapNotNull null
            val fullTitle = if (!event && suffix.isNotBlank()) "$title $suffix" else title
            val logo = (if (event) team1?.text("logo").orEmpty() else "")
                .ifBlank { item.text("logo") ?: item.text("image").orEmpty() }
            val fields = linkedMapOf("title" to fullTitle, "logo" to logo)
            if (event) {
                fields.putAll(
                    mapOf(
                        "t1" to team1Name,
                        "t2" to team2Name,
                        "l1" to team1?.text("logo").orEmpty(),
                        "l2" to team2?.text("logo").orEmpty(),
                        "champ" to item.text("champions").orEmpty(),
                        "chan" to item.text("channel").orEmpty(),
                        "comm" to item.text("commentary").orEmpty(),
                        "start" to item.text("start_time").orEmpty(),
                        "end" to item.text("end_time").orEmpty()
                    )
                )
            }
            val query = fields.entries.joinToString("&") { (key, value) ->
                "$key=${URLEncoder.encode(value, "UTF-8")}"
            }
            ContentItem(fullTitle, "yacinetv://${if (event) "event" else "channel"}/$itemId?$query", logo)
        }.distinctBy { it.url }

    private fun categories(root: JSONObject?): List<Category> =
        root?.optJSONArray("data")?.rows().orEmpty().mapNotNull { item ->
            if (item.flag("is_hide")) return@mapNotNull null
            val categoryId = item.text("id") ?: return@mapNotNull null
            val name = item.text("name") ?: return@mapNotNull null
            Category(categoryId, name, item.text("child_count")?.toIntOrNull() ?: 0)
        }

    override suspend fun fetchMediaDetails(url: String): MediaDetails {
        val query = parseQuery(url)
        val champ = query["champ"].orEmpty()
        val chan = query["chan"].orEmpty()
        val comm = query["comm"].orEmpty()
        val desc = listOf(champ, chan, comm).filter { it.isNotBlank() }.joinToString(" · ")
            .ifBlank { "Watch Live on Yacine TV" }
        val isEvent = url.startsWith("yacinetv://event/", ignoreCase = true)
        return MediaDetails(
            title = query["title"].orEmpty().ifBlank { "Live Stream" },
            description = desc,
            posterUrl = query["logo"].orEmpty().ifBlank { query["l1"].orEmpty() },
            genres = listOf(if (isEvent) "Live Sports" else "Live TV"),
            status = "Live"
        )
    }

    override suspend fun fetchSeasons(url: String): List<MediaSeason> =
        listOf(MediaSeason(name = "Live", url = url))

    override suspend fun fetchEpisodes(url: String): List<MediaEpisode> =
        listOf(MediaEpisode(name = "مشاهدة الآن", episodeNumber = 1f, url = url, thumbnailUrl = fetchMediaDetails(url).posterUrl))

    private fun parseQuery(url: String): Map<String, String> =
        runCatching { URI(url).rawQuery }.getOrNull().orEmpty().split('&').mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val key = pair.substringBefore('=')
            val value = runCatching { URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrNull()
            value?.let { key to it }
        }.toMap()

    private fun ContentItem.toMedia(): MediaContent = MediaContent(
        title = title,
        posterUrl = thumbnailUrl,
        pageUrl = url,
        category = MediaCategory.SERIES,
        videoUrl = ""
    )

    companion object {
        const val SOURCE_ID = "ext.yacinetv"
        const val DISPLAY_NAME = "YTV"
        const val EVENTS_SECTION_ID = "events_live"
        private const val HOME_CACHE_TTL_MS = 60_000L
    }
}
