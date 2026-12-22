package com.anastream.providers.egywatch

import com.anastream.extensions.api.ExtensionResponse
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EgyWatchResolverTest {
    @Test fun directStreamsKeepCustomHeadersAndQualityAndIgnoreProtectedVideos() = runBlocking {
        val host = FakeHost().apply { respond("hosts/config", "[]") }
        val resolver = EgyWatchResolver(EgyWatchApi(host))
        val result = resolver.resolve(listOf(
            JSONObject("""{"server":"HD 1080p","link":"https://cdn.example/file.M3U8?token=fixture","header":"https://referer.example/|Origin:https://origin.example|Cookie:session=fixture|User-Agent:Old","useragent":"VideoAgent"}"""),
            JSONObject("""{"server":"Protected","link":"https://cdn.example/protected.mpd","drm":1}"""),
            JSONObject("""{"link":"https://cdn.example/license.mpd","drmlicenceuri":"https://license.example"}"""),
            JSONObject("""{"link":"javascript:alert(1)"}""")
        ))
        assertEquals(1, result.size)
        assertEquals("1080p", result.single().resolution)
        assertEquals("VideoAgent", result.single().headers!!["user-agent"])
        assertEquals("https://referer.example/", result.single().headers!!["referer"])
        assertEquals("session=fixture", result.single().headers!!["cookie"])
        assertEquals(1, host.calls.size) // No GET of media bytes.
    }

    @Test fun hostConfigRulesApplyRefererAndDecodeParserApiResponses() = runBlocking {
        val host = FakeHost().apply {
            respond("hosts/config", """[{"domains":["embed.example"],"regex_pattern":"[invalid","enableded":"true|https://parser.example/parse","referer":"https://rule.example/","useragent":"RuleAgent"}]""")
            intercept = { call -> when (call.url) {
                "https://embed.example/watch/1" -> ExtensionResponse(200, "<html>page</html>", call.url)
                "https://parser.example/parse" -> {
                    assertEquals("POST", call.method)
                    assertTrue(call.body!!.contains("content=%3Chtml%3Epage%3C%2Fhtml%3E"))
                    ExtensionResponse(200, """{"status":"success","filtered_content":["https://cdn.example/one.m3u8","https://cdn.example/two.mp4"],"Quality":["720p","1080p"]}""", call.url)
                }
                else -> null
            } }
        }
        val links = EgyWatchResolver(EgyWatchApi(host)).resolve(listOf(JSONObject("""{"server":"Server","link":"https://embed.example/watch/1"}""")))
        assertEquals(listOf("720p", "1080p"), links.map { it.resolution })
        assertTrue(links.all { it.headers!!["referer"] == "https://rule.example/" })
        assertTrue(links.all { it.headers!!["user-agent"] == "RuleAgent" })
    }

    @Test fun htmlFallbackFindsMultipleSourcesAndResolvesRelativeUrlsWithoutDuplicates() {
        val resolver = EgyWatchResolver(EgyWatchApi(FakeHost()))
        val result = resolver.extract("""<script>sources:[{file:"/720/video.m3u8?x=1&amp;y=2",label:"720p"},{file:"https:\/\/cdn.example/1080.mp4",label:"1080p"}]</script><source src="/720/video.m3u8?x=1&amp;y=2">""",
            "https://embed.example/watch/1", "Server", emptyMap())
        assertEquals(2, result.size)
        assertEquals("https://embed.example/720/video.m3u8?x=1&y=2", result.first().url)
        assertEquals("720p", result.first().resolution)
        assertEquals("1080p", result.last().resolution)
    }

    @Test fun protectedJsonIsNotReintroducedByPlaintextFallback() {
        val resolver = EgyWatchResolver(EgyWatchApi(FakeHost()))
        assertTrue(resolver.extract("""{"drm":true,"file":"https://cdn.example/protected.mpd"}""", "https://embed.example/", "Test", emptyMap()).isEmpty())
    }

    @Test fun iframeTraversalIsBoundedAndUsesTheFrameReferer() = runBlocking {
        val host = FakeHost().apply {
            respond("hosts/config", "[]")
            intercept = { call -> when (call.url) {
                "https://embed.example/start" -> ExtensionResponse(200, """<iframe src="/frame"></iframe>""", call.url)
                "https://embed.example/frame" -> ExtensionResponse(200, """<video src="https://cdn.example/final.mp4"></video>""", call.url)
                else -> null
            } }
        }
        val result = EgyWatchResolver(EgyWatchApi(host)).resolve(listOf(JSONObject("""{"link":"https://embed.example/start"}""")))
        assertEquals("https://cdn.example/final.mp4", result.single().url)
        assertEquals("https://embed.example/frame", result.single().headers!!["referer"])
        assertEquals(3, host.calls.size)
    }

    @Test fun brokenHostsAreIsolatedAndCancellationStillPropagates() = runBlocking {
        val host = FakeHost().apply {
            respond("hosts/config", "[]")
            intercept = { call -> if (call.url.contains("broken.example")) throw IllegalStateException("Unavailable") else null }
        }
        val result = EgyWatchResolver(EgyWatchApi(host)).resolve(listOf(
            JSONObject("""{"link":"https://broken.example/embed/1"}"""),
            JSONObject("""{"link":"https://cdn.example/good.mp4"}""")
        ))
        assertEquals("https://cdn.example/good.mp4", result.single().url)
        host.intercept = { throw CancellationException("Leaving player") }
        try {
            EgyWatchResolver(EgyWatchApi(host)).resolve(listOf(JSONObject("""{"link":"https://broken.example/embed/1"}""")))
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
    }
}
