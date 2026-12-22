package app.callfolio.recorder

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File

/**
 * Whether this phone really decodes a file, by running its first seconds through Android's own decoder.
 * A recording is never deleted from the recorder unless this said yes; it is imported either way.
 */
internal object AudioCheck {
    private const val SECONDS = 5
    private const val WAIT_US = 10_000L

    fun decodes(file: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.path)
            val (track, format) = (0 until extractor.trackCount).map { it to extractor.getTrackFormat(it) }
                .first { it.second.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
            extractor.selectTrack(track)
            codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            codec.configure(format, null, null, 0)
            codec.start()
            soundComesOut(extractor, codec)
        } catch (_: Exception) {
            false
        } finally {
            codec?.release()
            extractor.release()
        }
    }

    private fun soundComesOut(extractor: MediaExtractor, codec: MediaCodec): Boolean {
        val info = MediaCodec.BufferInfo()
        val until = SystemClock.elapsedRealtime() + 10_000
        var allIn = false
        var decoded = 0L
        while (SystemClock.elapsedRealtime() < until) {
            val i = if (allIn) -1 else codec.dequeueInputBuffer(WAIT_US)
            if (i >= 0) {
                val n = extractor.readSampleData(checkNotNull(codec.getInputBuffer(i)), 0)
                allIn = n < 0 || extractor.sampleTime > SECONDS * 1_000_000L
                if (allIn) {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            val o = codec.dequeueOutputBuffer(info, WAIT_US)
            if (o >= 0) {
                decoded += info.size
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return decoded > 0
            }
        }
        return false
    }
}
