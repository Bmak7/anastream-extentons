package com.anastream.providers.openmedia

import com.anastream.app.data.model.MediaCategory
import kotlin.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OpenMediaSourceTest {
    private fun <T> run(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(value: Result<T>) { result = value }
        })
        return requireNotNull(result) { "Test provider unexpectedly suspended" }.getOrThrow()
    }

    @Test fun browsingSearchDetailsAndPlaybackAgreeOnStableTargets() = run {
        val source = OpenMediaSource()
        val movies = source.fetchLatest(1, MediaCategory.MOVIE)
        assertEquals(2, movies.size)
        assertTrue(source.fetchLatest(2, MediaCategory.MOVIE).isEmpty())
        assertTrue(source.fetchLatest(1, MediaCategory.SERIES).isEmpty())
        val result = source.search(1, "sintel", emptyList()).single()
        assertEquals("Sintel", source.fetchMediaDetails(result.pageUrl)!!.title)
        val season = source.fetchSeasons(result.pageUrl).single()
        val episode = source.fetchEpisodes(season.url).single()
        assertTrue(source.fetchVideoLinks(episode.url).single().url.startsWith("https://"))
        assertEquals(result.pageUrl, source.fetchHomeSections().single().items.first().url)
        assertNull(source.fetchMediaDetails("open-media://missing"))
        assertTrue(source.fetchVideoLinks("open-media://missing").isEmpty())
    }
}
