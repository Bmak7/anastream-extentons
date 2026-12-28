package com.anastream.providers.movies123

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
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal const val SITE = "https://ww9.123moviesfree.net"
internal const val DEFAULT_IMAGE_ORIGIN = "https://img.icdn.my.id"
internal const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

class Movies123Provider : ExtensionProvider {
    override fun createSource(host: ExtensionHost): DetailedMediaSource = Movies123Source(host)
}

internal class Movies123Source(
    private val host: ExtensionHost,
    private val now: () -> Long = System::currentTimeMillis
) : DetailedMediaSource {
    override val id = SOURCE_ID
    override val displayName = "123Movies"
    override val baseUrl = SITE

    private data class CachedDocument(val document: Document, val expiresAt: Long)

    private val cache = object : LinkedHashMap<String, CachedDocument>(6, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDocument>?) = size > 6
    }

    @Volatile
    private var cachedImageOrigin: String? = null

    private val resolver = Movies123Resolver(host) { now() / 1000L }

    override suspend fun fetchLatest(page: Int, category: MediaCategory): List<MediaContent> {
        if (page < 1 || category == MediaCategory.ANIME) return emptyList()
        val route = if (category == MediaCategory.MOVIE) "movies" else "tv-series"
        return listing(route, page).first
    }

    override suspend fun fetchPopular(page: Int): List<MediaContent> =
        if (page != 1) emptyList() else section(document("$SITE/home/"), "Suggestions")

    override suspend fun fetchMainSlider(): List<MediaContent> {
        val doc = document("$SITE/home/")
        return doc.select("#slider .carousel-item").mapNotNull { slide ->
            val link = slide.selectFirst(".carousel-caption a[href]") ?: return@mapNotNull null
            media(
                title = slide.selectFirst("h2")?.text().orEmpty(),
                address = resolveUrl(link.attr("href"), doc.baseUri()).orEmpty(),
                poster = image(slide.selectFirst("img"), doc.baseUri())
            )
        }.distinctBy { it.pageUrl }
    }

    override suspend fun fetchHomeLatestEpisodes(): List<MediaContent> =
        fetchLatest(1, MediaCategory.SERIES)

    override suspend fun fetchHomeSections(): List<HomeSection> {
        val doc = document("$SITE/home/")
        return SECTIONS.mapNotNull { (key, title) ->
            val items = section(doc, title)
            items.takeIf { it.isNotEmpty() }?.let {
                HomeSection(
                    id = "${id}_$key",
                    title = SECTION_LABELS.getValue(key),
                    items = it.map(::contentItem),
                    hasNextPage = key != "suggestions"
                )
            }
        }
    }

    override suspend fun fetchSectionPage(sectionId: String, page: Int): ContentPage {
        if (page < 1) return ContentPage(emptyList(), false)
        val key = sectionId.removePrefix("${id}_")
        if (key == "suggestions") return ContentPage(fetchPopular(page).map(::contentItem), false)
        val route = when (key) {
            "movies" -> "movies"
            "series" -> "tv-series"
            else -> return ContentPage(emptyList(), false)
        }
        val (items, hasMore) = listing(route, page)
        return ContentPage(items.map(::contentItem), hasMore)
    }

    override suspend fun search(page: Int, query: String, filters: ContentFilterList): List<MediaContent> {
        if (page < 1 || query.isBlank()) return emptyList()
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val offset = (page.toLong() - 1L) * PAGE_SIZE
        val endpoint = "$SITE/searching?q=$encodedQuery&limit=$PAGE_SIZE&offset=$offset"
        val root = JSONObject(requestText(endpoint))
        val rows = root.optJSONArray("data")?.takeIf { it.length() > 0 } ?: return emptyList()
        val thumbBase = resolveImageOrigin()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val route = when (row.optString("d")) {
                "m" -> "movie"
                "s" -> "season"
                else -> return@mapNotNull null
            }
            val slug = row.optString("s").takeIf { it.isNotBlank() && !it.contains(Regex("[/?#]")) }
                ?: return@mapNotNull null
            val poster = "$thumbBase/thumb/w_200/h_300/$slug.jpg"
            media(row.optString("t"), "$SITE/$route/$slug/", poster)
        }.distinctBy { it.pageUrl }
    }

    override suspend fun fetchMediaDetails(url: String): MediaDetails? {
        val page = pageUrl(url) ?: return null
        val doc = document(page)
        val heading = doc.selectFirst("h1.card-title") ?: return null
        val title = heading.text().trim()
        if (title.isBlank() || hasExplicitTitle(title)) return null
        val info = heading.parent() ?: return null
        val genres = info.select("a[href*='/genre/']").map { it.text().trim() }
            .filter(String::isNotBlank).distinct()
        if (hasBlockedGenre(genres)) return null
        return MediaDetails(
            title = title,
            description = info.selectFirst(".fst-italic")?.text()?.trim().orEmpty(),
            posterUrl = poster(doc),
            genres = genres,
            status = if (isSeries(page)) "Ongoing" else "Completed"
        )
    }

    override suspend fun fetchSeasons(url: String): List<MediaSeason> {
        val page = pageUrl(url) ?: return emptyList()
        if (!isSeries(page)) return listOf(MediaSeason("مشاهدة الفيلم", page))
        val doc = document(page)
        val title = doc.selectFirst("h1.card-title")?.text()?.trim().orEmpty()
        if (title.isBlank() || hasExplicitTitle(title)) return emptyList()
        val baseSeries = seriesName(title)
        val related = parseCards(doc).filter {
            isSeries(it.pageUrl) && seriesName(it.title).equals(baseSeries, ignoreCase = true)
        }
        return (listOf(MediaSeason(title, page)) + related.map { MediaSeason(it.title, it.pageUrl) })
            .distinctBy { it.url }
            .sortedBy { seasonNumber(it.name) }
    }

    override suspend fun fetchEpisodes(url: String): List<MediaEpisode> {
        val page = pageUrl(url) ?: return emptyList()
        val doc = document(page)
        val heading = doc.selectFirst("h1.card-title")?.text()?.trim().orEmpty()
        if (hasExplicitTitle(heading)) return emptyList()
        val thumbnail = poster(doc)
        val parsed = doc.select("#eps-list .episode[id]").mapNotNull { row ->
            val number = row.id().removePrefix("ep-").toIntOrNull()?.takeIf { it > 0 }
                ?: return@mapNotNull null
            val label = if (isSeries(page)) "الحلقة $number" else "مشاهدة الفيلم"
            MediaEpisode(label, number.toFloat(), "$page#episode=$number", thumbnail)
        }.distinctBy { it.url }.sortedBy { it.episodeNumber }
        if (parsed.isNotEmpty()) return parsed
        return if (!isSeries(page) && doc.selectFirst("#mid[data-mid]") != null) {
            listOf(MediaEpisode("مشاهدة الفيلم", 1f, "$page#episode=1", thumbnail))
        } else {
            emptyList()
        }
    }

    override suspend fun fetchVideoLinks(url: String): List<MediaVideo> {
        val page = pageUrl(url) ?: return emptyList()
        val fragment = runCatching { URI(url.trim()).rawFragment }.getOrNull()
        val episode = when {
            fragment == null && !isSeries(page) -> 1
            fragment != null -> Regex("(?:^|&)episode=([0-9]+)(?:&|$)").find(fragment)
                ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return emptyList()
            else -> return emptyList()
        }
        val doc = document(page)
        return resolver.resolve(doc, episode, isSeries(page))
    }

    private suspend fun listing(route: String, page: Int): Pair<List<MediaContent>, Boolean> {
        if (page < 1) return emptyList<MediaContent>() to false
        // 123Movies archive pagination intentionally uses a double slash before the page number.
        val path = if (page == 1) "/$route/" else "/$route//$page/"
        val doc = document(SITE + path)
        val hasNext = doc.select(".pagination a[aria-label=Next]")
            .any { it.parent()?.hasClass("disabled") != true }
        return parseCards(doc) to hasNext
    }

    private suspend fun resolveImageOrigin(): String {
        cachedImageOrigin?.let { return it }
        val discovered = runCatching { imageOrigin(document("$SITE/home/")) }.getOrNull()
            ?: DEFAULT_IMAGE_ORIGIN
        cachedImageOrigin = discovered
        return discovered
    }

    private suspend fun document(url: String): Document = withContext(Dispatchers.IO) {
        val normalized = url.substringBefore('#')
        synchronized(cache) {
            cache[normalized]?.takeIf { it.expiresAt > now() }?.let { return@withContext it.document }
        }
        val body = requestText(normalized)
        val doc = Jsoup.parse(body, normalized)
        check(
            doc.selectFirst("#challenge-running, #cf-challenge-running, form#challenge-form") == null &&
                !doc.title().startsWith("Just a moment", ignoreCase = true) &&
                !doc.title().contains("Attention Required! | Cloudflare", ignoreCase = true)
        ) { "123Movies requires browser verification" }
        updateImageOriginFromDoc(doc)
        if (body.length <= 600_000) {
            synchronized(cache) { cache[normalized] = CachedDocument(doc, now() + 45_000L) }
        }
        doc
    }

    private fun updateImageOriginFromDoc(doc: Document) {
        if (cachedImageOrigin == null) {
            imageOrigin(doc)?.let { cachedImageOrigin = it }
        }
    }

    private suspend fun requestText(url: String): String = withContext(Dispatchers.IO) {
        val response = host.request(
            url = url,
            method = "GET",
            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$SITE/"),
            body = null
        )
        check(response.statusCode in 200..299) { "123Movies request failed (HTTP ${response.statusCode})" }
        response.body
    }

    internal fun parseCards(root: Element): List<MediaContent> {
        val contextUri = root.baseUri().ifBlank { "$SITE/" }
        return root.select("a.poster[href]").mapNotNull { card ->
            val title = card.selectFirst(".card-title")?.text().orEmpty()
                .ifBlank { card.selectFirst("img")?.attr("alt").orEmpty() }
            val href = resolveUrl(card.attr("href"), contextUri) ?: return@mapNotNull null
            media(title, href, image(card.selectFirst("img"), contextUri))
        }.distinctBy { it.pageUrl }
    }

    private fun section(doc: Document, label: String): List<MediaContent> =
        doc.select(".list-title")
            .firstOrNull { it.text().equals(label, ignoreCase = true) }
            ?.closest(".card")
            ?.let(::parseCards)
            .orEmpty()

    private fun poster(doc: Document): String {
        val contextUri = doc.baseUri().ifBlank { "$SITE/" }
        val card = doc.selectFirst("h1.card-title")?.closest(".card")
        return image(card?.selectFirst(".card-body img"), contextUri)
            .ifBlank { image(doc.selectFirst("#mid img"), contextUri) }
    }

    private fun media(title: String, address: String, poster: String): MediaContent? {
        val normalizedUrl = pageUrl(address) ?: return null
        val cleanTitle = title.trim().takeIf { it.isNotEmpty() && !hasExplicitTitle(it) } ?: return null
        val category = if (isSeries(normalizedUrl)) MediaCategory.SERIES else MediaCategory.MOVIE
        return MediaContent(
            title = cleanTitle,
            posterUrl = poster,
            pageUrl = normalizedUrl,
            category = category,
            videoUrl = ""
        )
    }

    companion object {
        const val SOURCE_ID = "ext.movies123"
        private const val PAGE_SIZE = 24
        private val SECTIONS = linkedMapOf(
            "suggestions" to "Suggestions",
            "movies" to "Latest Movies",
            "series" to "Latest TV-Series"
        )
        private val SECTION_LABELS = mapOf(
            "suggestions" to "مقترحات",
            "movies" to "أحدث الأفلام",
            "series" to "أحدث المسلسلات"
        )
        private val BLOCKED_GENRES = setOf(
            "adult", "erotic", "erotica", "hentai", "porn", "pornography", "nsfw", "xxx", "smut"
        )
        private val EXPLICIT_TITLE_REGEX = Regex(
            """(?i)(?:^|[^\p{L}\p{N}])(?:hentai|porn(?:o|ography)?|xxx|nsfw|erotica|step-?sis|step-?bro)(?:[^\p{L}\p{N}]|$)"""
        )

        internal fun hasExplicitTitle(title: String?): Boolean =
            !title.isNullOrBlank() && EXPLICIT_TITLE_REGEX.containsMatchIn(title)

        internal fun hasBlockedGenre(genres: Iterable<String>): Boolean =
            genres.any { genre ->
                genre.split(',', ';', '|', '/').any { it.trim().lowercase() in BLOCKED_GENRES }
            }

        internal fun isSeries(url: String): Boolean =
            runCatching { URI(url).rawPath?.startsWith("/season/") == true }.getOrDefault(false)

        private fun contentItem(item: MediaContent) =
            ContentItem(item.title, item.pageUrl, item.posterUrl)

        private fun seriesName(title: String): String =
            title.replace(Regex("\\s*-\\s*Season\\s+\\d+\\s*$", RegexOption.IGNORE_CASE), "").trim()

        private fun seasonNumber(title: String): Int =
            Regex("Season\\s+(\\d+)", RegexOption.IGNORE_CASE)
                .find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        internal fun resolveUrl(value: String, context: String): String? = runCatching {
            val trimmed = value.trim()
            if (trimmed.isBlank() || trimmed.startsWith("data:", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true)
            ) return null
            val resolved = URI(context).resolve(trimmed.replace(" ", "%20"))
            val scheme = resolved.scheme?.lowercase()
            if (scheme !in setOf("https", "http") || resolved.host.isNullOrBlank() || resolved.rawUserInfo != null) {
                null
            } else {
                resolved.toASCIIString()
            }
        }.getOrNull()

        internal fun pageUrl(value: String): String? = runCatching {
            val resolved = resolveUrl(value, "$SITE/") ?: return null
            val uri = URI(resolved)
            val host = uri.host?.lowercase() ?: return null
            val siteHost = URI(SITE).host.lowercase()
            if (host != siteHost && host != "123moviesfree.net" && !host.endsWith(".123moviesfree.net")) {
                return null
            }
            val rawPath = uri.rawPath ?: return null
            if (!Regex("/(movie|season)/[^/]+/?").matches(rawPath)) return null
            val cleanPath = if (rawPath.endsWith("/")) rawPath else "$rawPath/"
            "$SITE$cleanPath"
        }.getOrNull()

        internal fun image(node: Element?, context: String): String {
            if (node == null) return ""
            return resolveUrl(node.attr("data-src"), context)
                ?: resolveUrl(node.attr("src"), context)
                ?: ""
        }

        internal fun imageOrigin(doc: Document): String? {
            val scripts = doc.select("script").joinToString("\n") { it.data() }
            val encoded = Regex("""imgURL\s*=\s*["']([^"']+)["']""").find(scripts)?.groupValues?.get(1)
                ?: return null
            val decoded = Movies123Resolver.decodeBase64Utf8(encoded)?.trim()?.trimEnd('/') ?: return null
            return resolveUrl(decoded, "$SITE/")?.trimEnd('/')
        }
    }
}
