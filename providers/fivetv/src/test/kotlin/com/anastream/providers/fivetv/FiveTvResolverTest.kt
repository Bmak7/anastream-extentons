package com.anastream.providers.fivetv

import com.anastream.extensions.api.ExtensionResponse
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class FiveTvResolverTest {
    @Test fun privateAndProtectedServersAreExcludedEvenWhenTheirUrlsAreInPlainHtml() = runBlocking {
        val host = FiveTvFakeHost()
        val html = """<section id="watch">
            <button class="ftv-watch-tab" data-server-vip="1" data-server-url="https://private.example/vip.mp4">VIP</button>
            <div data-server-vip="1"><video src="https://private.example/hidden.mp4"></video><script>file:"https://private.example/script.mp4"</script></div>
            <button class="ftv-watch-tab" data-drm="1" data-server-url="https://private.example/protected.mpd">Protected</button>
            <button class="ftv-watch-tab" data-server-vip="0" data-server-url="https://public.example/open.mp4"><span class="watch-server-name">Public</span></button>
            </section>"""
        val videos = FiveTvResolver(host).resolve(Jsoup.parse(html, "$SITE/movie/example/"))
        assertEquals(listOf("https://public.example/open.mp4"), videos.map { it.url })
        assertTrue(host.calls.isEmpty())
    }

    @Test fun playerMarkupPreservesRefererAndDoesNotFollowAdvertisingLinks() = runBlocking {
        val host = FiveTvFakeHost().apply {
            responses["https://embed.example/play"] = """<video id="playbob-video" data-link="https://cdn.example/movie.m3u8?one=1&amp;two=2"></video>
                <a href="https://ads.example/">Ad</a>"""
        }
        val videos = FiveTvResolver(host).resolve(Jsoup.parse("""<button class="ftv-watch-tab" data-server-vip="0" data-server-url="https://embed.example/play">
            <span class="watch-server-name">Host</span><bdi class="watch-quality">720p</bdi></button>""", "$SITE/movie/example/"))
        assertEquals("https://cdn.example/movie.m3u8?one=1&two=2", videos.single().url)
        assertEquals("https://embed.example/play", videos.single().headers!!["Referer"])
        assertEquals(1, host.calls.size)
    }

    @Test fun dictionaryPackedPlayerStringsAreParsedWithoutExecutingScripts() = runBlocking {
        val packed = """eval(function(p,a,c,k,e,d){return p}('0:{1:"2://3.4/5.6"}',7,7,'player|file|https|cdn|example|film|mp4'.split('|'),0,{}))"""
        assertTrue(FiveTvResolver.unpack(packed)!!.contains("https://cdn.example/film.mp4"))
        val host = FiveTvFakeHost().apply { responses["https://embed.example/packed"] = "<script>$packed</script>" }
        val result = FiveTvResolver(host).resolve(Jsoup.parse("""<button class="ftv-watch-tab" data-server-url="https://embed.example/packed" data-server-vip="0">Packed</button>""", SITE))
        assertEquals("https://cdn.example/film.mp4", result.single().url)
        assertNull(FiveTvResolver.unpack(packed.replace(",7,7,", ",99,7,")))
    }

    @Test fun aBrokenHostDoesNotDiscardWorkingServersAndVerificationErrorsReachTheApp() = runBlocking {
        val verification = IllegalStateException("Browser verification needed")
        val host = FiveTvFakeHost().apply { intercept = { throw verification } }
        val broken = """<button class="ftv-watch-tab" data-server-url="https://blocked.example/embed" data-server-vip="0">Blocked</button>"""
        val good = """<button class="ftv-watch-tab" data-server-url="https://cdn.example/good.mp4" data-server-vip="0">Working</button>"""
        assertEquals(1, FiveTvResolver(host).resolve(Jsoup.parse(broken + good, SITE)).size)
        try { FiveTvResolver(host).resolve(Jsoup.parse(broken, SITE)); fail("The app must receive verification errors") }
        catch (failure: IllegalStateException) {
            assertEquals(verification.javaClass, failure.javaClass)
            assertEquals(verification.message, failure.message)
        }
        host.intercept = { throw CancellationException("Leaving player") }
        try { FiveTvResolver(host).resolve(Jsoup.parse(broken, SITE)); fail("Cancellation must propagate") }
        catch (_: CancellationException) { }
    }

    @Test fun iframeTraversalIsBoundedAndAboutBlankIsIgnored() = runBlocking {
        val host = FiveTvFakeHost().apply {
            responses["https://embed.example/start"] = """<iframe src="about:blank"></iframe><iframe src="/frame"></iframe>"""
            responses["https://embed.example/frame"] = """<source src="https://cdn.example/final.mp4">"""
        }
        val result = FiveTvResolver(host).resolve(Jsoup.parse("""<button class="ftv-watch-tab" data-server-url="https://embed.example/start" data-server-vip="0">Nested</button>""", SITE))
        assertEquals("https://cdn.example/final.mp4", result.single().url)
        assertEquals(2, host.calls.size)
    }
}
