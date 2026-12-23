package com.anastream.providers.yacinetv

import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** Pure-Kotlin RFC 4648 Base64 codec (works on Android API 24+, unlike java.util.Base64). */
internal object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val DECODE = IntArray(256) { -1 }.apply {
        for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
        this['-'.code] = 62
        this['_'.code] = 63
    }

    fun encode(data: ByteArray, urlSafeNoPad: Boolean = false): String {
        val alpha = if (urlSafeNoPad) URL_ALPHABET else ALPHABET
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i++].toInt() and 0xFF
            val hasB1 = i < data.size
            val b1 = if (hasB1) data[i++].toInt() and 0xFF else 0
            val hasB2 = i < data.size
            val b2 = if (hasB2) data[i++].toInt() and 0xFF else 0
            out.append(alpha[b0 ushr 2])
            out.append(alpha[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) out.append(alpha[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            else if (!urlSafeNoPad) out.append('=')
            if (hasB2) out.append(alpha[b2 and 0x3F])
            else if (!urlSafeNoPad) out.append('=')
        }
        return out.toString()
    }

    fun decode(input: String): ByteArray {
        val out = ByteArrayOutputStream((input.length * 3) / 4 + 3)
        var acc = 0
        var bits = 0
        for (ch in input) {
            if (ch == '=' || ch.isWhitespace()) continue
            val code = if (ch.code < 256) DECODE[ch.code] else -1
            require(code >= 0) { "Invalid Base64 character" }
            acc = (acc shl 6) or code
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

internal fun JSONObject.text(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val raw = optString(key).trim()
    return raw.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
}

internal fun JSONObject.flag(key: String): Boolean {
    if (!has(key) || isNull(key)) return false
    val raw = optString(key).trim().lowercase()
    return raw == "true" || raw == "1"
}

internal fun JSONArray.rows(): List<JSONObject> =
    (0 until length()).mapNotNull { optJSONObject(it) }
