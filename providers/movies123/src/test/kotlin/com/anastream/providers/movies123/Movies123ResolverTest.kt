package com.anastream.providers.movies123

import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionResponse
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Movies123ResolverTest {
    @Test
    fun api24Pbkdf2AndStreamTokenDecryptToExactPlaintext() {
        val salt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val iv = byteArrayOf(9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20)
        val customKey = Movies123Resolver.pbkdf2HmacSha256("player".toByteArray(), salt, 1000)
        val jceKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("player".toCharArray(), salt, 1000, 256))
            .encoded
        assertArrayEquals(jceKey, customKey)

        val token = Movies123Resolver.buildStreamTokenWithParams("10043+2+1+1798476000", "player", salt, iv)
        val parts = token.split('-')
        assertEquals(3, parts.size)
        val encrypted = parts[2].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(jceKey, "AES"), GCMParameterSpec(128, iv))
        assertEquals("10043+2+1+1798476000", String(cipher.doFinal(encrypted), Charsets.UTF_8))
    }

    @Test
    fun subtitleIdAndArabicSubtitleOrderingMatchPlayerExpectations() {
        assertEquals("222526263e22", Movies123Resolver.encodeSubtitleId("1655-1"))
        assertEquals("22232327203e22", Movies123Resolver.encodeSubtitleId("10043-1"))

        val tracks = Movies123Resolver.parseSubtitles(
            """[
                {"file":"fr.vtt","label":"French","lang":"fr"},
                {"file":"en.vtt","label":"English","lang":"en"},
                {"file":"en-2.vtt","label":"English","lang":"en"},
                {"file":"/sub/22232327203e22/ar.vtt","label":"Arabic","lang":"ar"},
                {"file":"ar-eg.vtt","label":"Arabic (Egypt)","lang":"ar-EG"},
                {"file":"preview.jpg","kind":"thumbnails","label":"Thumbnails"},
                {"file":"javascript:alert(1)","label":"Bad"}
            ]""",
            "https://ployan.me/sub/22232327203e22/index.json"
        )
        assertEquals(
            listOf("العربية", "العربية (2)", "English", "English (2)", "French"),
            tracks.map { it.lang }
        )
        assertEquals("https://ployan.me/sub/22232327203e22/ar.vtt", tracks.first().url)
    }

    @Test
    fun resolverBuildsDirectHlsStreamWithPlaybackHeadersAndArabicSubtitles() = runBlocking {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val host = object : ExtensionHost {
            override suspend fun request(
                url: String,
                method: String,
                headers: Map<String, String>,
                body: String?
            ): ExtensionResponse {
                requests += url to headers
                return when {
                    url.contains("/sub/22232327203e21/index.json") -> ExtensionResponse(
                        200,
                        """[{"file":"en.vtt","label":"English","lang":"en"},
                            {"file":"ar.vtt","label":"Arabic","lang":"ar"}]""",
                        url
                    )
                    url.contains("/get/") -> ExtensionResponse(
                        200,
                        """{"code":200,"mode":"direct","info":"abc123-def456-7890"}""",
                        url
                    )
                    else -> ExtensionResponse(404, "", url)
                }
            }
        }
        val doc = Jsoup.parse(
            """
            <script>const plyURL="aHR0cHM6Ly9wbG95YW4ubWU=";</script>
            <div id="mid" data-mid="10043"></div>
            <div id="srv-list"><button class="server" id="srv-2">S2</button><button class="server" id="srv-1">S1</button></div>
            <div id="eps-list"><button class="episode" id="ep-1">E1</button><button class="episode" id="ep-2">E2</button></div>
            """.trimIndent(),
            "$SITE/season/example-10043/"
        )
        val resolver = Movies123Resolver(host) { 1798476000L }
        val videos = resolver.resolve(doc, episode = 2, isSeries = true)
        assertEquals(1, videos.size)
        val video = videos.single()
        assertEquals("https://ployan.me/hls/abc123-def456-7890/master.m3u8", video.url)
        assertEquals("HD · Server 1", video.quality)
        assertEquals("https://ployan.me/watch/?v12", video.headers?.get("Referer"))
        assertEquals("https://ployan.me", video.headers?.get("Origin"))
        assertEquals(listOf("العربية", "English"), video.subtitles?.map { it.lang })
        assertTrue(resolver.resolve(doc, episode = 99, isSeries = true).isEmpty())
    }
}
