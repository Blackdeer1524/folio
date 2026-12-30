package com.allient.folio

import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** Lossless RGBA PNG, one row at a time: an infinite canvas need not fit in a single bitmap. */
internal object PngRows {
    // Bounds row buffers too (ARGB pixels + RGBA bytes), independently of the image's area.
    const val MAX_WIDTH = 1_048_576

    fun write(output: OutputStream, width: Int, height: Int, row: (Int, IntArray) -> Unit) {
        require(width in 1..MAX_WIDTH && height > 0)
        val target = DataOutputStream(output)
        target.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        fun chunk(kind: String, data: ByteArray, offset: Int = 0, length: Int = data.size) {
            val type = kind.toByteArray(Charsets.US_ASCII)
            target.writeInt(length)
            target.write(type)
            target.write(data, offset, length)
            val crc = CRC32().apply { update(type); update(data, offset, length) }
            target.writeInt(crc.value.toInt())
        }
        chunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
            .put(8.toByte()).put(6.toByte()).put(0.toByte()).put(0.toByte()).put(0.toByte()).array())
        val idat = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()))
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                chunk("IDAT", bytes, offset, length)
            }
        }
        val deflater = Deflater()
        try {
            val compressed = DeflaterOutputStream(idat, deflater, 32 * 1024)
            val pixels = IntArray(width)
            val bytes = ByteArray(1 + width * 4)
            bytes[0] = 1 // Sub filter: repeated paper colours compress well without retaining the previous row.
            for (y in 0 until height) {
                row(y, pixels)
                var previous = 0
                for (x in pixels.indices) {
                    val pixel = pixels[x]
                    val at = 1 + x * 4
                    bytes[at] = ((pixel ushr 16 and 255) - (previous ushr 16 and 255)).toByte()
                    bytes[at + 1] = ((pixel ushr 8 and 255) - (previous ushr 8 and 255)).toByte()
                    bytes[at + 2] = ((pixel and 255) - (previous and 255)).toByte()
                    bytes[at + 3] = ((pixel ushr 24) - (previous ushr 24)).toByte()
                    previous = pixel
                }
                compressed.write(bytes)
            }
            compressed.finish()
        } finally { deflater.end() }
        chunk("IEND", byteArrayOf())
    }
}
