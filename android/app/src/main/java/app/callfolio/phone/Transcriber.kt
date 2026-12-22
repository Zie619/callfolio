package app.callfolio.phone

import android.app.ActivityManager
import android.content.Context
import app.callfolio.app
import app.callfolio.core.ApiError
import app.callfolio.core.SpeechModel
import app.callfolio.core.SpeechPlan
import app.callfolio.core.SpeechStore
import app.callfolio.core.Transcript
import app.callfolio.core.Turn
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

/**
 * Speech to text on the phone: Pyannote for who is speaking, Whisper for the words. Free, needs no key, and the audio
 * never leaves the device.
 */
class Transcriber(private val context: Context, private val store: SpeechStore) {
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    suspend fun transcribe(file: File, durationSec: Double, model: SpeechModel, language: String?, onStatus: (String) -> Unit): Transcript =
        withContext(Dispatchers.Default) {
            if (!store.isReady(model)) throw ApiError.MissingKey("Download the ${model.label} speech model in Settings first (${model.megabytes} MB, once).")
            checkMemory(model)
            // All the samples of a call are in memory at once, to tell the speakers apart. A call too long for that is
            // done in parts, without speaker names.
            val fits = Runtime.getRuntime().maxMemory() * 0.6 / 4 / SpeechPlan.RATE
            val part = if (durationSec <= fits) durationSec + 1 else min(fits, 20 * 60.0)
            val heard = mutableListOf<Pair<Turn, String>>()
            var recognizer: OfflineRecognizer? = null
            var spoken = model.fixedLanguage ?: language
            try {
                var from = 0.0
                while (from < durationSec) {
                    onStatus("Preparing the audio")
                    val samples = app.audio.samples(file, from, from + part)
                    if (samples.isEmpty()) break
                    val pieces = if (part > durationSec) {
                        onStatus("Working out who is speaking")
                        SpeechPlan.pieces(diarize(samples) { onStatus("Working out who is speaking · $it%") }, samples)
                    } else {
                        SpeechPlan.whole(samples)
                    }
                    if (pieces.isNotEmpty()) {
                        val whisper = recognizer ?: run {
                            onStatus("Loading the speech model")
                            OfflineRecognizer(config = config(model, spoken)).also { recognizer = it }
                        }
                        if (spoken == null) {
                            spoken = detect(whisper, pieces, samples)
                            whisper.setConfig(config(model, spoken))
                        }
                        for (p in pieces) {
                            currentCoroutineContext().ensureActive()
                            onStatus("Transcribing on this phone · ${((from + p.start) / durationSec * 100).toInt().coerceIn(0, 99)}%")
                            val text = SpeechPlan.clean(hear(whisper, p, samples).first)
                            heard += p.copy(start = from + p.start, end = from + p.end) to text
                        }
                    }
                    from += part
                }
            } finally {
                recognizer?.release()
            }
            SpeechPlan.transcript(heard, spoken)
        }

    /** Better to say it than to be stopped by Android in the middle. */
    private fun checkMemory(model: SpeechModel) {
        val info = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val needed = model.files.sumOf { it.size } * 11 / 10
        if (info.availMem < needed) {
            throw ApiError.Failed("The ${model.label} speech model needs ${needed / 1_000_000} MB of free memory and this phone has ${info.availMem / 1_000_000} MB. Close other apps and tap Retry, or pick a smaller model.")
        }
    }

    private fun config(model: SpeechModel, language: String?): OfflineRecognizerConfig {
        val dir = store.folder(model)
        return OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(File(dir, "encoder.onnx").path, File(dir, "decoder.onnx").path, language = language.orEmpty(), task = "transcribe"),
                tokens = File(dir, "tokens.txt").path,
                numThreads = threads,
                modelType = "whisper",
            ),
        )
    }

    private fun hear(whisper: OfflineRecognizer, p: Turn, samples: FloatArray): Pair<String, String> {
        // A little air around each piece, so the first and last sounds are not cut.
        val a = ((p.start - 0.15) * SpeechPlan.RATE).toInt().coerceAtLeast(0)
        val b = ((p.end + 0.15) * SpeechPlan.RATE).toInt().coerceAtMost(samples.size)
        val stream = whisper.createStream()
        try {
            // The library stops at 6 tokens per second of audio unless told otherwise. That suits English; Hebrew, Arabic
            // and others take more tokens per word and would lose the end of every piece.
            stream.setOption("max_tokens_per_second", "25")
            stream.setOption("max_context_tokens", "-1")
            stream.acceptWaveform(samples.copyOfRange(a, b), SpeechPlan.RATE)
            whisper.decode(stream)
            val r = whisper.getResult(stream)
            return r.text to r.lang.filter { it.isLetter() }
        } finally {
            stream.release()
        }
    }

    /** The language of the three longest pieces. A short "okay" alone would often be taken for another language. */
    private fun detect(whisper: OfflineRecognizer, pieces: List<Turn>, samples: FloatArray): String? =
        pieces.sortedByDescending { it.length }.take(3).map { hear(whisper, it, samples).second }.filter { it.length in 2..3 }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    private fun diarize(samples: FloatArray, onPercent: (Int) -> Unit): List<Turn> {
        val d = OfflineSpeakerDiarization(
            config = OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(File(store.voices, "segmentation.onnx").path), numThreads = threads,
                ),
                embedding = SpeakerEmbeddingExtractorConfig(File(store.voices, "voices.onnx").path, numThreads = threads),
                clustering = FastClusteringConfig(numClusters = -1, threshold = 0.5f),
            ),
        )
        try {
            return d.processWithCallback(samples, { done, all, _ -> onPercent(done * 100 / all.coerceAtLeast(1)); 0 })
                .map { Turn(it.speaker, it.start.toDouble(), it.end.toDouble()) }
        } finally {
            d.release()
        }
    }
}
