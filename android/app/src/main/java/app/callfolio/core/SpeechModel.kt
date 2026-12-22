package app.callfolio.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** One file of a speech model, pinned to an exact revision and checksum. */
class ModelFile(val name: String, val url: String, val size: Long, val sha256: String)

private const val VOCABULARY_SHA256 = "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"

private fun whisper(repo: String, revision: String, prefix: String, encoder: Pair<Long, String>, decoder: Pair<Long, String>): List<ModelFile> {
    val at = "https://huggingface.co/$repo/resolve/$revision/$prefix"
    return listOf(
        ModelFile("encoder.onnx", "$at-encoder.int8.onnx", encoder.first, encoder.second),
        ModelFile("decoder.onnx", "$at-decoder.int8.onnx", decoder.first, decoder.second),
        ModelFile("tokens.txt", "$at-tokens.txt", 816_730, VOCABULARY_SHA256),
    )
}

/**
 * The speech models Callfolio can run on the phone. What gets downloaded is exactly what was reviewed, even if the
 * repository changes later.
 */
@Serializable
enum class SpeechModel(val label: String, val detail: String, val fixedLanguage: String?, val files: List<ModelFile>) {
    SMALL(
        "Small", "Light and quick. Fine for clear English.", null,
        whisper(
            "csukuangfj/sherpa-onnx-whisper-small", "8f3c18b358db4d1f2fc1eae49d75cd20989e4309", "small",
            112_442_483L to "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9",
            262_226_114L to "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee",
        ),
    ),
    TURBO(
        "Large v3 Turbo", "The most accurate, about 100 languages. For phones with 8 GB of memory or more.", null,
        whisper(
            "csukuangfj/sherpa-onnx-whisper-turbo", "2ca6ff69fc878651b770880507669577ac41c2ff", "turbo",
            674_716_297L to "b02dcdf54f348741e93fe732b67d933c8dcb6735655f710640143081db38878b",
            361_080_764L to "20accd02388482eb3a46bd615631adfdc85e1eb2c7db9ea3f02a40ffe6b81547",
        ),
    ),
    HEBREW(
        "Hebrew (ivrit.ai)", "Large v3 Turbo trained on Hebrew by ivrit.ai. For phones with 8 GB of memory or more.", "he",
        whisper(
            "Ibrerhim/sherpa-ivrit-whisper", "9fc3559a8040b2a4937132753f0ddeb9469e2e80", "ivrit",
            674_622_347L to "41b70537363ee9bcbc7d547c3961b30eb4428a91afeda822d0d74773830def76",
            361_070_805L to "c7c1a36d901a148e2578a4dc53514437c1cf37e94f04544ae383d7629afc5217",
        ),
    );

    val megabytes: Int get() = ((files + VOICES).sumOf { it.size } / 1_000_000).toInt()

    companion object {
        /** Works out who is speaking. Shared by all models. */
        val VOICES = listOf(
            ModelFile(
                "segmentation.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/9403a6902bb58e3d5ae8c7e77c3422de279db2e0/model.onnx",
                5_992_913, "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079",
            ),
            ModelFile(
                "voices.onnx",
                "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/7829dca2f727a909e19d85983779c16db91a8f98/wespeaker_en_voxceleb_resnet34_LM.onnx",
                26_530_589, "ce2c5db3fb2c438f1d58de35577c951bc27ea0d41ef74968de4a480a1a59e39b",
            ),
        )
    }
}

/** Downloads and deletes speech models, for Settings. */
class SpeechStore(private val root: File, private val scope: CoroutineScope) {
    data class State(val downloading: SpeechModel? = null, val fraction: Float = 0f, val error: String? = null, val ready: Set<SpeechModel> = emptySet())

    private val state = MutableStateFlow(State(ready = SpeechModel.entries.filter(::isReady).toSet()))
    val flow: StateFlow<State> = state
    private var job: Job? = null

    fun folder(model: SpeechModel) = File(root, model.name.lowercase())
    val voices: File get() = File(root, "voices")

    /** A file gets its final name only when it is complete and its checksum is right. */
    fun isReady(model: SpeechModel): Boolean =
        model.files.all { File(folder(model), it.name).exists() } && SpeechModel.VOICES.all { File(voices, it.name).exists() }

    fun download(model: SpeechModel) {
        if (state.value.downloading != null) return
        state.value = state.value.copy(downloading = model, fraction = 0f, error = null)
        job = scope.launch {
            var error: String? = null
            try {
                val files = SpeechModel.VOICES.map { it to voices } + model.files.map { it to folder(model) }
                fetch(files) { state.value = state.value.copy(fraction = it) }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                error = "The download stopped. ${e.message} Tap Download to go on."
            }
            state.value = State(error = error, ready = SpeechModel.entries.filter(::isReady).toSet())
        }
    }

    fun cancel() { job?.cancel() }

    fun delete(model: SpeechModel) {
        folder(model).deleteRecursively()
        if (SpeechModel.entries.none { folder(it).exists() }) voices.deleteRecursively()
        state.value = state.value.copy(ready = SpeechModel.entries.filter(::isReady).toSet())
    }

    /** Files that already arrived are kept, and a half file goes on from where it stopped. */
    internal suspend fun fetch(files: List<Pair<ModelFile, File>>, onFraction: (Float) -> Unit) {
        val total = files.sumOf { it.first.size }.toFloat()
        var done = 0L
        for ((f, dir) in files) {
            dir.mkdirs()
            val dest = File(dir, f.name)
            if (!dest.exists()) {
                val part = File(dir, "${f.name}.part")
                if (part.length() > f.size) part.delete()
                if (part.length() < f.size) {
                    val r = Request.Builder().url(f.url)
                    if (part.length() > 0) r.header("Range", "bytes=${part.length()}-")
                    Http.open(r.build(), "Hugging Face") { response ->
                        val resumed = response.code == 206
                        FileOutputStream(part, resumed).use { out ->
                            val buffer = ByteArray(1 shl 16)
                            var have = if (resumed) part.length() else 0L
                            response.body.byteStream().use { input ->
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    have += n
                                    if (have > f.size) throw ApiError.Failed("A file is larger than it should be.")
                                    out.write(buffer, 0, n)
                                    onFraction((done + have) / total)
                                }
                            }
                        }
                    }
                }
                if (part.length() < f.size) throw ApiError.Failed("A file arrived incomplete.")
                if (sha256(part) != f.sha256) {
                    part.delete()
                    throw ApiError.Failed("A file did not match its checksum and was thrown away.")
                }
                check(part.renameTo(dest)) { "The phone could not store the model." }
            }
            done += f.size
            onFraction(done / total)
        }
    }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
