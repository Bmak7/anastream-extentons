package com.anastream.providers.fivetv

import com.anastream.app.data.model.*
import com.anastream.app.data.sources.DetailedMediaSource
import com.anastream.app.domain.model.*
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionProvider
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal const val SITE = "https://5tv.rest"
internal const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

class FiveTvProvider : ExtensionProvider {
    override fun createSource(host: ExtensionHost): DetailedMediaSource = FiveTvSource(host)
}

internal class FiveTvSource(
    private val host: ExtensionHost,
    private val now: () -> Long = System::currentTimeMillis
) : DetailedMediaSource {
    override val id = "ext.fivetv"
    override val displayName = "Five Tv (Extension)"
    override val baseUrl = SITE
    private data class Cached(val document: Document, val expires: Long)
    private val cache = object : LinkedHashMap<String, Cached>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?) = size > 4
    }
    private val resolver = FiveTvResolver(host)
    private val cardSelector = "article.ftv-home-poster-card, article.ftv-frame, article.card-modern, a.modern-episode-card"

    private suspend fun document(target: String): Document = withContext(Dispatchers.IO) {
        val url = siteUrl(target).substringBefore('#')
        synchronized(cache) { cache[url]?.takeIf { it.expires > now() }?.let { return@withContext it.document } }
        val response = host.request(url, "GET", mapOf("User-Agent" to USER_AGENT, "Referer" to "$SITE/"), null)
        check(response.statusCode in 200..299) { "Five Tv returned HTTP ${response.statusCode}" }
        val result = Jsoup.parse(response.body, response.url)
        check(result.selectFirst("#challenge-running, #cf-challenge-running, form#challenge-form") == null) {
            "Five Tv requires browser verification"
        }
        if (response.body.length <= 600_000) synchronized(cache) { cache[url] = Cached(result, now() + 45_000) }
        result
    }

    private fun category(url: String, label: String = "", hint: MediaCategory? = null): MediaCategory = when {
        hint == MediaCategory.ANIME || label.contains("أنمي") || label.contains("انمي") -> MediaCategory.ANIME
        URI(url).path.contains("/series/") || URI(url).path.contains("/episode/") -> MediaCategory.SERIES
        else -> MediaCategory.MOVIE
    }

    private fun image(element: Element?, context: String): String {
        if (element == null) return ""
        return url(element.attr("data-src").ifBlank { element.attr("src") }.ifBlank { element.attr("data-fallback") }, context).orEmpty()
    }

    private fun card(element: Element, hint: MediaCategory? = null): MediaContent? {
        val link = if (element.tagName() == "a") element else element.selectFirst("a[href]") ?: return null
        val target = url(link.attr("href"), element.baseUri())?.takeIf(::isMedia) ?: return null
        val title = element.selectFirst(".ftv-home-poster-card__title, .ftv-frame-caption, .card-title, .modern-overlay h3")?.text()
            ?.trim()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: link.attr("title").trim().takeIf { it.isNotBlank() } ?: return null
        val kind = category(target, element.selectFirst(".ftv-poster-badge--category")?.text().orEmpty(), hint)
        return MediaContent(title = title, posterUrl = image(element.selectFirst("img"), target),
            pageUrl = target, category = kind, videoUrl = "")
    }

    private fun cards(document: Element, hint: MediaCategory? = null) = document.select(cardSelector)
        .mapNotNull { card(it, hint) }.distinctBy { it.pageUrl }

    override suspend fun fetchLatest(page: Int, category: MediaCategory): List<MediaContent> {
        require(page > 0) { "Page numbers start at 1" }
        val path = when (category) {
            MediaCategory.MOVIE -> "/latest-movies/"
            MediaCategory.SERIES -> "/latest-series/"
            MediaCategory.ANIME -> "/category/أنمي/"
        }
        return cards(document(pageUrl("$SITE$path", page)), category)
    }
    override suspend fun fetchPopular(page: Int) = fetchLatest(page, MediaCategory.SERIES)
    override suspend fun search(page: Int, query: String, filters: ContentFilterList): List<MediaContent> {
        if (query.isBlank()) return emptyList()
        require(page > 0) { "Page numbers start at 1" }
        return cards(document(pageUrl("$SITE/search/?q=${URLEncoder.encode(query.trim(), "UTF-8")}", page)))
    }
    override suspend fun fetchMainSlider(): List<MediaContent> = document("$SITE/")
        .select("[data-ftv-hero-slide], .hero-slider .swiper-slide").mapNotNull { element ->
            val link = element.selectFirst("h2 a[href], .hero-title a[href]") ?: return@mapNotNull null
            val target = url(link.attr("href"), SITE)?.takeIf(::isMedia) ?: return@mapNotNull null
            val img = element.selectFirst(".hero-mini, .hero-poster img, img[data-poster], img")
            val poster = img?.attr("data-poster")?.takeIf { it.isNotBlank() }?.let { url(it, target) }
                ?: image(img, target)
            MediaContent(title = link.text().trim(), posterUrl = poster.orEmpty(), pageUrl = target,
                category = category(target, element.selectFirst(".category")?.text().orEmpty()), videoUrl = "")
        }.distinctBy { it.pageUrl }

    override suspend fun fetchHomeLatestEpisodes() = cards(document("$SITE/latest-episodes/"))

    override suspend fun fetchHomeSections(): List<HomeSection> = document("$SITE/")
        .select("section.ftv-home-section, section.widget_list_movies_series, section.widget_list_episodes")
        .mapNotNull { section ->
            val title = section.selectFirst(".ftv-home-section__title-row h2, .ftv-home-section__head h2, .section-title")
                ?.text()?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val items = cards(section)
            if (items.isEmpty()) return@mapNotNull null
            val more = section.selectFirst(".ftv-home-section__head a[href]")?.attr("abs:href")
                ?.let { runCatching { siteUrl(it) }.getOrNull() }
            HomeSection(more ?: "home:${title.hashCode()}", title,
                items.map { ContentItem(it.title, it.pageUrl, it.posterUrl) }, more != null)
        }

    override suspend fun fetchSectionPage(sectionId: String, page: Int): ContentPage {
        require(page > 0) { "Page numbers start at 1" }
        if (sectionId.startsWith("home:")) return ContentPage(
            if (page == 1) fetchHomeSections().firstOrNull { it.id == sectionId }?.items.orEmpty() else emptyList(), false
        )
        val doc = document(pageUrl(siteUrl(sectionId), page))
        return ContentPage(cards(doc).map { ContentItem(it.title, it.pageUrl, it.posterUrl) },
            doc.selectFirst("a.next[href], a[rel=next][href]") != null)
    }

    override suspend fun fetchMediaDetails(url: String): MediaDetails {
        val doc = document(url)
        val title = doc.selectFirst("h1.ftv-content-hero__title, .ftve-title-main h1, .ftvx-title-main h1, h1.entry-title")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        check(title.isNotBlank()) { "Five Tv returned no media details" }
        val poster = image(doc.selectFirst(".work-mini img, .ftve-poster img, .ftvx-poster img"), doc.baseUri())
            .ifBlank { doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { url(it, doc.baseUri()) }.orEmpty() }
        val plot = doc.selectFirst(".ftv-content-hero__description, .ftve-description-inner, .ftvx-description-inner")?.text()?.trim()
            ?.takeIf { it.isNotBlank() } ?: doc.selectFirst("meta[property=og:description]")?.attr("content").orEmpty()
        val genres = doc.select(".ftv-content-hero a[href*=/genre/], .ftve-cats a, .ftvx-cats a")
            .map { it.text().trim() }.filter(String::isNotBlank).distinct()
        return MediaDetails(title, plot, poster, genres,
            if (URI(siteUrl(url)).path.contains("/movie")) "فيلم" else "مسلسل")
    }

    override suspend fun fetchSeasons(url: String): List<MediaSeason> {
        val target = siteUrl(url).substringBefore('#')
        if (!URI(target).path.contains("/series/")) return listOf(MediaSeason("مشاهدة", target))
        val doc = document(target)
        val panels = doc.select(".ftv-season-panel[data-season-panel], .ftvx-season-panel[data-season-panel]")
        return panels.mapNotNull { panel ->
            val number = panel.attr("data-season-panel").takeIf { it.matches(Regex("[0-9]+")) } ?: return@mapNotNull null
            val label = doc.select("[data-season-target], [data-season-tab], [data-season-button]")
                .firstOrNull { listOf("data-season-target", "data-season-tab", "data-season-button").any { attribute -> it.attr(attribute) == number } }
                ?.text()?.trim()?.takeIf { it.isNotBlank() } ?: "الموسم $number"
            MediaSeason(label, "$target#season-panel=$number")
        }.distinctBy { it.url }.ifEmpty { listOf(MediaSeason("الموسم 1", target)) }
    }

    override suspend fun fetchEpisodes(url: String): List<MediaEpisode> {
        val target = siteUrl(url)
        if (!URI(target).path.contains("/series/")) {
            val details = fetchMediaDetails(target)
            return listOf(MediaEpisode(details.title, 1f, target.substringBefore('#'), details.posterUrl))
        }
        val doc = document(target)
        val number = Regex("(?:^|&)season-panel=([0-9]+)(?:&|$)").find(URI(target).fragment.orEmpty())?.groupValues?.get(1)
        val container = if (number != null) doc.select("[data-season-panel]").firstOrNull { it.attr("data-season-panel") == number }
            ?: return emptyList() else doc.selectFirst("[data-season-tabs], .ftvx-season-tabs, #episode_by_temp") ?: doc
        return container.select("a.ftv-series-episode-card, a.ftv-episode-card, a.modern-episode-card, article.episodes")
            .mapIndexedNotNull { index, element ->
                val link = if (element.tagName() == "a") element else element.selectFirst("a[href]") ?: return@mapIndexedNotNull null
                val destination = FiveTvSource.url(link.attr("href"), doc.baseUri())?.takeIf(::isMedia) ?: return@mapIndexedNotNull null
                val numberText = element.selectFirst("strong, .modern-badge, .num-epi")?.text().orEmpty()
                val numeric = numberText.map { c -> c.digitToIntOrNull()?.digitToChar() ?: c }.joinToString("")
                val episode = Regex("[0-9]+(?:\\.[0-9]+)?").find(numeric)?.value?.toFloatOrNull() ?: (index + 1).toFloat()
                val title = element.selectFirst(".ftv-series-episode-card__body > small:not([class]), small:not([class]), .modern-overlay h3, .entry-title")
                    ?.text()?.trim()?.takeIf { it.isNotBlank() }
                    ?: "الحلقة ${if (episode % 1f == 0f) episode.toInt().toString() else episode.toString()}"
                MediaEpisode(title, episode, destination, image(element.selectFirst("img"), doc.baseUri()))
            }.distinctBy { it.url }.sortedBy { it.episodeNumber }
    }

    override suspend fun fetchVideoLinks(url: String): List<MediaVideo> = resolver.resolve(document(url))

    companion object {
        internal fun url(value: String, context: String): String? = runCatching {
            if (value.isBlank()) return null
            URI(context).resolve(value.trim().replace(" ", "%20")).takeIf {
                it.scheme?.lowercase() in setOf("https", "http") && !it.host.isNullOrBlank() && it.rawUserInfo == null
            }?.toASCIIString()
        }.getOrNull()
        internal fun siteUrl(value: String): String {
            val resolved = requireNotNull(url(value, "$SITE/")) { "Invalid Five Tv URL" }
            require(URI(resolved).host.equals(URI(SITE).host, true)) { "URL is outside Five Tv" }
            return resolved
        }
        private fun isMedia(value: String): Boolean = runCatching {
            val uri = URI(value)
            uri.host.equals(URI(SITE).host, true) && uri.path.split('/').filter { it.isNotBlank() }.let {
                it.size >= 2 && it[0] in setOf("movie", "movies", "series", "episode")
            }
        }.getOrDefault(false)
        internal fun pageUrl(value: String, page: Int): String {
            val uri = URI(siteUrl(value))
            val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() && !it.startsWith("pg=") }
            return if (uri.path.trimEnd('/') == "/search") {
                "$SITE${uri.rawPath}?${(query + if (page > 1) listOf("pg=$page") else emptyList()).joinToString("&")}".trimEnd('?')
            } else {
                val path = uri.rawPath.trimEnd('/').replace(Regex("/page/[0-9]+$"), "")
                "$SITE$path/${if (page > 1) "page/$page/" else ""}${if (query.isNotEmpty()) "?${query.joinToString("&")}" else ""}"
            }
        }
    }
}
