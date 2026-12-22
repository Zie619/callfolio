package app.callfolio.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs

class OggOpusTests {
    @get:Rule val tmp = TemporaryFolder()

    private class Page(val flags: Int, val granule: Long, val serial: Int, val sequence: Int, val packets: List<ByteArray>)

    /** Reads an Ogg file by the RFC, not with the code that wrote it, and checks every page's checksum bit by bit. */
    private fun pages(b: ByteArray): List<Page> {
        fun le(i: Int, n: Int) = (0 until n).sumOf { b.u8(i + it).toLong() shl (8 * it) }
        val out = mutableListOf<Page>()
        var at = 0
        while (at < b.size) {
            assertEquals("OggS", b.copyOfRange(at, at + 4).toString(Charsets.US_ASCII))
            assertEquals(0, b.u8(at + 4))
            val segments = b.u8(at + 26)
            val sizes = (0 until segments).map { b.u8(at + 27 + it) }
            assertTrue("these packets fit one segment each", sizes.all { it < 255 })
            var data = at + 27 + segments
            val packets = sizes.map { n -> b.copyOfRange(data, data + n).also { data += n } }

            val zeroed = b.copyOfRange(at, data).also { it.fill(0, 22, 26) }
            var crc = 0L
            for (x in zeroed) for (bit in 7 downTo 0) {
                val top = (crc shr 31) xor (x.toLong() shr bit and 1)
                crc = ((crc shl 1) and 0xFFFFFFFFL) xor (if (top == 1L) 0x04C11DB7L else 0L)
            }
            assertEquals("checksum of page ${out.size}", crc, le(at + 22, 4))

            out += Page(b.u8(at + 5), le(at + 6, 8), le(at + 14, 4).toInt(), le(at + 18, 4).toInt(), packets)
            at = data
        }
        return out
    }

    private fun wrap(raw: ByteArray): Pair<Double, File> {
        val out = tmp.root.resolve("out.ogg")
        val seconds = RecorderAudio.convert(tmp.newFile().apply { writeBytes(raw) }, RecorderAudio.Format.OPUS40, out)
        return seconds to out
    }

    @Test fun oggOpusHasTheRightPagesAndTheSamePackets() {
        val opus = fixture("call1.opus40")
        val (seconds, file) = wrap(opus)
        assertEquals(56.32, seconds, 0.0001)
        val pages = pages(file.readBytes())

        // First and last page marked, numbered without a gap, one stream.
        assertEquals(2, pages.first().flags)
        assertEquals(4, pages.last().flags)
        assertTrue(pages.drop(1).dropLast(1).all { it.flags == 0 })
        assertEquals(pages.indices.toList(), pages.map { it.sequence })
        assertEquals(1, pages.map { it.serial }.toSet().size)

        // OpusHead: version 1, mono, pre-skip 0, 16,000 Hz, gain 0, mapping 0. Then OpusTags. Each alone on its page.
        assertArrayEquals(ascii("OpusHead") + bytes(1, 1, 0, 0, 0x80, 0x3E, 0, 0, 0, 0, 0), pages[0].packets.single())
        assertArrayEquals(ascii("OpusTags") + bytes(9, 0, 0, 0) + ascii("Callfolio") + bytes(0, 0, 0, 0), pages[1].packets.single())
        assertEquals(listOf(0L, 0L), pages.take(2).map { it.granule })

        // The position counts 960 samples (20 ms at 48 kHz) for every packet so far, up to the exact length.
        val audio = pages.drop(2)
        var packets = 0
        for (p in audio) {
            packets += p.packets.size
            assertEquals(packets * 960L, p.granule)
        }
        assertEquals(2_816, packets)
        assertEquals(2_703_360L, audio.last().granule)
        assertArrayEquals(opus, audio.flatMap { it.packets }.fold(ByteArray(0)) { all, p -> all + p })
    }

    @Test fun aFullLastPageIsStillMarkedAsTheLast() {
        for (packets in listOf(1, 49, 50, 51, 100)) {
            val pages = pages(wrap(fixture("call1.opus40").copyOf(packets * 40)).second.readBytes())
            assertEquals("$packets packets", listOf(4), pages.map { it.flags }.filter { it != 0 && it != 2 })
            assertEquals(4, pages.last().flags)
            assertEquals(packets * 960L, pages.last().granule)
            assertTrue(pages.drop(2).all { it.packets.isNotEmpty() })
        }
    }

    @Test fun packetLengthsFollowTheirFirstByte() {
        assertEquals(960, OggOpusWriter.packetSamples(bytes(0x48)))             // SILK, 20 ms, one frame
        assertEquals(960, OggOpusWriter.packetSamples(bytes(0x4B, 0x41)))       // the same, padded
        assertEquals(2_880, OggOpusWriter.packetSamples(bytes(0x4B, 0x43)))     // three frames
        assertEquals(1_920, OggOpusWriter.packetSamples(bytes(0x49)))           // two frames
        assertEquals(2_880, OggOpusWriter.packetSamples(bytes(0x58)))           // SILK, 60 ms
        assertEquals(480, OggOpusWriter.packetSamples(bytes(0x60)))             // hybrid, 10 ms
        assertEquals(120, OggOpusWriter.packetSamples(bytes(0x80)))             // CELT, 2.5 ms
        assertNull(OggOpusWriter.packetSamples(ByteArray(0)))
        assertNull(OggOpusWriter.packetSamples(bytes(0x4B, 0x40)))              // no frames
        assertNull(OggOpusWriter.packetSamples(ByteArray(40) { -1 }))           // erased memory: 63 frames
    }

    @Test fun aDamagedPacketBecomesAGapAndManyAreAnError() {
        val opus = fixture("call1.opus40")
        val one = opus.copyOf().also { it.fill(-1, 400, 440) }
        val (seconds, file) = wrap(one)
        assertEquals(56.32, seconds, 0.0001)
        val packets = pages(file.readBytes()).drop(2).flatMap { it.packets }
        assertArrayEquals(bytes(0x48), packets[10])
        assertArrayEquals(opus.copyOfRange(440, 480), packets[11])

        val many = opus.copyOf().also { it.fill(-1, opus.size / 2, opus.size) }
        assertThrows(RecorderAudio.Failure.Decode::class.java) { wrap(many) }
        assertTrue("no half-made file is left", !tmp.root.resolve("out.ogg").exists())
        assertThrows(RecorderAudio.Failure.Decode::class.java) { wrap(ByteArray(0)) }
    }

    @Test fun wavIsKeptAndRawSamplesGetAHeader() {
        val samples = ByteArray(32_000 * 3) { (it % 251).toByte() }
        val raw = tmp.newFile("raw.pcm").apply { writeBytes(samples) }
        val wav = tmp.root.resolve("a.wav")
        assertEquals(3.0, RecorderAudio.convert(raw, RecorderAudio.Format.PCM16, wav), 0.0)
        assertEquals(44 + samples.size, wav.readBytes().size)

        assertEquals(RecorderAudio.Format.WAV, RecorderAudio.sniff(wav.readBytes(), RecorderFamily.ATS))
        val copy = tmp.root.resolve("b.wav")
        assertEquals(3.0, RecorderAudio.convert(wav, RecorderAudio.Format.WAV, copy), 0.0)
        assertArrayEquals(wav.readBytes(), copy.readBytes())

        // Another chunk before the audio, and a size that was never filled in.
        val b = wav.readBytes()
        val odd = b.copyOf(36) + ascii("LIST") + bytes(5, 0, 0, 0) + ByteArray(6) + ascii("data") + ByteArray(4) + samples
        wav.writeBytes(odd)
        assertEquals(3.0, RecorderAudio.convert(wav, RecorderAudio.Format.WAV, copy), 0.0)
        wav.writeBytes(b.copyOf(36))
        assertThrows(RecorderAudio.Failure.Decode::class.java) { RecorderAudio.convert(wav, RecorderAudio.Format.WAV, copy) }
    }

    /** An independent reader: skipped where ffmpeg is not installed. */
    @Test fun ffmpegDecodesWhatWeMake() {
        val ffmpeg = (System.getenv("PATH").orEmpty().split(":") + "/opt/homebrew/bin" + "/usr/local/bin")
            .map { File(it, "ffmpeg") }.firstOrNull { it.canExecute() }
        assumeTrue("ffmpeg is not installed", ffmpeg != null)
        fun decode(f: File, complain: String): ShortArray {
            val pcm = tmp.newFile()
            val errors = tmp.newFile()
            // -xerror and -err_detect: a wrong checksum or a damaged packet is a failure, not a warning.
            val p = ProcessBuilder(ffmpeg!!.path, "-v", complain, "-xerror", "-err_detect", "explode", "-i", f.path,
                "-f", "s16le", "-ac", "1", "-ar", "16000", "-y", pcm.path).redirectError(errors).start()
            assertEquals(errors.readText(), 0, p.waitFor())
            assertEquals("", errors.readText())
            val b = pcm.readBytes()
            return ShortArray(b.size / 2) { (b.u8(it * 2) or (b.u8(it * 2 + 1) shl 8)).toShort() }
        }
        val opus = decode(wrap(fixture("call1.opus40")).second, "warning")
        assertEquals(56.32, opus.size / 16_000.0, 0.01)
        val amr = tmp.root.resolve("c.amr")
        RecorderAudio.convert(tmp.newFile().apply { writeBytes(fixture("call1.amr")) }, RecorderAudio.Format.AMR, amr)
        // AMR files have no length in them, and ffmpeg warns about that every time.
        val fromAmr = decode(amr, "error")
        assertEquals(56.32, fromAmr.size / 16_000.0, 0.1)

        // Both fixtures are the same call, so the two decoded files have to be loud and quiet at the same moments.
        fun loudness(s: ShortArray) = s.toList().chunked(1_600).map { c -> c.sumOf { abs(it.toInt()) }.toDouble() / c.size }
        assertTrue("same call, correlation ${correlation(loudness(opus), loudness(fromAmr))}",
            correlation(loudness(opus), loudness(fromAmr)) > 0.9)
    }

    private fun correlation(a: List<Double>, b: List<Double>): Double {
        val n = minOf(a.size, b.size)
        val (x, y) = a.take(n) to b.take(n)
        val (mx, my) = x.average() to y.average()
        val xy = (0 until n).sumOf { (x[it] - mx) * (y[it] - my) }
        return xy / kotlin.math.sqrt(x.sumOf { (it - mx) * (it - mx) } * y.sumOf { (it - my) * (it - my) })
    }
}
