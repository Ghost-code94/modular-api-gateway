package io.github.ghostcode94.gateway.config

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Validates an RFC 3986 raw query without decoding or changing its upstream meaning. */
object RawQueryValidator {
    private val allowedAscii = (
        "ABCDEFGHIJKLMNOPQRSTUVWXYZ" +
            "abcdefghijklmnopqrstuvwxyz" +
            "0123456789" +
            "-._~!\$&'()*+,;=:@/?"
        ).toSet()

    fun isValid(rawQuery: String): Boolean {
        var index = 0
        while (index < rawQuery.length) {
            val character = rawQuery[index]
            if (character == '%') {
                val bytes = mutableListOf<Byte>()
                while (index < rawQuery.length && rawQuery[index] == '%') {
                    if (index + 2 >= rawQuery.length) return false
                    val high = rawQuery[index + 1].digitToIntOrNull(16) ?: return false
                    val low = rawQuery[index + 2].digitToIntOrNull(16) ?: return false
                    bytes += ((high shl 4) or low).toByte()
                    index += 3
                }
                val decoded = bytes.decodeUtf8() ?: return false
                if (decoded.any { it.code < 0x20 || it.code == 0x7f }) return false
                continue
            }
            if (character.code > 0x7f || character !in allowedAscii) return false
            index++
        }
        return true
    }

    private fun List<Byte>.decodeUtf8(): String? {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(toByteArray())).toString() }.getOrNull()
    }
}
