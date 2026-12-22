package com.anastream.providers.egywatch

import com.anastream.app.data.model.*
import com.anastream.app.data.sources.DetailedMediaSource
import com.anastream.app.domain.model.*
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionProvider
import java.net.URLEncoder
import org.json.JSONObject

class EgyWatchProvider : ExtensionProvider {
    override fun createSource(host: ExtensionHost): DetailedMediaSource = EgyWatchSource(EgyWatchApi(host))
}

internal class EgyWatchSource(private val api: EgyWatchApi) : DetailedMediaSource {
    override val id = "ext.egywatch"
    override val displayName = "EgyWatch"
    override val baseUrl: String get() = api.baseUrl
    private val resolver = EgyWatchResolver(api)

    private data class Target(val kind: String, val id: String, val parts: List<String>)
    private data class Section(val id: String, val title: String, val kind: String, val items: List<MediaContent>)
    private fun target(kind: String, id: String) = "egywatch://$kind/$id"
    private fun parse(url: String): Target {
        require(url.startsWith("egywatch://")) { "Invalid EgyWatch target" }
        val parts = url.removePrefix("egywatch://").split('/')
        require(parts.size >= 2 && parts.none { it.isBlank() || it == ".." }) { "Invalid EgyWatch target" }
        return Target(parts[0], parts[1], parts)
    }
    private fun category(kind: String) = when (kind) {
        "anime" -> MediaCategory.ANIME
        "series", "actor", "collection" -> MediaCategory.SERIES
        else -> MediaCategory.MOVIE
    }

    private fun card(item: JSONObject, sectionType: String = ""): MediaContent? {
        val ident = numericId(item.text("featured_id")) ?: numericId(item.text("id")) ?: return null
        val title = item.text("title", "name")
        if (title.isBlank()) return null
        val type = item.text("type").lowercase()
        val kind = when {
            sectionType == "channels" || type in setOf("channel", "live") -> "live"
            sectionType == "collections" -> "collection"
            sectionType == "actors" -> "actor"
            sectionType == "animes" || type == "anime" || item.optInt("is_anime") == 1 -> "anime"
            type == "movie" -> "movie"
            else -> "series"
        }
        return MediaContent(
            title = title, posterUrl = api.image(item.text("poster_path", "profile_path")),
            pageUrl = target(kind, ident), category = category(kind), videoUrl = ""
        )
    }

    private suspend fun sections(): List<Section> {
        val home = api.objectAt("media/homecontent/$ROUTE_SUFFIX")
        return home.objects("sections").mapIndexedNotNull { index, section ->
            val type = section.text("type").lowercase()
            val items = section.objects("data").mapNotNull { card(it, type) }.distinctBy { it.pageUrl }
            if (items.isEmpty()) null else Section(
                "${section.text("id").ifBlank { type.ifBlank { "section" } }}-$index",
                section.text("title").ifBlank { sectionTitle(type) }, type, items
            )
        }
    }

    private fun sectionTitle(type: String) = when (type) {
        "slider" -> "مختارات"
        "channels" -> "قنوات مباشرة"
        "collections" -> "سلاسل أفلام"
        "actors" -> "الممثلون"
        "episodes" -> "أحدث الحلقات"
        "animes" -> "أنمي"
        else -> "أحدث الإضافات"
    }

    override suspend fun fetchHomeSections() = sections().filterNot { it.kind == "slider" }.map {
        HomeSection(it.id, it.title, it.items.map { item -> ContentItem(item.title, item.pageUrl, item.posterUrl) }, false)
    }
    override suspend fun fetchMainSlider(): List<MediaContent> = sections().let { groups ->
        (groups.firstOrNull { it.kind == "slider" } ?: groups.firstOrNull())?.items.orEmpty().take(10)
    }
    override suspend fun fetchLatest(page: Int, category: MediaCategory): List<MediaContent> =
        if (page == 1) sections().flatMap { it.items }.filter { it.category == category }.distinctBy { it.pageUrl } else emptyList()
    override suspend fun fetchPopular(page: Int): List<MediaContent> =
        if (page == 1) sections().flatMap { it.items }.distinctBy { it.pageUrl } else emptyList()
    override suspend fun fetchHomeLatestEpisodes() = sections().filter { it.kind == "episodes" }.flatMap { it.items }.distinctBy { it.pageUrl }
    override suspend fun fetchSectionPage(sectionId: String, page: Int) = ContentPage(
        if (page == 1) sections().firstOrNull { it.id == sectionId }?.items.orEmpty()
            .map { ContentItem(it.title, it.pageUrl, it.posterUrl) } else emptyList(), false
    )
    override suspend fun search(page: Int, query: String, filters: ContentFilterList): List<MediaContent> {
        if (page != 1 || query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode("${query.trim()}|vide", "UTF-8")
        return api.objectAt("search/$encoded/$ROUTE_SUFFIX").objects("search").mapNotNull { card(it) }.distinctBy { it.pageUrl }
    }

    private fun detailPath(value: Target): String {
        val ident = requireNotNull(numericId(value.id)) { "Invalid EgyWatch media ID" }
        return when (value.kind) {
            "movie" -> "media/detail/$ident/$ROUTE_SUFFIX"
            "live" -> "stream/show/$ident/$ROUTE_SUFFIX"
            "series" -> "series/show/$ident/$ROUTE_SUFFIX"
            "anime" -> "animes/show/$ident/$ROUTE_SUFFIX"
            "actor" -> "cast/detail/$ident/$ROUTE_SUFFIX"
            "collection" -> "collections/media/show/$ident?page=1"
            else -> error("Unsupported EgyWatch details target")
        }
    }

    override suspend fun fetchMediaDetails(url: String): MediaDetails {
        val value = parse(url)
        val data = api.objectAt(detailPath(value))
        val first = data.objects("data").firstOrNull()
        val title = data.text("title", "name").ifBlank {
            when (value.kind) { "actor" -> "أعمال الممثل"; "collection" -> "سلسلة أفلام"; "live" -> "بث مباشر"; else -> "EgyWatch" }
        }
        val genres = data.objects("genres").map { it.text("name") }.filter { it.isNotBlank() }
            .ifEmpty { data.text("genre").split('|', ',').map(String::trim).filter(String::isNotEmpty) }
        return MediaDetails(
            title, data.text("overview", "biography"),
            api.image(data.text("poster_path", "profile_path").ifBlank { first?.text("poster_path").orEmpty() }),
            genres,
            when (value.kind) { "live" -> "بث مباشر"; "movie" -> "فيلم"; "anime" -> "أنمي"; else -> "مسلسل" }
        )
    }

    override suspend fun fetchSeasons(url: String): List<MediaSeason> {
        val value = parse(url)
        return when (value.kind) {
            "movie" -> listOf(MediaSeason("فيلم", url))
            "live" -> listOf(MediaSeason("بث مباشر", url))
            "actor" -> listOf(MediaSeason("أعمال الممثل", url))
            "collection" -> listOf(MediaSeason("سلسلة أفلام", url))
            "series", "anime" -> api.objectAt(detailPath(value)).objects("seasons")
                .sortedBy { it.optInt("season_number") }.mapNotNull { season ->
                    val ident = numericId(season.text("id")) ?: return@mapNotNull null
                    MediaSeason(season.text("name").ifBlank { "الموسم ${season.optInt("season_number")}" },
                        "egywatch://season/${value.kind}/$ident")
                }
            else -> emptyList()
        }
    }

    private suspend fun season(value: Target): List<JSONObject> {
        require(value.parts.size >= 3 && value.parts[1] in setOf("series", "anime")) { "Invalid EgyWatch season" }
        val ident = requireNotNull(numericId(value.parts[2])) { "Invalid EgyWatch season ID" }
        val endpoint = if (value.parts[1] == "anime") "animes" else "series"
        return api.objectAt("$endpoint/season/$ident/$ROUTE_SUFFIX").objects("episodes").sortedBy { it.optDouble("episode_number") }
    }

    private fun episodeKey(episode: JSONObject, index: Int): String =
        numericId(episode.text("id"))?.let { "id_$it" }
            ?: episode.text("episode_number").takeIf { it.toFloatOrNull()?.isFinite() == true }?.let { "number_$it" }
            ?: "index_$index"

    override suspend fun fetchEpisodes(url: String): List<MediaEpisode> {
        val value = parse(url)
        return when (value.kind) {
            "season" -> season(value).mapIndexed { index, episode ->
                MediaEpisode(
                    episode.text("name", "episode_name").ifBlank { "الحلقة ${episode.optInt("episode_number", index + 1)}" },
                    episode.optDouble("episode_number", (index + 1).toDouble()).toFloat().takeIf(Float::isFinite) ?: (index + 1).toFloat(),
                    "egywatch://episode/${value.parts[1]}/${value.parts[2]}/${episodeKey(episode, index)}",
                    api.image(episode.text("still_path", "poster_path"))
                )
            }
            "movie", "live" -> fetchMediaDetails(url).let { listOf(MediaEpisode(it.title, 1f, url, it.posterUrl)) }
            "collection", "actor" -> collectionItems(value).mapIndexed { index, item ->
                MediaEpisode(item.title, (index + 1).toFloat(), item.pageUrl, item.posterUrl)
            }
            else -> emptyList()
        }
    }

    private suspend fun collectionItems(value: Target): List<MediaContent> {
        val ident = requireNotNull(numericId(value.id)) { "Invalid EgyWatch collection/actor ID" }
        val path = if (value.kind == "actor") "filmographie/detail/$ident/$ROUTE_SUFFIX" else "collections/media/show/$ident"
        val items = mutableListOf<MediaContent>()
        for (page in 1..100) {
            val data = api.objectAt("$path?page=$page")
            val batch = data.objects("data")
            items += batch.mapNotNull { item ->
                // These endpoints return movie collections/filmographies, sometimes without type.
                card(if (item.text("type").isBlank()) JSONObject(item.toString()).put("type", "movie") else item)
            }
            if (batch.isEmpty() || page >= data.optInt("last_page", 1)) break
            check(page < 100) { "EgyWatch collection exceeds supported page limit" }
        }
        return items.distinctBy { it.pageUrl }
    }

    override suspend fun fetchVideoLinks(url: String): List<MediaVideo> {
        val value = parse(url)
        val data = when (value.kind) {
            "movie", "live" -> api.objectAt(detailPath(value))
            "episode" -> {
                require(value.parts.size == 4) { "Invalid EgyWatch episode" }
                season(value).mapIndexed { index, episode -> episodeKey(episode, index) to episode }
                    .firstOrNull { it.first == value.parts[3] }?.second ?: return emptyList()
            }
            else -> return emptyList()
        }
        return resolver.resolve(data.objects("videos"))
    }
}
