package com.anastream.providers.egywatch

import com.anastream.app.data.model.MediaCategory
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionResponse
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal class FakeHost : ExtensionHost {
    data class Call(val url: String, val method: String, val headers: Map<String, String>, val body: String?)
    val calls = CopyOnWriteArrayList<Call>()
    val responses = mutableMapOf<String, String>()
    var intercept: (Call) -> ExtensionResponse? = { null }
    override suspend fun request(url: String, method: String, headers: Map<String, String>, body: String?): ExtensionResponse {
        val call = Call(url, method, headers, body)
        calls += call
        intercept(call)?.let { return it }
        val key = URI(url).rawPath.substringAfter("/public/api/", URI(url).rawPath) + URI(url).rawQuery?.let { "?$it" }.orEmpty()
        return responses[key]?.let { ExtensionResponse(200, it, url) } ?: ExtensionResponse(404, "{}", url)
    }
    fun respond(path: String, body: String) { responses[path] = body }
}

class EgyWatchSourceTest {
    private fun host() = FakeHost().apply {
        respond("media/homecontent/$ROUTE_SUFFIX", """{"sections":[
            {"type":"slider","data":[{"id":900,"featured_id":10,"type":"Movie","title":"Film","poster_path":"/film.jpg"}]},
            {"type":"custom_telegream","data":{"url":"https://example.org"}},
            {"type":"channels","data":[{"id":20,"name":"Channel"}]},
            {"type":"actors","data":[{"id":30,"name":"Actor","profile_path":"https://images.example/actor.jpg"}]},
            {"type":"collections","data":[{"id":40,"name":"Collection"}]},
            {"title":"Series","type":"posters","data":[{"id":50,"type":"Serie","name":"Series"}]},
            {"title":"Anime","type":"posters","data":[{"id":60,"type":"anime","name":"Anime"},{"id":0,"title":"Invalid"}]},
            {"type":"episodes","data":[{"id":70,"is_anime":1,"title":"Latest"}]}
        ]}""")
        respond("media/detail/10/$ROUTE_SUFFIX", """{"title":"Film","overview":"Plot","poster_path":"/film.jpg","genres":[{"name":"Action"}],"videos":[{"server":"HD 1080p","link":"https://cdn.example/film.m3u8"}]}""")
        respond("stream/show/20/$ROUTE_SUFFIX", """{"name":"Channel","videos":[{"server":"Live","link":"https://cdn.example/live.m3u8"}]}""")
        respond("series/show/50/$ROUTE_SUFFIX", """{"name":"Series","seasons":[{"id":8,"season_number":2},{"id":7,"season_number":1}]}""")
        respond("series/season/7/$ROUTE_SUFFIX", """{"episodes":[
            {"id":72,"episode_number":2,"name":"Second","videos":[{"server":"HD","link":"https://cdn.example/second.mp4"}]},
            {"id":71,"episode_number":1,"episode_name":"First","still_path":"/first.jpg","videos":[{"server":"HD","link":"https://cdn.example/first.mp4"}]}
        ]}""")
        respond("animes/show/60/$ROUTE_SUFFIX", """{"name":"Anime","seasons":[{"id":9,"season_number":1}]}""")
        respond("animes/season/9/$ROUTE_SUFFIX", """{"episodes":[{"episode_number":1,"name":"Anime episode","videos":[{"link":"https://cdn.example/anime.mp4"}]}]}""")
        respond("cast/detail/30/$ROUTE_SUFFIX", """{"name":"Actor","biography":"Biography","profile_path":"/actor.jpg"}""")
        respond("hosts/config", "[]")
    }

    @Test fun mapsMixedHomeSectionsAndSkipsNonMediaSections() = runBlocking {
        val host = host()
        val source = EgyWatchSource(EgyWatchApi(host))
        val slider = source.fetchMainSlider().single()
        assertEquals("egywatch://movie/10", slider.pageUrl)
        assertEquals("https://rn62mwg.com/film.jpg", slider.posterUrl)
        val sections = source.fetchHomeSections()
        assertEquals(6, sections.size)
        assertEquals("قنوات مباشرة", sections.first().title)
        assertFalse(sections.any { it.hasNextPage })
        assertEquals(listOf("Film", "Channel"), source.fetchLatest(1, MediaCategory.MOVIE).map { it.title })
        assertEquals(listOf("Anime", "Latest"), source.fetchLatest(1, MediaCategory.ANIME).map { it.title })
        assertEquals(1, host.calls.size)
        assertTrue(source.fetchLatest(2, MediaCategory.MOVIE).isEmpty())
        assertTrue(source.fetchSectionPage(sections.first().id, 2).items.isEmpty())
    }

    @Test fun searchEncodesArabicAndReservedCharactersAndPreservesTypes() = runBlocking {
        val host = host()
        val source = EgyWatchSource(EgyWatchApi(host))
        host.intercept = { call -> if (call.url.contains("/search/")) ExtensionResponse(200,
            """{"search":[{"id":10,"title":"Film","type":"movie"},{"id":60,"name":"Anime","is_anime":1}]}""", call.url) else null }
        assertEquals(listOf(MediaCategory.MOVIE, MediaCategory.ANIME), source.search(1, "فيلم & test", emptyList()).map { it.category })
        assertTrue(host.calls.single().url.contains("%26"))
        assertTrue(host.calls.single().url.contains("%7Cvide/"))
        assertTrue(source.search(2, "query", emptyList()).isEmpty())
        assertTrue(source.search(1, "  ", emptyList()).isEmpty())
    }

    @Test fun moviesAndLiveChannelsExposePlayableEpisodes() = runBlocking {
        val source = EgyWatchSource(EgyWatchApi(host()))
        assertEquals(listOf("Action"), source.fetchMediaDetails("egywatch://movie/10").genres)
        for (target in listOf("egywatch://movie/10", "egywatch://live/20")) {
            val season = source.fetchSeasons(target).single()
            val episode = source.fetchEpisodes(season.url).single()
            assertEquals(target, episode.url)
            assertEquals(1, source.fetchVideoLinks(episode.url).size)
        }
    }

    @Test fun seasonsAndEpisodesAreOrderedAndResumeWorksWithoutAnInMemoryVideoCache() = runBlocking {
        val host = host()
        val source = EgyWatchSource(EgyWatchApi(host))
        val seasons = source.fetchSeasons("egywatch://series/50")
        assertEquals(listOf("egywatch://season/series/7", "egywatch://season/series/8"), seasons.map { it.url })
        val episodes = source.fetchEpisodes(seasons.first().url)
        assertEquals(listOf("First", "Second"), episodes.map { it.name })
        assertEquals("egywatch://episode/series/7/id_71", episodes.first().url)
        val freshSource = EgyWatchSource(EgyWatchApi(host))
        assertEquals("https://cdn.example/first.mp4", freshSource.fetchVideoLinks(episodes.first().url).single().url)
        assertFalse(episodes.first().url.contains(ROUTE_SUFFIX))
        assertEquals("egywatch://episode/anime/9/number_1", source.fetchEpisodes(source.fetchSeasons("egywatch://anime/60").single().url).single().url)
    }

    @Test fun actorAndCollectionPaginationIncludesPagesBeyondTheOriginalThree() = runBlocking {
        val host = host()
        for (prefix in listOf("collections/media/show/40", "filmographie/detail/30/$ROUTE_SUFFIX")) {
            for (page in 1..4) host.respond("$prefix?page=$page", """{"last_page":4,"data":[{"id":$page,"title":"Film $page"}]}""")
        }
        val source = EgyWatchSource(EgyWatchApi(host))
        assertEquals(4, source.fetchEpisodes("egywatch://collection/40").size)
        assertEquals(4, source.fetchEpisodes("egywatch://actor/30").size)
        assertEquals("Biography", source.fetchMediaDetails("egywatch://actor/30").description)
        assertTrue(source.fetchEpisodes("egywatch://collection/40").all { it.url.startsWith("egywatch://movie/") })
    }

    @Test fun apiFallbackBecomesTheActiveEndpointAndCacheExpires() = runBlocking {
        val host = host()
        var time = 0L
        host.intercept = { call -> if (call.url.startsWith(MAIN_API)) ExtensionResponse(503, "Unavailable", call.url) else null }
        val api = EgyWatchApi(host, now = { time })
        api.objectAt("media/homecontent/$ROUTE_SUFFIX")
        assertEquals(FALLBACK_API, api.baseUrl)
        assertEquals(2, host.calls.size)
        api.objectAt("media/homecontent/$ROUTE_SUFFIX")
        assertEquals(2, host.calls.size)
        time = 61_000
        api.objectAt("media/homecontent/$ROUTE_SUFFIX")
        assertEquals(3, host.calls.size)
        assertTrue(host.calls.last().url.startsWith(FALLBACK_API))
    }

    @Test fun cancellationIsNotRetriedOnAnotherEndpoint() = runBlocking {
        val host = host()
        host.intercept = { throw CancellationException("Leaving screen") }
        try {
            EgyWatchSource(EgyWatchApi(host)).fetchHomeSections()
            fail("Cancellation must reach the caller")
        } catch (_: CancellationException) { }
        assertEquals(1, host.calls.size)
    }

    @Test fun malformedOrUnavailableApisFailClearlyInsteadOfReturningAnEmptyCatalog() = runBlocking {
        val host = host()
        host.intercept = { call -> ExtensionResponse(200, "<html>Not found</html>", call.url) }
        try {
            EgyWatchSource(EgyWatchApi(host)).fetchHomeSections()
            fail("Invalid responses must fail")
        } catch (error: IllegalStateException) {
            assertTrue(error.message!!.contains("both API endpoints"))
        }
        assertEquals(2, host.calls.size)
    }

    @Test fun malformedTargetsCannotConstructArbitraryApiPaths() = runBlocking {
        val source = EgyWatchSource(EgyWatchApi(host()))
        for (target in listOf("https://other.example/", "egywatch://movie/../x", "egywatch://movie/not-a-number", "egywatch://episode/other/7/id_71")) {
            try {
                if (target.contains("episode")) source.fetchVideoLinks(target) else source.fetchMediaDetails(target)
                fail("Invalid target must be rejected")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
