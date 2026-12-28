package com.anastream.providers.movies123

import com.anastream.app.data.model.MediaVideo
import com.anastream.app.data.model.Subtitle
import com.anastream.extensions.api.ExtensionHost
import java.net.URI
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document

internal class Movies123Resolver(
    private val host: ExtensionHost,
    private val random: SecureRandom = SecureRandom(),
    private val epochSeconds: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    constructor(host: ExtensionHost, epochSeconds: () -> Long) :
        this(host, SecureRandom(), epochSeconds)

    suspend fun resolve(doc: Document, episode: Int, isSeries: Boolean): List<MediaVideo> {
        if (episode < 1) return emptyList()
        if (doc.getElementById("ep-$episode") == null && (isSeries || episode != 1)) {
            return emptyList()
        }
        val mid = doc.selectFirst("#mid[data-mid]")?.attr("data-mid")?.trim()
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: return emptyList()
        val playerOrigin = playerOrigin(doc)
        val listedServers = doc.select("#srv-list .server[id]").mapNotNull {
            it.id().removePrefix("srv-").toIntOrNull()?.takeIf { n -> n > 0 }
        }.distinct()
        val servers = (listOf(1) + listedServers).distinct().filter { listedServers.isEmpty() || it in listedServers }
        val subtitles = fetchSubtitles(playerOrigin, mid, episode)
        val videos = mutableListOf<MediaVideo>()

        for (server in servers) {
            val referer = "$playerOrigin/watch/?v$server$episode"
            val token = buildStreamToken("$mid+$episode+$server+${epochSeconds()}", PLAYER_KEY, random)
            val response = runCatching {
                host.request(
                    url = "$playerOrigin/get/$token",
                    method = "GET",
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer),
                    body = null
                )
            }.getOrNull() ?: continue
            if (response.statusCode !in 200..299) continue
            val payload = runCatching { JSONObject(response.body) }.getOrNull() ?: continue
            if (payload.optInt("code") != 200) continue
            val mode = payload.optString("mode")
            val info = payload.optString("info").trim()
            if (mode == "direct" && SAFE_TOKEN_PATH.matches(info)) {
                val streamUrl = "$playerOrigin/hls/$info/master.m3u8"
                val headers = mapOf(
                    "Referer" to referer,
                    "Origin" to playerOrigin,
                    "User-Agent" to USER_AGENT
                )
                videos += MediaVideo(
                    url = streamUrl,
                    quality = "HD · Server $server",
                    resolution = "Auto",
                    headers = headers,
                    subtitles = subtitles.takeIf { it.isNotEmpty() }
                )
            }
        }
        return videos.distinctBy { it.url }
    }

    private suspend fun fetchSubtitles(playerOrigin: String, mid: String, episode: Int): List<Subtitle> {
        val subId = encodeSubtitleId("$mid-$episode", PLAYER_KEY)
        val indexUrl = "$playerOrigin/sub/$subId/index.json"
        val response = runCatching {
            host.request(
                url = indexUrl,
                method = "GET",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$playerOrigin/watch/?v1$episode"
                ),
                body = null
            )
        }.getOrNull() ?: return emptyList()
        if (response.statusCode !in 200..299) return emptyList()
        return parseSubtitles(response.body, indexUrl)
    }

    companion object {
        internal const val PLAYER_KEY = "player"
        private const val DEFAULT_PLAYER_ORIGIN = "https://ployan.me"
        private const val PBKDF2_ITERATIONS = 1000
        private const val BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        private val SAFE_TOKEN_PATH = Regex("^[0-9a-fA-F-]+$")

        internal fun playerOrigin(doc: Document): String {
            val scripts = doc.select("script").joinToString("\n") { it.data() }
            val encoded = Regex("""plyURL\s*=\s*["']([^"']+)["']""").find(scripts)?.groupValues?.get(1)
                ?: return DEFAULT_PLAYER_ORIGIN
            val decoded = decodeBase64Utf8(encoded)?.trim()?.trimEnd('/') ?: return DEFAULT_PLAYER_ORIGIN
            return Movies123Source.resolveUrl(decoded, DEFAULT_PLAYER_ORIGIN)?.trimEnd('/')
                ?: DEFAULT_PLAYER_ORIGIN
        }

        /** Matches ployan.me's Hx(key, "${mid}-${episode}") XOR-hex subtitle directory derivation. */
        internal fun encodeSubtitleId(mediaEpisodeId: String, key: String = PLAYER_KEY): String {
            val mask = key.fold(0) { acc, ch -> acc xor ch.code }
            val sb = StringBuilder(mediaEpisodeId.length * 2)
            for (ch in mediaEpisodeId) {
                val value = (ch.code xor mask) and 0xFF
                sb.append(HEX_DIGITS[value ushr 4])
                sb.append(HEX_DIGITS[value and 0x0F])
            }
            return sb.toString()
        }

        /** Encrypts "${mid}+${episode}+${server}+${epoch}" with PBKDF2-HMAC-SHA256 + AES-256-GCM. */
        internal fun buildStreamToken(
            plaintext: String,
            password: String = PLAYER_KEY,
            random: SecureRandom = SecureRandom()
        ): String {
            val salt = ByteArray(8).also(random::nextBytes)
            val iv = ByteArray(12).also(random::nextBytes)
            return buildStreamTokenWithParams(plaintext, password, salt, iv)
        }

        internal fun buildStreamTokenWithParams(
            plaintext: String,
            password: String,
            salt: ByteArray,
            iv: ByteArray
        ): String {
            require(salt.size == 8 && iv.size == 12) { "Expected 8-byte salt and 12-byte IV" }
            val keyBytes = pbkdf2HmacSha256(password.toByteArray(Charsets.UTF_8), salt, PBKDF2_ITERATIONS)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            return "${toHex(salt)}-${toHex(iv)}-${toHex(encrypted)}"
        }

        /** API 24-safe single-block (32-byte) PBKDF2-HMAC-SHA256 without Java 8 SecretKeyFactory algorithms. */
        internal fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(password, "HmacSHA256"))
            mac.update(salt)
            var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
            val output = u.copyOf()
            for (i in 2..iterations) {
                u = mac.doFinal(u)
                for (index in output.indices) {
                    output[index] = (output[index].toInt() xor u[index].toInt()).toByte()
                }
            }
            return output
        }

        internal fun parseSubtitles(body: String, indexUrl: String): List<Subtitle> {
            val baseUri = runCatching { URI(indexUrl) }.getOrNull() ?: return emptyList()
            val rows = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
            data class RawTrack(val url: String, val baseLabel: String, val rank: Int)

            val parsed = (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val kind = row.optString("kind").trim().lowercase()
                if (kind.isNotEmpty() && kind !in setOf("captions", "subtitles")) return@mapNotNull null
                val file = row.optString("file").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val resolvedUrl = Movies123Source.resolveUrl(file, baseUri.toASCIIString()) ?: return@mapNotNull null
                val rawLang = row.optString("lang").trim()
                val rawLabel = row.optString("label").trim()
                val arabic = isArabic(rawLang, rawLabel)
                val english = !arabic && isEnglish(rawLang, rawLabel)
                val label = when {
                    arabic -> "العربية"
                    rawLabel.isNotBlank() -> rawLabel
                    rawLang.isNotBlank() -> rawLang
                    else -> "Subtitle"
                }
                val rank = when {
                    arabic -> 0
                    english -> 1
                    else -> 2
                }
                RawTrack(resolvedUrl, label, rank)
            }.distinctBy { it.url }
                .sortedBy { it.rank }

            val counts = HashMap<String, Int>()
            return parsed.map { track ->
                val occurrence = (counts[track.baseLabel] ?: 0) + 1
                counts[track.baseLabel] = occurrence
                val finalLabel = if (occurrence == 1) track.baseLabel else "${track.baseLabel} ($occurrence)"
                Subtitle(track.url, finalLabel)
            }
        }

        internal fun isArabic(lang: String, label: String): Boolean =
            listOf(lang, label).any { raw ->
                val clean = Normalizer.normalize(raw, Normalizer.Form.NFD)
                    .replace(Regex("\\p{M}+"), "")
                    .lowercase()
                    .substringBefore('.')
                    .substringBefore('[')
                    .substringBefore('(')
                    .trim()
                val primary = clean.substringBefore('-')
                primary in setOf("ar", "ara", "arabic", "العربية", "عربي", "عربى", "العربيه") ||
                    clean.contains("arabic") ||
                    clean.contains("العربية") ||
                    clean.contains("عربي")
            }

        private fun isEnglish(lang: String, label: String): Boolean =
            listOf(lang, label).any { raw ->
                val primary = raw.lowercase().substringBefore('.').substringBefore('[')
                    .substringBefore('(').trim().substringBefore('-')
                primary in setOf("en", "eng", "english")
            }

        /** API 24-safe Base64 decoder (avoids java.util.Base64 which requires Android API 26). */
        internal fun decodeBase64Utf8(encoded: String): String? {
            val cleaned = encoded.trim().replace("\r", "").replace("\n", "")
                .replace('-', '+').replace('_', '/')
            if (cleaned.isEmpty()) return ""
            val output = ByteArray((cleaned.length * 3) / 4 + 3)
            var outLen = 0
            var buffer = 0
            var bits = 0
            for (ch in cleaned) {
                if (ch == '=') break
                val value = BASE64_ALPHABET.indexOf(ch)
                if (value < 0) return null
                buffer = (buffer shl 6) or value
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    output[outLen++] = ((buffer ushr bits) and 0xFF).toByte()
                }
            }
            return String(output, 0, outLen, Charsets.UTF_8)
        }

        private val HEX_DIGITS = "0123456789abcdef".toCharArray()

        internal fun toHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_DIGITS[v ushr 4]
                out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
            }
            return String(out)
        }
    }
}
