package app.callfolio.recorder

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream

/**
 * Puts raw Opus packets into an Ogg Opus file (RFC 3533 and RFC 7845), mono, without touching the audio.
 * The headers go out at once; [close] writes the last page.
 */
class OggOpusWriter(private val out: OutputStream, inputSampleRate: Int) : Closeable {
    private val page = ByteArrayOutputStream()
    private val packetSizes = mutableListOf<Int>()
    private var sequence = 0

    /** Samples so far at 48 kHz, the clock Ogg Opus always counts in, whatever the recording's own rate. */
    var samples = 0L
        private set

    init {
        // Pre-skip 0: the recorder does not say how much of the start is encoder warm-up, so nothing is cut
        // and the length stays exactly that of the packets.
        writePage("OpusHead".toByteArray() + bytes(1, 1) + le16(0) + le32(inputSampleRate) + le16(0) + bytes(0), FIRST)
        val vendor = "Callfolio".toByteArray()
        writePage("OpusTags".toByteArray() + le32(vendor.size) + vendor + le32(0), 0)
    }

    /** [packetSamples]: the packet's length at 48 kHz. */
    fun add(packet: ByteArray, packetSamples: Int) {
        require(packet.size < 255)
        // Written when the next packet arrives, so the last page is still here to be marked as the last.
        if (packetSizes.size == PACKETS_PER_PAGE) flush(0)
        page.write(packet)
        packetSizes += packet.size
        samples += packetSamples
    }

    override fun close() {
        flush(LAST)
        out.close()
    }

    private fun flush(flags: Int) {
        writePage(page.toByteArray(), flags, packetSizes, samples)
        page.reset()
        packetSizes.clear()
    }

    /** One page. Every packet is shorter than 255 bytes (the headers too), so each takes a single length byte. */
    private fun writePage(body: ByteArray, flags: Int, sizes: List<Int> = listOf(body.size), granule: Long = 0) {
        val b = "OggS".toByteArray() + bytes(0, flags) + le32(granule.toInt()) + le32((granule shr 32).toInt()) +
            le32(SERIAL) + le32(sequence++) + le32(0) + bytes(sizes.size) + bytes(*sizes.toIntArray()) + body
        le32(crc(b)).copyInto(b, CRC_AT)
        out.write(b)
    }

    companion object {
        private const val FIRST = 2
        private const val LAST = 4
        private const val CRC_AT = 22
        private const val SERIAL = 1

        /** One second of 20 ms packets, the usual page length. */
        private const val PACKETS_PER_PAGE = 50

        private val crcTable = IntArray(256) { i ->
            var r = i shl 24
            repeat(8) { r = if (r < 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
            r
        }

        /** Ogg's own CRC-32: no reflection, starts at 0, no final inversion (java.util.zip.CRC32 differs in all three). */
        fun crc(b: ByteArray): Int = b.fold(0) { r, x -> (r shl 8) xor crcTable[(r ushr 24) xor (x.toInt() and 0xFF)] }

        /** The packet's length in samples at 48 kHz, from its first bytes (RFC 6716, section 3.1). Null: not a valid packet. */
        fun packetSamples(p: ByteArray): Int? {
            if (p.isEmpty()) return null
            val config = p.u8(0) shr 3
            val frame = when {
                config < 12 -> listOf(480, 960, 1920, 2880)[config and 3]   // SILK
                config < 16 -> listOf(480, 960)[config and 1]               // hybrid
                else -> listOf(120, 240, 480, 960)[config and 3]            // CELT
            }
            val count = when (p.u8(0) and 3) {
                0 -> 1
                1, 2 -> 2
                else -> if (p.size > 1) p.u8(1) and 0x3F else 0
            }
            return (frame * count).takeIf { it in 1..5760 }   // 120 ms at most
        }

        private fun le16(v: Int) = bytes(v, v shr 8)
        private fun le32(v: Int) = bytes(v, v shr 8, v shr 16, v shr 24)
    }
}
