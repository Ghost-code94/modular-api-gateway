package io.github.ghostcode94.gateway.config

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.text.Normalizer

/** Canonicalizes a raw HTTP path before it can select policy or an upstream route. */
object PathCanonicalizer {
    fun canonicalize(rawPath: String): String? {
        if (!rawPath.startsWith('/') || rawPath.any(::isForbiddenLiteral)) return null

        val canonical = StringBuilder(rawPath.length)
        var index = 0
        while (index < rawPath.length) {
            if (rawPath[index] != '%') {
                canonical.append(rawPath[index])
                index++
                continue
            }

            val escapedBytes = mutableListOf<Byte>()
            while (index < rawPath.length && rawPath[index] == '%') {
                if (index + 2 >= rawPath.length) return null
                val high = rawPath[index + 1].digitToIntOrNull(16) ?: return null
                val low = rawPath[index + 2].digitToIntOrNull(16) ?: return null
                escapedBytes += ((high shl 4) or low).toByte()
                index += 3
            }
            val decoded = escapedBytes.decodeUtf8() ?: return null
            if (escapedBytes.any(::isForbiddenEscapedByte)) return null

            decoded.codePoints().forEach { value ->
                canonical.appendCodePoint(value)
            }
        }

        val result = Normalizer.normalize(canonical, Normalizer.Form.NFC)
        if (result.codePoints().anyMatch(::isForbiddenCodePoint)) return null
        if (result.length > 1 && result.contains("//")) return null
        if (result.split('/').any { it == "." || it == ".." }) return null
        return result
    }

    private fun isForbiddenLiteral(character: Char): Boolean =
        character in setOf('\\', ';', '?', '#', '*', '{', '}') ||
            character.code < 0x20 ||
            character.code == 0x7f

    private fun isForbiddenEscapedByte(byte: Byte): Boolean {
        val value = byte.toInt() and 0xff
        return value == '/'.code ||
            value == '\\'.code ||
            value == '%'.code ||
            value == ';'.code ||
            value == '?'.code ||
            value == '#'.code ||
            value == '*'.code ||
            value == '{'.code ||
            value == '}'.code ||
            value < 0x20 ||
            value == 0x7f
    }

    private fun isForbiddenCodePoint(value: Int): Boolean =
        Character.isISOControl(value) ||
            Character.getType(value) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(value) == Character.PARAGRAPH_SEPARATOR.toInt() ||
            Character.getType(value) == Character.FORMAT.toInt() ||
            Character.getType(value) == Character.SURROGATE.toInt()

    private fun List<Byte>.decodeUtf8(): String? {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(toByteArray())).toString() }.getOrNull()
    }
}
