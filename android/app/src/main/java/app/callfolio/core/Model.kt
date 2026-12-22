package app.callfolio.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

@Serializable
data class TranscriptSegment(
    val id: Int,
    /** Raw speaker label from the transcription ("1", "2"…); null when there are no speaker labels. */
    val speaker: String? = null,
    val startMs: Int,
    val endMs: Int,
    /** What the speech recognition heard, in the language that was spoken. */
    val text: String,
    /** English translation; null until translated, or when notes are in the language of the call. */
    val english: String? = null,
) {
    val englishOrOriginal: String get() = english ?: text
}

@Serializable
data class Transcript(
    val provider: String,
    val segments: List<TranscriptSegment>,
    val hasSpeakers: Boolean,
    /** Two-letter code of the main language. */
    val language: String? = null,
) {
    val speakerLabels: List<String> get() = segments.mapNotNull { it.speaker }.distinct()
    val plainText: String get() = segments.joinToString(" ") { it.text }

    /** Every line has its English version. */
    val isTranslated: Boolean get() = segments.all { it.english != null }
    val spokenLanguage: String get() = language ?: "en"

    /**
     * Lines to translate into English. In a call in a non-Latin script, a line in Latin letters is already
     * English; in a Spanish or French call the letters say nothing, so every line goes.
     */
    fun lineNeedsTranslation(text: String): Boolean =
        isNonLatin(text) || (spokenLanguage != "en" && segments.none { isNonLatin(it.text) })

    /** Transcript as the model sees it: one line per turn, with time and speaker. */
    fun promptText(english: Boolean): String = segments.joinToString("\n") { seg ->
        val words = if (english) seg.englishOrOriginal else seg.text
        "[${clock(seg.startMs)}] " + (seg.speaker?.let { "Speaker $it: " } ?: "") + words
    }

    companion object {
        /** True when the text has letters outside the Latin script (Hebrew, Arabic, Cyrillic…). */
        fun isNonLatin(text: String): Boolean =
            text.codePoints().anyMatch { Character.isLetter(it) && it > 0x024F && it !in 0x1E00..0x1EFF }

        /** Splits lines into groups of at most [maxChars] characters, for one translation request each. */
        fun chunks(segments: List<TranscriptSegment>, maxChars: Int): List<List<TranscriptSegment>> {
            val out = mutableListOf<List<TranscriptSegment>>()
            var current = mutableListOf<TranscriptSegment>()
            var size = 0
            for (seg in segments) {
                if (current.isNotEmpty() && size + seg.text.length > maxChars) {
                    out += current
                    current = mutableListOf()
                    size = 0
                }
                current += seg
                size += seg.text.length
            }
            if (current.isNotEmpty()) out += current
            return out
        }

        fun clock(ms: Int): String {
            val s = ms / 1000
            return if (s >= 3600) format("%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60) else format("%02d:%02d", s / 60, s % 60)
        }
    }
}

/** One word (or part of one, or one stretch of talking) as heard, with its time and speaker. */
data class SpeechToken(val text: String, val startMs: Int, val endMs: Int, val speaker: String?)

/**
 * Groups tokens into turns: a new segment when the speaker changes, or after a long pause or a long run at the end
 * of a sentence.
 */
fun segmentsFrom(tokens: List<SpeechToken>, provider: String, language: String?): Transcript {
    val out = mutableListOf<TranscriptSegment>()
    val hasSpeakers = tokens.any { it.speaker != null }
    var text = StringBuilder()
    var speaker: String? = null
    var start = 0
    var end = 0

    fun flush() {
        val t = text.trim().toString()
        if (t.isNotEmpty()) out += TranscriptSegment(out.size, speaker, start, end, t)
        text = StringBuilder()
    }
    for (t in tokens) {
        if (text.isNotEmpty()) {
            val changed = hasSpeakers && t.speaker != speaker
            val sentenceEnded = text.last() in ".?!"
            if (changed || (sentenceEnded && (t.startMs - end > 1500 || text.length > 450))) flush()
        }
        if (text.isEmpty()) {
            speaker = t.speaker
            start = t.startMs
            end = t.endMs
        }
        text.append(t.text)
        end = max(end, t.endMs)
    }
    flush()
    return Transcript(provider, out, hasSpeakers, language)
}

/** What the model returns for one call. The names match the JSON schema in [NoteWriter]. */
@Serializable
data class CallSummary(
    val title: String,
    val language: String,
    val recipe_id: String,
    val tldr: String,
    val sections: List<Section>,
    val tasks: List<TaskItem>,
    val speakers: List<Speaker>,
    val diagram_mermaid: String,
    val tags: List<String>,
    val save: SaveDecision,
) {
    @Serializable data class Section(val heading: String, val body_markdown: String)
    @Serializable data class TaskItem(val text: String, val owner: String, val due: String)
    @Serializable data class Speaker(val label: String, val name: String)
    @Serializable data class SaveDecision(val should_save: Boolean, val reason: String)

    val isHebrew: Boolean get() = language.startsWith("he")
    val isRtl: Boolean get() = language.take(2) in listOf("he", "ar", "fa", "ur") || isRtl(title)
    fun nameFor(label: String?): String? = speakers.firstOrNull { it.label == label }?.name
}

/** True when the first letter in the string is Hebrew or Arabic. */
fun isRtl(s: String): Boolean {
    for (c in s) when (c.code) {
        in 0x0590..0x06FF, in 0xFB1D..0xFB4F -> return true
        in 0x41..0x5A, in 0x61..0x7A, in 0xC0..0x024F -> return false
    }
    return false
}

@Serializable
enum class CallStatus {
    IMPORTED, TRANSCRIBING, TRANSLATING, SUMMARIZING, WRITING, SAVED, SKIPPED, FAILED;

    val isWorking: Boolean get() = this < SAVED
}

/** One recorded conversation. Its transcript is a file of its own, because it can be long ([CallStore]). */
@Serializable
data class Call(
    val id: String,
    /** When the conversation happened, in epoch milliseconds. */
    val recordedAt: Long,
    val importedAt: Long,
    /** "import", "record", "recorder" (the Bluetooth recorder) or "phone" (the phone's own call recordings). */
    val source: String,
    val originalFilename: String,
    /** File name inside the audio folder. Null once the audio has expired and been deleted. */
    val audioFilename: String?,
    val durationSec: Double,
    val status: CallStatus = CallStatus.IMPORTED,
    val stepDetail: String = "",
    val errorMessage: String? = null,
    /** Recipe chosen by the user, or picked by the model. */
    val recipeId: String? = null,
    /** True when the user chose the recipe. */
    val recipeForced: Boolean = false,
    val title: String? = null,
    val summary: CallSummary? = null,
    val hasTranscript: Boolean = false,
    /** Where the note is, as shown on screen: its path in the notes folder, or in Google Drive. */
    val notePath: String? = null,
    /** Android's address of the note, to replace or open it. */
    val noteUri: String? = null,
    /** SHA-256 of the note as it was written. When the file no longer matches, the user has edited it. */
    val noteHash: String? = null,
    val driveFileId: String? = null,
    val driveLink: String? = null,
    val skipReason: String? = null,
    /** Set when the user overrides the model's "not worth saving" decision. */
    val forceSave: Boolean = false,
    /** Soniox job and file ids, kept so an interrupted transcription resumes instead of uploading again. */
    val remoteJobId: String? = null,
    val remoteFileId: String? = null,
    /** Transcriptions started since the last one that ended. More than one means Android stopped the app in the middle. */
    val attempts: Int = 0,
)

/** Digits stay 0-9 whatever language the phone is in. */
internal fun format(pattern: String, vararg args: Any): String = String.format(Locale.ROOT, pattern, *args)

fun formatClock(seconds: Double): String {
    if (!seconds.isFinite() || seconds < 0) return "0:00"
    val s = seconds.roundToInt()
    return if (s >= 3600) format("%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60) else format("%d:%02d", s / 60, s % 60)
}

fun formatMinutes(seconds: Double): String =
    if (seconds < 60) "${max(1, seconds.roundToInt())} sec" else "${(seconds / 60).roundToInt()} min"
