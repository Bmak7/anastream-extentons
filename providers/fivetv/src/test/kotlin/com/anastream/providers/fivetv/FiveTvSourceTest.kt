package com.anastream.providers.fivetv

import com.anastream.app.data.model.MediaCategory
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionResponse
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class FiveTvFakeHost : ExtensionHost {
    data class Call(val url: String, val method: String, val headers: Map<String, String>, val body: String? = null)
    val calls = CopyOnWriteArrayList<Call>()
    val responses = mutableMapOf<String, String>()
    var intercept: (Call) -> ExtensionResponse? = { null }
    override suspend fun request(url: String, method: String, headers: Map<String, String>, body: String?): ExtensionResponse {
        val call = Call(url, method, headers, body)
        calls += call
        intercept(call)?.let { return it }
        return responses[url]?.let { ExtensionResponse(200, it, url) } ?: ExtensionResponse(404, "Not found", url)
    }
}

class FiveTvSourceTest {
    private val movie = """<article class="ftv-home-poster-card ftv-home-poster-card--movie">
        <a href="/movie/film/"><img data-src="/poster.jpg" src="/placeholder.jpg"></a>
        <a class="ftv-home-poster-card__title" href="/movie/film/">Film</a></article>"""
    private val series = """<article class="ftv-home-poster-card"><a href="/series/show/"><img src="/series.jpg"></a>
        <a class="ftv-home-poster-card__title" href="/series/show/">Series</a></article>"""
    private val episode = """<article class="ftv-frame"><a href="/episode/show-2/"><img src="/episode.jpg">
        <span class="ftv-frame-caption"><strong>Show</strong> Episode 2</span></a></article>"""
    private fun host() = FiveTvFakeHost().apply {
        responses["$SITE/"] = """<article data-ftv-hero-slide><img data-poster="/hero.jpg" src="/backdrop.jpg">
            <div class="copy"><h2><a href="/series/show/">Series</a></h2></div></article>
            <section class="ftv-home-section"><div class="ftv-home-section__head"><h2>أفلام</h2><a href="/latest-movies/">More</a></div>$movie</section>
            <section class="ftv-home-section"><div class="ftv-home-section__head"><h2>دراما</h2><a href="/latest-series/">More</a></div>$series</section>
            <section class="ftv-home-section"><div class="ftv-home-section__head"><h2>قريبًا</h2></div>$movie</section>
            <section class="ftv-home-section"><h2>Advertisement</h2></section>"""
        responses["$SITE/latest-movies/"] = "$movie<a class='next' href='/latest-movies/page/2/'>Next</a>"
        responses["$SITE/latest-movies/page/2/"] = movie.replace("/film/", "/second/")
        responses["$SITE/latest-series/"] = series
        responses["$SITE/latest-episodes/"] = episode
        responses["$SITE/movie/film/"] = """<section class="ftv-content-hero"><h1 class="ftv-content-hero__title">Film</h1>
            <div class="work-mini"><img src="/poster.jpg"></div><p class="ftv-content-hero__description">Plot</p>
            <a href="/genre/drama/">Drama</a></section>
            <section id="watch"><button class="ftv-watch-tab" data-server-vip="0" data-server-url="https://cdn.example/movie.m3u8">
            <span class="watch-server-name">Public</span><bdi class="watch-quality">1080p</bdi></button></section>"""
        responses["$SITE/series/show/"] = """<h1 class="ftv-content-hero__title">Series</h1>
            <div data-season-tabs><button data-season-target="1">Season One</button>
            <div class="ftv-season-panel" data-season-panel="1"><a class="ftv-series-episode-card" href="/episode/show-2/"><strong>الحلقة ٢</strong><small>Second</small></a>
            <a class="ftv-series-episode-card__play" href="/episode/show-2/">Duplicate</a>
            <a class="ftv-series-episode-card" href="/episode/show-1/"><strong>الحلقة ١</strong><small>First</small></a></div>
            <div class="ftv-season-panel" data-season-panel="2"><a class="ftv-series-episode-card" href="/episode/show-3/"><strong>3</strong></a></div></div>"""
        responses["$SITE/episode/show-2/"] = """<h1 class="ftv-content-hero__title">Show Episode 2</h1>
            <button class="ftv-watch-tab" data-server-vip="0" data-server-url="https://cdn.example/episode.mp4">Server</button>"""
    }

    @Test fun currentHomeMarkupProducesSliderAndSectionsWithCorrectPaginationTargets() = runBlocking {
        val host = host()
        val source = FiveTvSource(host)
        assertEquals("$SITE/hero.jpg", source.fetchMainSlider().single().posterUrl)
        val sections = source.fetchHomeSections()
        assertEquals(3, sections.size)
        assertEquals("$SITE/latest-movies/", sections.first().id)
        assertFalse(sections.last().hasNextPage)
        assertTrue(source.fetchSectionPage(sections.first().id, 1).hasNextPage)
        assertEquals("$SITE/movie/second/", source.fetchSectionPage(sections.first().id, 2).items.single().url)
        assertFalse(source.fetchSectionPage(sections.first().id, 2).hasNextPage)
        assertEquals("$SITE/series/show/", source.fetchSectionPage(sections[1].id, 1).items.single().url)
        assertEquals(1, host.calls.count { it.url == "$SITE/" })
    }

    @Test fun archiveAndSearchPaginationPreserveQueryParametersAndArabicEncoding() = runBlocking {
        val host = host()
        val source = FiveTvSource(host)
        assertEquals(MediaCategory.MOVIE, source.fetchLatest(1, MediaCategory.MOVIE).single().category)
        assertEquals(MediaCategory.SERIES, source.fetchLatest(1, MediaCategory.SERIES).single().category)
        host.intercept = { call -> if (call.url.contains("/search/")) ExtensionResponse(200, movie, call.url) else null }
        assertEquals(1, source.search(2, "فيلم & love", emptyList()).size)
        assertTrue(host.calls.last().url.contains("%26"))
        assertTrue(host.calls.last().url.endsWith("&pg=2"))
        assertEquals("$SITE/search/?q=&genre%5B%5D=32&genre%5B%5D=7&pg=3", FiveTvSource.pageUrl("$SITE/search/?q=&genre%5B%5D=32&genre%5B%5D=7", 3))
        assertTrue(source.search(1, " ", emptyList()).isEmpty())
        assertEquals("$SITE/episode/show-2/", source.fetchHomeLatestEpisodes().single().pageUrl)
    }

    @Test fun detailsAndMoviePlaybackMatchTheExistingSourceContract() = runBlocking {
        val source = FiveTvSource(host())
        val details = source.fetchMediaDetails("$SITE/movie/film/")
        assertEquals("Film", details.title)
        assertEquals("Plot", details.description)
        assertEquals(listOf("Drama"), details.genres)
        val episode = source.fetchEpisodes(source.fetchSeasons("$SITE/movie/film/").single().url).single()
        val link = source.fetchVideoLinks(episode.url).single()
        assertEquals("https://cdn.example/movie.m3u8", link.url)
        assertEquals("1080p", link.resolution)
    }

    @Test fun seasonPanelsDoNotMixEpisodesAndArabicNumbersAreSorted() = runBlocking {
        val source = FiveTvSource(host())
        val seasons = source.fetchSeasons("$SITE/series/show/")
        assertEquals(2, seasons.size)
        assertEquals("Season One", seasons.first().name)
        val episodes = source.fetchEpisodes(seasons.first().url)
        assertEquals(listOf(1f, 2f), episodes.map { it.episodeNumber })
        assertEquals(listOf("First", "Second"), episodes.map { it.name })
        assertEquals(listOf(3f), source.fetchEpisodes(seasons[1].url).map { it.episodeNumber })
        assertTrue(source.fetchEpisodes("$SITE/series/show/#season-panel=99").isEmpty())
        assertEquals("https://cdn.example/episode.mp4", source.fetchVideoLinks(episodes.last().url).single().url)
    }

    @Test fun missingDetailsAndHttpFailuresFailClearly() = runBlocking {
        val source = FiveTvSource(host())
        try { source.fetchMediaDetails("$SITE/movie/missing/"); fail("HTTP errors must propagate") }
        catch (failure: IllegalStateException) { assertTrue(failure.message!!.contains("HTTP 404")) }
    }

    @Test fun externalCatalogUrlsAndCancellationAreNotSwallowed() = runBlocking {
        val host = host()
        val source = FiveTvSource(host)
        try { source.fetchMediaDetails("https://outside.example/movie/film/"); fail("External details target must be rejected") }
        catch (_: IllegalArgumentException) { }
        assertTrue(host.calls.isEmpty())
        host.intercept = { throw CancellationException("Leaving screen") }
        try { source.fetchMainSlider(); fail("Cancellation must propagate") }
        catch (_: CancellationException) { }
    }
}
