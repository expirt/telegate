package desu.inugram.helpers.security

import desu.inugram.InuConfig
import org.telegram.messenger.FileLog
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Losslessly strips metadata from outgoing images/files without re-encoding pixels:
 * - JPEG: drops APP1 (EXIF/XMP), APP13 (IPTC/Photoshop), and COM (comment) segments.
 * - PNG: drops eXIf, tEXt, zTXt, iTXt, and tIME chunks.
 * Safe no-op for unsupported formats or when disabled.
 */
object MetadataStripperHelper {
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val PNG_STRIP_CHUNKS = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")

    @JvmStatic
    fun isEnabled(): Boolean = InuConfig.STRIP_MEDIA_METADATA.value

    @JvmStatic
    fun stripFileInPlace(file: File?): Boolean {
        if (!isEnabled() || file == null || !file.isFile || file.length() <= 16L) return false
        return try {
            val bytes = file.readBytes()
            val cleaned = stripBytes(bytes) ?: return false
            if (cleaned.size == bytes.size) return false
            file.writeBytes(cleaned)
            true
        } catch (t: Throwable) {
            FileLog.w("MetadataStripperHelper: failed for ${file.name}: ${t.message}")
            false
        }
    }

    @JvmStatic
    fun stripToCopy(source: File?, dest: File): File {
        if (!isEnabled() || source == null || !source.isFile) return source ?: dest
        return try {
            val bytes = source.readBytes()
            val cleaned = stripBytes(bytes) ?: return source
            dest.writeBytes(cleaned)
            dest
        } catch (t: Throwable) {
            FileLog.w("MetadataStripperHelper: copy failed for ${source.name}: ${t.message}")
            source
        }
    }

    private fun stripBytes(data: ByteArray): ByteArray? = when {
        isJpeg(data) -> stripJpeg(data)
        isPng(data) -> stripPng(data)
        else -> null
    }

    private fun isJpeg(d: ByteArray): Boolean =
        d.size >= 4 && d[0] == 0xFF.toByte() && d[1] == 0xD8.toByte()

    private fun isPng(d: ByteArray): Boolean =
        d.size >= 8 && PNG_SIGNATURE.indices.all { d[it] == PNG_SIGNATURE[it] }

    private fun stripJpeg(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        out.write(0xFF)
        out.write(0xD8)
        var i = 2
        while (i + 1 < data.size) {
            if ((data[i].toInt() and 0xFF) != 0xFF) {
                out.write(data, i, data.size - i)
                break
            }
            var markerIdx = i
            while (markerIdx < data.size && (data[markerIdx].toInt() and 0xFF) == 0xFF) {
                markerIdx++
            }
            if (markerIdx >= data.size) break
            val marker = data[markerIdx].toInt() and 0xFF
            // Start of Scan or End of Image -> copy remainder verbatim
            if (marker == 0xDA || marker == 0xD9) {
                out.write(data, i, data.size - i)
                break
            }
            // Standalone markers (RST0-RST7, TEM) have no length field
            if (marker in 0xD0..0xD7 || marker == 0x01) {
                out.write(data, i, markerIdx - i + 1)
                i = markerIdx + 1
                continue
            }
            if (markerIdx + 2 >= data.size) {
                out.write(data, i, data.size - i)
                break
            }
            val segLen = ((data[markerIdx + 1].toInt() and 0xFF) shl 8) or (data[markerIdx + 2].toInt() and 0xFF)
            val totalLen = (markerIdx + 1 - i) + segLen
            if (segLen < 2 || i + totalLen > data.size) {
                out.write(data, i, data.size - i)
                break
            }
            // Drop APP1 (0xE1: EXIF/XMP), APP13 (0xED: IPTC), and COM (0xFE: comments)
            val drop = marker == 0xE1 || marker == 0xED || marker == 0xFE
            if (!drop) {
                out.write(data, i, totalLen)
            }
            i += totalLen
        }
        return out.toByteArray()
    }

    private fun stripPng(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        out.write(data, 0, 8)
        var i = 8
        while (i + 12 <= data.size) {
            val len = ((data[i].toInt() and 0xFF) shl 24) or
                ((data[i + 1].toInt() and 0xFF) shl 16) or
                ((data[i + 2].toInt() and 0xFF) shl 8) or
                (data[i + 3].toInt() and 0xFF)
            if (len < 0 || i + 12L + len > data.size) {
                out.write(data, i, data.size - i)
                break
            }
            val type = String(data, i + 4, 4, Charsets.US_ASCII)
            val total = 12 + len
            if (type !in PNG_STRIP_CHUNKS) {
                out.write(data, i, total)
            }
            i += total
            if (type == "IEND") break
        }
        return out.toByteArray()
    }
}
