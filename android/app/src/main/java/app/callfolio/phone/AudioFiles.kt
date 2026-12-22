package app.callfolio.phone

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import app.callfolio.app
import app.callfolio.core.ApiError
import app.callfolio.core.Call
import app.callfolio.core.Keys
import app.callfolio.core.Resampler
import app.callfolio.core.SonioxClient
import app.callfolio.core.SpeechPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** Keeps call audio inside the app (never next to the notes) and deletes it after a number of days. */
class AudioFiles(private val context: Context) {
    val dir: File get() = File(context.filesDir, "audio").apply { mkdirs() }

    fun file(call: Call): File? = call.audioFilename?.let { File(dir, it) }?.takeIf { it.exists() }
    fun bytesUsed(): Long = dir.listFiles().orEmpty().sumOf { it.length() }

    /** Copies an audio file into the app: from the file picker, a share sheet or the phone's own call recordings. */
    suspend fun import(uri: Uri, source: String): Call = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "Audio"
        var modified = 0L // when the recording ended, as far as the sender says
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 }?.let { modified = c.getLong(it) }
                if (modified <= 0) c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED).takeIf { it >= 0 }?.let { modified = c.getLong(it) * 1000 }
            }
        }
        val extension = name.substringAfterLast('.', "").lowercase().takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
            ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri)) ?: "m4a"
        val id = UUID.randomUUID().toString()
        val dest = File(dir, "$id.$extension")
        try {
            val input = resolver.openInputStream(uri) ?: throw ApiError.Failed("$name could not be opened.")
            input.use { from -> dest.outputStream().use { from.copyTo(it) } }
            val seconds = duration(dest)
            if (seconds < 0.5) throw ApiError.NoAudio(name)
            if (modified <= 0) modified = dateInside(dest)
            val now = System.currentTimeMillis()
            // A recording is stamped when it ends.
            val start = if (modified in 1..now) modified - (seconds * 1000).toLong() else now
            Call(id, start, now, source, name, dest.name, seconds)
        } catch (e: CancellationException) {
            dest.delete()
            throw e
        } catch (e: Exception) {
            dest.delete()
            throw when {
                e is ApiError -> e
                e is java.io.IOException && dir.usableSpace < 50_000_000 -> ApiError.Failed("$name was not imported: this phone is almost full.")
                e is java.io.FileNotFoundException || e.cause is java.io.FileNotFoundException -> ApiError.Failed("$name is no longer there, or the app that shared it does not let Callfolio open it.")
                else -> ApiError.Failed("$name could not be read: ${e.message}")
            }
        }
    }

    /** The date some recorders write into the file, or 0. Many leave the format's zero date there, in 1904 or 1970. */
    private fun dateInside(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.path)
            val text = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE).orEmpty().take(15)
            val time = LocalDateTime.parse(text, DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
            if (time.year >= 2000) time.toInstant(ZoneOffset.UTC).toEpochMilli() else 0
        } catch (_: Exception) {
            0
        } finally {
            r.release()
        }
    }

    fun duration(file: File): Double {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.path)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            r.release()
        }
    }

    /**
     * Part of a file as mono samples at 16,000 a second, decoded by Android. No noise reduction: it hurts speech
     * recognition.
     */
    suspend fun samples(file: File, from: Double, to: Double): FloatArray = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
                ?: throw ApiError.Failed("The file has no audio track.")
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            if (from > 0) extractor.seekTo((from * 1_000_000).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            codec.configure(format, null, null, 0)
            codec.start()
            decode(extractor, codec, from, to)
        } catch (e: IllegalStateException) {
            throw ApiError.Failed("Android could not decode the audio. ${e.message.orEmpty()}")
        } catch (e: java.io.IOException) {
            throw ApiError.Failed("Android could not decode the audio. ${e.message.orEmpty()}")
        } finally {
            codec?.release()
            extractor.release()
        }
    }

    private suspend fun decode(extractor: MediaExtractor, codec: MediaCodec, from: Double, to: Double): FloatArray {
        val wanted = ((to - from) * SpeechPlan.RATE).toInt()
        val info = MediaCodec.BufferInfo()
        var out: Resampler? = null
        var rate = 0
        var channels = 1
        var float = false
        var allIn = false
        var idle = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val i = if (allIn) -1 else codec.dequeueInputBuffer(5_000)
            if (i >= 0) {
                val n = extractor.readSampleData(checkNotNull(codec.getInputBuffer(i)), 0)
                if (n < 0) {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    allIn = true
                } else {
                    codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            val o = codec.dequeueOutputBuffer(info, 5_000)
            // After the last input, a decoder that stays silent for 10 seconds is stuck.
            if (o >= 0) idle = 0 else if (allIn && ++idle > 2_000) throw ApiError.Failed("Android could not decode the audio.")
            if (o < 0) continue
            if (info.size > 0) {
                val f = codec.getOutputFormat(o)
                val newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                if (out == null) { rate = newRate; out = Resampler(rate, min(wanted, 90 * 60 * SpeechPlan.RATE), wanted) }
                val buffer = checkNotNull(codec.getOutputBuffer(o))
                val early = ((from - info.presentationTimeUs / 1_000_000.0) * rate).toInt().coerceAtLeast(0)
                if (float) {
                    val s = buffer.asFloatBuffer()
                    for (frame in early until s.remaining() / channels) { var v = 0f; for (c in 0 until channels) v += s[frame * channels + c]; out.add(v / channels) }
                } else {
                    val s = buffer.asShortBuffer()
                    for (frame in early until s.remaining() / channels) { var v = 0; for (c in 0 until channels) v += s[frame * channels + c]; out.add(v / (32768f * channels)) }
                }
            }
            codec.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || out?.isFull == true) return out?.finish() ?: FloatArray(0)
        }
    }

    /**
     * At app start: a recording that was cut off, by a crash or an empty battery, becomes a call after all. Half-copied
     * files are removed.
     */
    fun recover() {
        val known = app.calls.calls.value.mapNotNull { it.audioFilename }.toSet()
        for (f in dir.listFiles().orEmpty()) {
            val id = f.nameWithoutExtension.removePrefix(RecordService.PREFIX)
            if (f.name in known || f.name == RecordService.current || app.calls.knows(id)) continue
            val age = System.currentTimeMillis() - f.lastModified()
            if (f.name.startsWith(RecordService.PREFIX)) {
                val seconds = duration(f)
                if (seconds > 0.5) {
                    app.pipeline.add(Call(id, f.lastModified() - (seconds * 1000).toLong(), System.currentTimeMillis(), "record", "Recording", f.name, seconds))
                } else {
                    f.delete()
                }
            } else if (age > TimeUnit.HOURS.toMillis(1)) {
                f.delete()
            }
        }
    }

    /** Deletes audio older than the setting. Notes and transcripts stay, and so does audio that has no transcript yet. */
    fun deleteExpired() {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(app.settings.value.keepAudioDays.toLong())
        for (call in app.calls.calls.value) {
            if (call.audioFilename != null && call.hasTranscript && call.importedAt < cutoff && !call.status.isWorking) {
                File(dir, call.audioFilename).delete()
                app.calls.note(call.id) { it.copy(audioFilename = null) }
            }
        }
    }

    fun delete(call: Call) {
        call.audioFilename?.let { File(dir, it).delete() }
        app.calls.delete(call.id)
        // Audio still waiting at Soniox goes too.
        val key = app.keys.get(Keys.SONIOX) ?: return
        if (call.remoteJobId != null || call.remoteFileId != null) app.scope.launch { SonioxClient(key).cleanUp(call.remoteJobId, call.remoteFileId) }
    }
}
