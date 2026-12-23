package com.anastream.providers.yacinetv

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YacineTvProviderTest {

    private fun encrypt(json: String, timestamp: String = "1791804587"): String {
        val key = ("c!xZj+N9&G@Ev@vw" + timestamp).toByteArray(Charsets.UTF_8)
        val input = json.toByteArray(Charsets.UTF_8)
        val output = ByteArray(input.size) { i ->
            (input[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return Base64Compat.encode(output)
    }

    private fun reply(exchange: HttpExchange, code: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @Test
    fun base64CompatRoundTripsAndXorDecryptionUsesTHeader() {
        val sample = "hello Yacine TV 1234567890!".toByteArray(Charsets.UTF_8)
        assertEquals(String(sample, Charsets.UTF_8), String(Base64Compat.decode(Base64Compat.encode(sample)), Charsets.UTF_8))
        val encodedUrlSafe = Base64Compat.encode(sample, urlSafeNoPad = true)
        assertFalse(encodedUrlSafe.contains('='))
        assertEquals(String(sample, Charsets.UTF_8), String(Base64Compat.decode(encodedUrlSafe), Charsets.UTF_8))

        val api = YacineApi()
        val payload = """{"data":[{"id":"1","name":"beIN"}]}"""
        val decoded = api.decodeResponse(encrypt(payload, "1791804587"), "1791804587")
        assertNotNull(decoded)
        assertEquals("beIN", decoded!!.getJSONArray("data").getJSONObject(0).getString("name"))
        assertNull(api.decodeResponse("<html>error</html>", ""))
        assertNull(api.decodeResponse(encrypt(payload, "111"), "222"))
    }

    @Test
    fun routingParsesRev9AndKeepsAlternateSchemesWithoutClobberingApiHost() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val configCalls = AtomicInteger()
        var body = """{
            "schema_version": 1,
            "revision": 9,
            "api_host": "shared.example",
            "api_scheme": "http",
            "catalog_host": "def112.ycnapi.com",
            "catalog_scheme": "https",
            "playback_host": "de918871.ycnapi.com",
            "playback_scheme": "http",
            "refresh_seconds": 30,
            "recovery": {
                "enabled": true,
                "catalog_backups": ["catbak.example"],
                "playback_backups": ["playbak.example"]
            }
        }"""
        server.createContext("/yacine-config.json") { ex ->
            configCalls.incrementAndGet()
            reply(ex, 200, body, mapOf("Content-Type" to "application/json"))
        }
        server.start()
        try {
            var now = 0L
            val routing = YacineRouting("http://127.0.0.1:$port/yacine-config.json", clock = { now })
            val catalog = routing.bases(listOf("https://stale.example/api"), playback = false)
            assertEquals("https://def112.ycnapi.com/api", catalog.first())
            assertTrue("http://def112.ycnapi.com/api" in catalog)
            assertTrue("https://shared.example/api" in catalog)
            assertTrue("https://catbak.example/api" in catalog)
            assertTrue("https://stale.example/api" in catalog)

            val playback = routing.bases(
                listOf("http://fb.example/api", "http://active.example/api", "http://fallback.example/api"),
                playback = true
            )
            assertEquals("http://fb.example/api", playback.first())
            assertTrue("https://fb.example/api" in playback)
            assertTrue("http://de918871.ycnapi.com/api" in playback)
            assertTrue("http://playbak.example/api" in playback)
            assertTrue(playback.indexOf("http://fb.example/api") < playback.indexOf("http://de918871.ycnapi.com/api"))
            assertEquals(1, configCalls.get())

            // Reject invalid config and keep revision 9
            body = """{"schema_version":9,"revision":10}"""
            now += 31_000L
            assertEquals("https://def112.ycnapi.com/api", routing.bases(listOf("https://stale.example/api"), playback = false).first())
            assertEquals(2, configCalls.get())

            // Invalidate forces immediate refetch
            routing.invalidate()
            routing.bases(listOf("https://stale.example/api"), playback = false)
            assertEquals(3, configCalls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun forceRefreshesRemoteConfigOnDomainRotationAndPreservesUtf8Headers() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val rotated = AtomicBoolean(false)
        val utf8Ref = "http://yacinneeee.live\u2060\u200d\u3164"
        server.createContext("/config.json") { ex -> reply(ex, 503, "{}") }
        server.createContext("/installations") { ex ->
            reply(ex, 200, """{"fid":"testfid","authToken":{"token":"tok-1","expiresIn":"3600s"}}""")
        }
        server.createContext("/remoteconfig") { ex ->
            val target = if (!rotated.get()) "http://127.0.0.1:$port/old/api" else "http://127.0.0.1:$port/new/api"
            reply(ex, 200, """{"state":"UPDATE","entries":{"defaults":"$target"}}""", mapOf("ETag" to "v1"))
        }
        server.createContext("/old/api/channel/1424") { ex ->
            if (!rotated.get()) {
                val json = """{"data":[{"name":"HD","url":"https://cdn.example/live.m3u8?t=abc","headers":{"Referer":"$utf8Ref","User-Agent":"Chrome/150"}},{"name":"Locked","url":"https://cdn.example/vip.m3u8","locked":1},{"url":"http://www.elahmad.coo/live.m3u8"}]}"""
                reply(ex, 200, encrypt(json, "999"), mapOf("T" to "999"))
            } else {
                reply(ex, 404, "gone")
            }
        }
        server.createContext("/new/api/channel/1424") { ex ->
            val json = """{"data":[{"name":"HD","url":"https://cdn.example/new.m3u8","headers":{"Referer":"$utf8Ref","User-Agent":"Chrome/150"}}]}"""
            reply(ex, 200, encrypt(json, "888"), mapOf("T" to "888"))
        }
        server.start()
        try {
            val api = YacineApi(
                routingConfigUrl = "http://127.0.0.1:$port/config.json",
                installationsUrl = "http://127.0.0.1:$port/installations",
                remoteConfigUrl = "http://127.0.0.1:$port/remoteconfig",
                defaultBase = "http://127.0.0.1:$port/dead/api",
                fallbackBase = "http://127.0.0.1:$port/dead2/api",
                playbackDefaultBase = "http://127.0.0.1:$port/dead3/api",
                playbackFallbackBase = "http://127.0.0.1:$port/dead4/api",
                legacyFallbackBase = "http://127.0.0.1:$port/dead5/api"
            )
            val source = YacineTvSource(api)
            val first = source.fetchVideoLinks("yacinetv://channel/1424?title=beIN")
            assertEquals(2, first.size)
            assertEquals("https://cdn.example/live.m3u8?t=abc", first[0].url)
            assertEquals(utf8Ref, first[0].headers?.get("Referer"))
            assertEquals("http://www.elahmad.com/live.m3u8", first[1].url)
            assertEquals(YacineApi.API_USER_AGENT, first[1].headers?.get("User-Agent"))

            rotated.set(true)
            val second = source.fetchVideoLinks("yacinetv://channel/1424?title=beIN")
            assertEquals(1, second.size)
            assertEquals("https://cdn.example/new.m3u8", second[0].url)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun parsesEventsNestedCategoriesAndLocalSearch() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val base = "http://127.0.0.1:$port/api"
        server.createContext("/config.json") { ex -> reply(ex, 503, "{}") }
        server.createContext("/installations") { ex -> reply(ex, 403, "{}") }
        server.createContext("/api/events") { ex ->
            reply(
                ex, 200,
                encrypt("""{"data":[{"id":77,"team_1":{"name":"Team A","logo":"https://img.example/a.png"},"team_2":{"name":"Team B","logo":"https://img.example/b.png"},"champions":"League","channel":"beIN","commentary":"Arabic","start_time":1791804587,"end_time":1791808187}]}"""),
                mapOf("T" to "1791804587")
            )
        }
        server.createContext("/api/categories/10/channels") { ex ->
            reply(
                ex, 200,
                encrypt("""{"data":[{"id":1424,"name":"beIN SPORTS 1","logo":"https://img.example/bein.png"},{"id":2,"name":"Hidden","is_hide":1}]}"""),
                mapOf("T" to "1791804587")
            )
        }
        server.createContext("/api/categories/21/channels") { ex ->
            reply(ex, 200, encrypt("""{"data":[{"id":99,"name":"Algeria TV"}]}"""), mapOf("T" to "1791804587"))
        }
        server.createContext("/api/categories/20") { ex ->
            reply(ex, 200, encrypt("""{"data":[{"id":21,"name":"ALGERIA","child_count":0}]}"""), mapOf("T" to "1791804587"))
        }
        server.createContext("/api/categories") { ex ->
            reply(
                ex, 200,
                encrypt("""{"data":[{"id":10,"name":"Sports","child_count":0},{"id":20,"name":"Arabic","child_count":1}]}"""),
                mapOf("T" to "1791804587")
            )
        }
        server.start()
        try {
            val api = YacineApi(
                routingConfigUrl = "http://127.0.0.1:$port/config.json",
                installationsUrl = "http://127.0.0.1:$port/installations",
                remoteConfigUrl = "http://127.0.0.1:$port/installations",
                defaultBase = base,
                fallbackBase = base,
                playbackDefaultBase = base,
                playbackFallbackBase = base,
                legacyFallbackBase = base
            )
            val source = YacineTvSource(api)
            val sections = source.fetchHomeSections()
            assertEquals(3, sections.size)
            assertEquals("Team A vs Team B", sections[0].items.single().title)
            assertTrue(sections[0].items.single().url.startsWith("yacinetv://event/77?"))
            assertEquals("beIN SPORTS 1", sections[1].items.single().title)
            assertEquals("Algeria TV (ALGERIA)", sections[2].items.single().title)
            assertEquals("ext.yacinetv", source.id)
            assertEquals("Live", source.fetchMediaDetails(sections[1].items.single().url).status)
            assertEquals("Live Sports", source.fetchMediaDetails(sections[0].items.single().url).genres.single())
            assertEquals(listOf("Team A vs Team B", "beIN SPORTS 1"), source.search(1, "bein", emptyList()).map { it.title })
            assertEquals("Team A vs Team B", source.search(1, "Team A", emptyList()).single().title)
            assertTrue(source.search(2, "bein", emptyList()).isEmpty())
            assertTrue(source.fetchVideoLinks("yacinetv://channel/invalid").isEmpty())
        } finally {
            server.stop(0)
        }
    }
}
