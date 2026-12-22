package app.callfolio.core

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** One stretch of one person talking, in seconds. */
data class Turn(val speaker: Int?, val start: Double, val end: Double) {
    val length: Double get() = end - start
}

/**
 * Cuts a recording into the pieces Whisper hears one at a time: one speaker each, and at most 28 seconds, because
 * Whisper reads 30-second windows. Cutting by speaker first means every word already has its speaker.
 */
object SpeechPlan {
    const val RATE = 16_000
    private const val MAX = 28.0

    fun pieces(turns: List<Turn>, samples: FloatArray): List<Turn> {
        val out = mutableListOf<Turn>()
        for (t in turns.sortedBy { it.start }) {
            val last = out.lastOrNull()
            if (last == null) { out += t; continue }
            // A short "mm-hmm" in the middle of someone's sentence: cutting the sentence for it would cost more words.
            if (t.end <= last.end) { if (t.speaker == last.speaker || t.length < 1.0) continue }
            val start = max(t.start, min(last.end, t.end - 0.3))
            if (t.speaker == last.speaker && start - last.end < 1.0 && t.end - last.start <= MAX) {
                out[out.lastIndex] = last.copy(end = max(last.end, t.end))
            } else {
                out += t.copy(start = start)
            }
        }
        return out.flatMap { split(it, samples) }.filter { it.length >= 0.3 }
    }

    /** Pieces for a recording whose speakers are not known: cut only where it is quiet. */
    fun whole(samples: FloatArray): List<Turn> = split(Turn(null, 0.0, samples.size.toDouble() / RATE), samples)

    private fun split(turn: Turn, samples: FloatArray): List<Turn> {
        val out = mutableListOf<Turn>()
        var rest = turn
        while (rest.length > MAX) {
            val cut = quietest(samples, rest.start + 16, rest.start + MAX)
            out += rest.copy(end = cut)
            rest = rest.copy(start = cut)
        }
        return out + rest
    }

    /** The middle of the quietest fifth of a second between two times. */
    private fun quietest(samples: FloatArray, from: Double, to: Double): Double {
        val window = RATE / 5
        var best = to
        var least = Double.MAX_VALUE
        var i = (from * RATE).toInt()
        while (i + window <= min((to * RATE).toInt(), samples.size)) {
            var energy = 0.0
            for (j in i until i + window) energy += samples[j] * samples[j]
            if (energy < least) { least = energy; best = (i + window / 2).toDouble() / RATE }
            i += window / 4
        }
        return best
    }

    /** Whisper sometimes gets stuck and repeats itself, or describes a noise instead of transcribing words. */
    fun clean(text: String): String = text.trim()
        .replace(Regex("""^[\[(][^\])]*[\])]$"""), "")
        .replace(Regex("""(.{2,80}?)(?:[\s,.]*\1){3,}"""), "$1")
        .takeIf { t -> t.any { it.isLetterOrDigit() } }.orEmpty()

    /** Puts the heard pieces together. Speakers are numbered in the order they first talk, from 1. */
    fun transcript(heard: List<Pair<Turn, String>>, language: String?): Transcript {
        val numbers = mutableMapOf<Int, String>()
        val tokens = heard.filter { it.second.isNotEmpty() }.map { (t, text) ->
            val name = t.speaker?.let { numbers.getOrPut(it) { (numbers.size + 1).toString() } }
            SpeechToken(" $text", (t.start * 1000).toInt(), (t.end * 1000).toInt(), name)
        }
        return segmentsFrom(tokens, "whisper", language)
    }
}

/** Collects samples at any rate as mono at 16,000 a second, which is what the speech models take. */
class Resampler(rate: Int, expected: Int, private val limit: Int = Int.MAX_VALUE) {
    private val g = gcd(rate, SpeechPlan.RATE)
    private val up = SpeechPlan.RATE / g
    private val down = rate / g
    private val cutoff = min(1.0, SpeechPlan.RATE.toDouble() / rate) * 0.94
    private val span = if (up == down) 1 else ceil(12 / cutoff).toInt()

    /** A windowed sinc for each position a new sample can have between two old ones. */
    private val filters = Array(if (up == down) 0 else up) { phase ->
        val f = FloatArray(2 * span) { i ->
            val t = i - span + 1 - phase.toDouble() / up
            val x = PI * cutoff * t
            ((if (t == 0.0) 1.0 else sin(x) / x) * cutoff * (0.5 + 0.5 * cos(PI * t / (span + 1)))).toFloat()
        }
        val sum = f.sum()
        FloatArray(f.size) { f[it] / sum }
    }

    private var input = FloatArray(1 shl 13)
    private var have = span - 1 // silence before the start
    private var position = span - 1
    private var phase = 0
    private var out = FloatArray(max(expected, 16_000))
    var size = 0
        private set

    val isFull: Boolean get() = size >= limit

    fun add(sample: Float) {
        if (up == down) return put(sample)
        if (have == input.size) {
            while (position + span < have) emit()
            val drop = position - span + 1
            input.copyInto(input, 0, drop, have)
            have -= drop
            position -= drop
        }
        input[have++] = sample
    }

    private fun emit() {
        val f = filters[phase]
        val from = position - span + 1
        var s = 0f
        for (i in f.indices) s += input[from + i] * f[i]
        put(s)
        phase += down
        position += phase / up
        phase %= up
    }

    private fun put(s: Float) {
        if (size >= limit) return
        if (size == out.size) out = out.copyOf((out.size.toLong() * 5 / 4).coerceAtMost(Int.MAX_VALUE - 8L).toInt())
        out[size++] = s
    }

    fun finish(): FloatArray {
        if (up != down) {
            repeat(span) { add(0f) }
            while (position + span < have) emit()
        }
        val all = out
        out = FloatArray(0) // a long call fills most of the memory an app may use: never hold it twice
        return if (all.size == size) all else all.copyOf(size)
    }

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
