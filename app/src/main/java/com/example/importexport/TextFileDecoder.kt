package com.example.importexport

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Turns the bytes of a text file into a string. Reads UTF-8 when the file is valid UTF-8,
 * UTF-32/UTF-16 when it starts with a Unicode BOM, and otherwise Windows-1252, the old Western
 * encoding, so curly quotes and accents don't turn into question marks.
 */
object TextFileDecoder {

    const val MAX_TEXT_FILE_BYTES = 25 * 1024 * 1024 // 25 MB

    /**
     * Reads up to [maxBytes] from [input], returning null if the stream exceeds the cap.
     * Prevents unbounded allocations (OOM) when a user selects an oversized non-EPUB file.
     */
    fun readBoundedBytes(input: InputStream, maxBytes: Int = MAX_TEXT_FILE_BYTES): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) {
                return String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32LE"))
            }
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) {
                return String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32BE"))
            }
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            String(bytes, Charset.forName("windows-1252"))
        }
        return text.removePrefix("\uFEFF")
    }
}
