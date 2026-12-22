package app.callfolio.recorder

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Turns a recording downloaded from the recorder into a file Android can play and decode. The audio itself is not re-encoded. */
object RecorderAudio {
    /** [extension]: of the playable file; null when there is none to make. */
    enum class Format(val label: String, val extension: String?) {
        /** sz / sz2: back-to-back raw Opus packets, 40 bytes each, 20 ms, 16 kHz mono. */
        OPUS40("Opus", "ogg"),
        /** esp32: an AMR file. Android decodes these itself. */
        AMR("AMR", "amr"),
        WAV("WAV", "wav"),
        /** ats: Actions' ASC codec, 82-byte frames starting 5B 50. No open decoder. */
        ASC("ASC (Actions codec)", null),
        /** Raw 16-bit PCM, 16 kHz mono (a guess for Voice_Recorder units: 32,000 bytes per second). */
        PCM16("PCM", "wav"),
        UNKNOWN("unknown", null),
    }

    sealed class Failure(message: String) : Exception(message) {
        class Unsupported(val format: Format) : Failure(
            if (format == Format.ASC) "This recorder stores audio in ASC, a format only the official app can decode. Callfolio kept the file."
            else "Callfolio can't read this recorder's audio format (${format.label}). Callfolio kept the file."
        )
        class Decode(why: String) : Failure("Could not decode the recording: $why")
    }

    /** How much of a file [sniff] looks at. */
    const val HEAD = 82 * 64

    /** Looks at the bytes, not the family: the family table comes from the official app and is unverified. */
    fun sniff(data: ByteArray, family: RecorderFamily?, bytesPerSec: Double = 0.0): Format {
        val b = if (data.size > HEAD) data.copyOf(HEAD) else data
        return when {
            b.startsWith("#!AMR") -> Format.AMR
            b.startsWith("RIFF") && b.size >= 12 && b.copyOfRange(8, 12).startsWith("WAVE") -> Format.WAV
            looksLikeASC(b) -> Format.ASC
            looksLikeOpus40(b) -> Format.OPUS40
            family == RecorderFamily.ESP32 -> Format.AMR
            bytesPerSec >= 32_000 -> Format.PCM16
            else -> Format.UNKNOWN
        }
    }

    /** ASC frames: `5B 50` then 80 bytes, repeating every 82 bytes. */
    internal fun looksLikeASC(b: ByteArray): Boolean {
        fun frameAt(i: Int) = i + 1 < b.size && b.u8(i) == 0x5B && b.u8(i + 1) == 0x50
        val frames = minOf(b.size / 82, 40)
        if (frames < 2) return frameAt(0)
        return (0 until frames).count { frameAt(it * 82) } >= frames * 0.8
    }

    /**
     * Fixed 40-byte Opus packets from one encoder share the same TOC config (top 5 bits of the first byte),
     * mono. CBR pads with code-3 packets, so the low bits vary.
     */
    internal fun looksLikeOpus40(b: ByteArray): Boolean {
        val packets = minOf(b.size / PACKET, 60)
        if (packets < 2) return false
        val toc = (0 until packets).map { b.u8(it * PACKET) }
        val top = toc.groupingBy { it shr 3 }.eachCount().values.max()
        return top >= packets * 0.9 && toc.count { it and 0x04 == 0 } >= packets * 0.9
    }

    /** Makes the playable file for [raw] at [dest]. Returns the length in seconds. */
    fun convert(raw: File, format: Format, dest: File): Double {
        dest.delete()
        if (format.extension == null) throw Failure.Unsupported(format)
        try {
            raw.inputStream().buffered().use { input ->
                return when (format) {
                    Format.OPUS40 -> wrapOpus40(input, dest)
                    Format.AMR -> copyAMR(input, dest)
                    Format.WAV -> wavSeconds(raw).also { raw.copyTo(dest) }
                    else -> wrapPCM16(input, raw.length(), dest)
                }
            }
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }

    // MARK: Opus

    private const val PACKET = 40

    private fun wrapOpus40(input: InputStream, dest: File): Double {
        var packets = 0
        var damaged = 0
        val ogg = OggOpusWriter(dest.outputStream().buffered(), inputSampleRate = 16_000)
        ogg.use {
            while (true) {
                val p = input.readUpTo(PACKET)
                if (p.size < PACKET) break
                packets++
                val samples = OggOpusWriter.packetSamples(p)
                if (samples != null) {
                    ogg.add(p, samples)
                } else {
                    // One bad packet would make Android refuse the whole file. An empty 20 ms packet keeps the
                    // timing, and the decoder fills the gap.
                    damaged++
                    ogg.add(bytes(0x48), 960)
                }
            }
            if (packets == 0) throw Failure.Decode("the file is empty")
            if (damaged > packets / 10) throw Failure.Decode("$damaged of $packets audio packets are damaged")
        }
        return ogg.samples / 48_000.0
    }

    // MARK: AMR

    /** Bytes after the 1-byte frame header, by frame type; -1: not a valid type. */
    private val amrNBSizes = intArrayOf(12, 13, 15, 17, 19, 20, 26, 31, 5, 6, 5, 5, 0, 0, 0, 0)
    private val amrWBSizes = intArrayOf(17, 23, 32, 36, 40, 46, 50, 58, 60, 5, -1, -1, -1, -1, -1, 0)

    /**
     * An AMR file ("#!AMR\n" narrowband, or "#!AMR-WB\n" wideband), or bare narrowband frames, which get the header
     * Android needs. Copies whole 20 ms frames only: Android reports an error at a frame cut off at the end.
     */
    private fun copyAMR(input: InputStream, dest: File): Double {
        val narrow = "#!AMR\n".toByteArray()
        val wide = "#!AMR-WB\n".toByteArray()
        input.mark(16)
        val start = input.readUpTo(wide.size)
        val header = listOf(wide, narrow).firstOrNull { start.startsWith(it.toString(Charsets.US_ASCII)) }
        input.reset()
        header?.let { input.readUpTo(it.size) }

        val sizes = if (header === wide) amrWBSizes else amrNBSizes
        var frames = 0
        dest.outputStream().buffered().use { out ->
            out.write(header ?: narrow)
            while (true) {
                val toc = input.read()
                if (toc < 0) break
                val size = sizes[(toc shr 3) and 0x0F]
                val body = if (size >= 0) input.readUpTo(size) else break
                if (body.size < size) break
                out.write(toc)
                out.write(body)
                frames++
            }
        }
        if (frames == 0) throw Failure.Decode("no AMR frames found")
        return frames * 0.02
    }

    // MARK: WAV and PCM

    /** The length a WAV file says it has, or has room for if it was cut short or never finished. */
    private fun wavSeconds(raw: File): Double {
        raw.inputStream().buffered().use { input ->
            input.readUpTo(12)
            var bytesPerSec = 0L
            var at = 12L
            while (true) {
                val head = input.readUpTo(8)
                if (head.size < 8) break
                at += 8
                val size = le32(head, 4)
                if (head.startsWith("data")) {
                    if (bytesPerSec == 0L) break
                    val there = raw.length() - at
                    return (if (size in 1..there) size else there).toDouble() / bytesPerSec
                }
                val body = input.readUpTo((size + size % 2).coerceAtMost(4_096).toInt())
                if (head.startsWith("fmt ") && body.size >= 12) bytesPerSec = le32(body, 8)
                val rest = size + size % 2 - body.size
                if (rest > 0) input.skipFully(rest)
                at += size + size % 2
            }
        }
        throw Failure.Decode("the WAV file has no audio in it")
    }

    private fun wrapPCM16(input: InputStream, size: Long, dest: File): Double {
        val data = size - size % 2
        if (data == 0L) throw Failure.Decode("the file is empty")
        dest.outputStream().buffered().use { out ->
            out.write("RIFF".toByteArray()); out.le32(36 + data); out.write("WAVE".toByteArray())
            // 16-bit PCM, 1 channel, 16,000 samples and 32,000 bytes a second, 2 bytes a sample.
            out.write("fmt ".toByteArray()); out.le32(16)
            out.write(bytes(1, 0, 1, 0)); out.le32(16_000); out.le32(32_000); out.write(bytes(2, 0, 16, 0))
            out.write("data".toByteArray()); out.le32(data)
            input.copyTo(out)
        }
        return data / 32_000.0
    }

    // MARK: Helpers

    private fun ByteArray.startsWith(ascii: String) =
        size >= ascii.length && ascii.indices.all { u8(it) == ascii[it].code }

    private fun InputStream.skipFully(n: Long) {
        var left = n
        while (left > 0 && read() >= 0) left -= 1 + skip(left - 1)
    }

    private fun le32(b: ByteArray, i: Int): Long =
        b.u8(i).toLong() or (b.u8(i + 1).toLong() shl 8) or (b.u8(i + 2).toLong() shl 16) or (b.u8(i + 3).toLong() shl 24)

    private fun OutputStream.le32(v: Long) = write(bytes(v.toInt(), (v shr 8).toInt(), (v shr 16).toInt(), (v shr 24).toInt()))
}

/** Reads [n] bytes, or fewer at the end of the file. (InputStream.readNBytes needs Android 13.) */
internal fun InputStream.readUpTo(n: Int): ByteArray {
    val b = ByteArray(n)
    var got = 0
    while (got < n) {
        val r = read(b, got, n - got)
        if (r < 0) break
        got += r
    }
    return if (got == n) b else b.copyOf(got)
}
