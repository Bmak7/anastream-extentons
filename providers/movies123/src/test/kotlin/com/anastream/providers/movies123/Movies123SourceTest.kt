package com.anastream.providers.movies123

import com.anastream.app.data.model.MediaCategory
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionResponse
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Movies123SourceTest {
    private val base = SITE
    private val series = "$base/season/sample-season-2-42/"
    private val movie = "$base/movie/sample-film-10/"

    private fun host(handler: (String) -> ExtensionResponse): ExtensionHost = object : ExtensionHost {
        override suspend fun request(
            url: String,
            method: String,
            headers: Map<String, String>,
            body: String?
        ): ExtensionResponse = handler(url)
    }

    private fun card(title: String, url: String) = """
        <a class="poster" href="$url"><img src="data:image/svg+xml,placeholder" data-src="/images/poster.jpg" alt="$title">
        <h2 class="card-title">$title</h2><span class="mlbe">Eps<i>4</i></span></a>
    """

    private fun detailsHtml(genresHtml: String = """<a href="/genre/drama/">Drama</a><a href="/genre/mystery/">Mystery</a>""") = """
        <script>const imgURL="aHR0cHM6Ly9pbWcuaWNkbi5teS5pZA==",plyURL="aHR0cHM6Ly9wbG95YW4ubWU=";</script>
        <div class="card"><div id="mid" data-mid="10043"><img data-src="/cover.jpg"></div>
        <div class="card-body"><img data-src="/poster.jpg"><div>
        <h1 class="card-title">Sample - Season 2</h1><div class="fst-italic">An original test synopsis.</div>
        $genresHtml</div></div></div>
        <div id="srv-list"><button class="server" id="srv-1">Server 1</button>
        <button class="server" id="srv-2">Server 2</button></div>
        <div id="eps-list"><button class="episode" id="ep-2">Episode 2</button>
        <button class="episode" id="ep-1">Episode 1</button></div>
    """

    @Test
    fun listingsUseLazyImagesCategoriesAndDoubleSlashPagination() = runBlocking {
        val requested = mutableListOf<String>()
        val source = Movies123Source(host { url ->
            requested += url
            val next = if (url.endsWith("/movies/")) {
                """<ul class="pagination"><li><a aria-label="Next" href="/movies//2/">Next</a></li></ul>"""
            } else ""
            ExtensionResponse(
                200,
                card("A Film", "/movie/a-film-1/") + card("A Show - Season 1", "/season/a-show-season-1-2/") + next,
                url
            )
        })
        val first = source.fetchSectionPage("ext.movies123_movies", 1)
        assertTrue(first.hasNextPage)
        assertEquals(listOf("A Film", "A Show - Season 1"), first.items.map { it.title })
        assertEquals("$base/images/poster.jpg", first.items.first().thumbnailUrl)
        assertFalse(source.fetchSectionPage("ext.movies123_movies", 2).hasNextPage)
        assertTrue(requested.last().endsWith("/movies//2/"))

        val latestSeries = source.fetchLatest(1, MediaCategory.SERIES)
        assertTrue(requested.last().endsWith("/tv-series/"))
        assertEquals(listOf(MediaCategory.MOVIE, MediaCategory.SERIES), latestSeries.map { it.category })

        val countBeforeInvalid = requested.size
        assertTrue(source.fetchLatest(1, MediaCategory.ANIME).isEmpty())
        assertTrue(source.fetchLatest(0, MediaCategory.MOVIE).isEmpty())
        assertTrue(source.fetchSectionPage("ext.movies123_unknown", 1).items.isEmpty())
        assertEquals(countBeforeInvalid, requested.size)
    }

    @Test
    fun homeSectionsAndSliderStaySeparated() = runBlocking {
        val html = """
            <div id="slider"><div class="carousel-item"><img data-src="/slider.jpg">
            <div class="carousel-caption"><h2>Featured</h2><a href="/movie/featured-1/">Watch Now</a></div></div></div>
            <div class="card"><div class="list-title">Suggestions</div>${card("Suggested", "/movie/suggested-2/")}</div>
            <div class="card"><div class="list-title">Latest Movies</div><div class="card-body">${card("Latest", "/movie/latest-3/")}</div></div>
            <div class="card"><div class="list-title">Latest TV-Series</div>${card("Series - Season 1", "/season/series-season-1-4/")}</div>
        """
        val source = Movies123Source(host { url -> ExtensionResponse(200, html, url) })
        val sections = source.fetchHomeSections()
        assertEquals(
            listOf("ext.movies123_suggestions", "ext.movies123_movies", "ext.movies123_series"),
            sections.map { it.id }
        )
        assertEquals(listOf(false, true, true), sections.map { it.hasNextPage })
        assertEquals(listOf("Suggested", "Latest", "Series - Season 1"), sections.map { it.items.single().title })
        assertEquals("Featured", source.fetchMainSlider().single().title)
        assertTrue(source.fetchPopular(2).isEmpty())
    }

    @Test
    fun searchEncodesArabicAndSpecialCharactersAndResolvesThumbnails() = runBlocking {
        val requested = mutableListOf<String>()
        val source = Movies123Source(host { url ->
            requested += url
            if (url.endsWith("/home/")) {
                ExtensionResponse(200, """<script>const imgURL="aHR0cHM6Ly9pbWcuaWNkbi5teS5pZA==";</script>""", url)
            } else {
                ExtensionResponse(
                    200,
                    """{"data":[{"t":"Film","s":"film-1","d":"m"},{"t":"Series","s":"series-2","d":"s"},
                    {"t":"Unknown","s":"bad-3","d":"other"},{"t":"Invalid","s":"bad/path","d":"m"}]}""",
                    url
                )
            }
        })
        val results = source.search(2, "فيلم & +#", emptyList())
        assertTrue(requested.first().contains("offset=24"))
        assertTrue(requested.first().contains("limit=24"))
        assertEquals(listOf(MediaCategory.MOVIE, MediaCategory.SERIES), results.map { it.category })
        assertEquals("https://img.icdn.my.id/thumb/w_200/h_300/film-1.jpg", results.first().posterUrl)
        assertTrue(source.search(1, "   ", emptyList()).isEmpty())
    }

    @Test
    fun detailsSeasonsAndMovieSingleSeasonPlayableContract() = runBlocking {
        val source = Movies123Source(host { url ->
            val body = detailsHtml() +
                card("Sample - Season 1", "/season/sample-season-1-40/") +
                card("Different - Season 1", "/season/different-season-1-99/")
            ExtensionResponse(200, body, url)
        })
        val detail = requireNotNull(source.fetchMediaDetails(series))
        assertEquals("An original test synopsis.", detail.description)
        assertEquals("$base/poster.jpg", detail.posterUrl)
        assertEquals(listOf("Drama", "Mystery"), detail.genres)
        assertEquals(listOf("Sample - Season 1", "Sample - Season 2"), source.fetchSeasons(series).map { it.name })
        val seriesEpisodes = source.fetchEpisodes(series)
        assertEquals(listOf(1f, 2f), seriesEpisodes.map { it.episodeNumber })
        assertEquals("$series#episode=2", seriesEpisodes.last().url)

        // Movies return a single season and episode so AnaStream's details screen can always launch playback.
        val movieSeasons = source.fetchSeasons(movie)
        assertEquals(1, movieSeasons.size)
        val movieEpisodes = source.fetchEpisodes(movieSeasons.single().url)
        assertEquals("$movie#episode=1", movieEpisodes.first().url)
    }

    @Test
    fun mirrorDomainsAreNormalizedAndExplicitContentIsFiltered() = runBlocking {
        val requested = mutableListOf<String>()
        val source = Movies123Source(host { url ->
            requested += url
            val body = if (url.contains("blocked")) {
                detailsHtml("""<a href="/genre/hentai/">Hentai</a>""")
            } else {
                detailsHtml()
            }
            ExtensionResponse(200, body, url)
        })
        assertNotNull(source.fetchMediaDetails("https://ww8.123moviesfree.net/season/sample-season-2-42/#episode=1"))
        assertEquals(series, requested.single())
        assertNull(source.fetchMediaDetails("$base/genre/drama/"))
        assertNull(source.fetchMediaDetails("$base/movie/blocked-1/"))

        val parsed = source.parseCards(
            Jsoup.parse(
                card("Ad", "https://unrelated.example/movie/ad-1/") +
                    card("Explicit XXX Title", "/movie/xxx-1/") +
                    card("Clean Film", "/movie/film-1/") +
                    card("Clean Film", "/movie/film-1/"),
                "$base/home/"
            )
        )
        assertEquals(listOf("Clean Film"), parsed.map { it.title })
    }
}
