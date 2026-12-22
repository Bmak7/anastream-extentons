package com.anastream.providers.fivetv

import com.anastream.extensions.api.ExtensionResponse
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class FiveTvResolverTest {
    @Test fun publicServersObtainFreshSiteIssuedUrlsBeforeOpeningThePlayer() = runBlocking {
        val authorized = "https://ult4vid.one/embed/example?access=opaque%2Bvalue&expires=123"
        val stream = "https://cdn.example/film.mp4?sig=unchanged%2Bvalue&exp=123"
        val host = FiveTvFakeHost().apply {
            responses[authorized] = """<video id="playbob-video" data-link="$stream"></video>"""
            intercept = { call -> if (call.url == "$SITE/wp-admin/admin-ajax.php") {
                assertEquals("POST", call.method)
                assertEquals("action=ftv_71_access_url&object_id=101&server_id=202&server_type=watch", call.body)
                assertEquals("$SITE/movie/example/", call.headers["Referer"])
                assertEquals(SITE, call.headers["Origin"])
                ExtensionResponse(200, """{"success":true,"data":{"url":"$authorized"}}""", call.url)
            } else null }
        }
        val html = """<script>window.FTV_SERVER_FRONTEND = {"objectId":101,"ajaxUrl":"/wp-admin/admin-ajax.php"};</script>
            <button class="ftv-watch-tab" data-server-id="202" data-server-url="https://ult4vid.one/embed/example" data-server-vip="0">Ultra4Vid</button>"""
        val result = FiveTvResolver(host).resolve(Jsoup.parse(html, "$SITE/movie/example/"))
        assertEquals(stream, result.single().url)
        assertEquals(2, host.calls.size)
        assertEquals(authorized, host.calls.last().url)
    }

    @Test fun stream71ReadsTheSourceFromItsInertiaPageProps() = runBlocking {
        val authorized = "https://71stream.one/embed/example?access=opaque"
        val host = FiveTvFakeHost().apply {
            responses[authorized] = """<div id="app" data-page='{"component":"Embed","props":{"url":"https://cdn.example/episode.mp4?exp=123&amp;sig=fixture","mime":"video/mp4","has_source":true,"isVip":false}}'></div>"""
            intercept = { call -> if (call.method == "POST") ExtensionResponse(200,
                """{"success":true,"data":{"url":"$authorized"}}""", call.url) else null }
        }
        val html = """<script>window.FTV_SERVER_FRONTEND={"objectId":101};</script>
            <button class="ftv-watch-tab" data-server-id="202" data-server-url="https://71stream.one/embed/example" data-server-vip="0">71Stream</button>"""
        val result = FiveTvResolver(host).resolve(Jsoup.parse(html, "$SITE/episode/example/"))
        assertEquals("https://cdn.example/episode.mp4?exp=123&sig=fixture", result.single().url)
        assertEquals(authorized, result.single().headers!!["Referer"])
    }

    @Test fun deniedAccessIsReportedWithoutTryingTheUnauthorizedEmbedUrl() = runBlocking {
        val host = FiveTvFakeHost().apply {
            intercept = { call -> ExtensionResponse(200, """{"success":false,"data":{"message":"Access denied"}}""", call.url) }
        }
        val html = """<script>window.FTV_SERVER_FRONTEND={"objectId":101};</script>
            <button class="ftv-watch-tab" data-server-id="202" data-server-url="https://ult4vid.one/embed/example" data-server-vip="0">Host</button>"""
        try { FiveTvResolver(host).resolve(Jsoup.parse(html, SITE)); fail("Denied access must fail clearly") }
        catch (failure: IllegalStateException) { assertTrue(failure.message!!.contains("did not authorize")) }
        assertEquals(1, host.calls.size)
        assertEquals("POST", host.calls.single().method)
    }

    @Test fun unavailableOrPrivateInertiaSourcesAreNotExtracted() {
        val resolver = FiveTvResolver(FiveTvFakeHost())
        for (props in listOf(
            """{"url":"https://private.example/vip.mp4","mime":"video/mp4","isVip":true}""",
            """{"url":"https://cdn.example/missing.mp4","mime":"video/mp4","has_source":false}"""
        )) {
            assertTrue(resolver.media("""<div data-page='{"props":$props}'></div>""", SITE, "Host").isEmpty())
        }
    }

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
