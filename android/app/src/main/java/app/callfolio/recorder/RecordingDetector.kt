package app.callfolio.recorder

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Spots a recording in progress from successive lists of the recorder's files. The recorder has no
 * "recording now" command (docs/PROTOCOL.md), but the file it is writing grows from one list to the next.
 * Times are epoch milliseconds.
 */
class RecordingDetector {
    data class Live(val key: String, val title: String, val startedAt: Long, val lastGrowth: Long)

    sealed interface Event {
        data class Started(val live: Live) : Event
        data class Ended(val live: Live) : Event
    }

    var live: Live? = null
        private set

    /** Milliseconds without growth before a recording counts as finished. Longer than the time between lists. */
    var quiet = 8_000L
    private var last: Map<String, Double> = emptyMap()
    private var primed = false

    /** Forget everything (after a disconnect): the next list only sets the baseline. */
    fun reset() {
        last = emptyMap()
        primed = false
        live = null
    }

    /** Feed one list. Returns what changed, if anything. */
    fun update(files: List<RecorderFile>, now: Long): Event? {
        val before = last
        val current = mutableMapOf<String, Double>()
        for (f in files) current[f.key] = max(measure(f), current[f.key] ?: 0.0)
        last = current
        // The first list after connecting has nothing to compare with.
        if (!primed) {
            primed = true
            return null
        }

        // Grew since the last list, or appeared since it (a recording that started in between).
        val grown = files.filter { f -> before[f.key]?.let { current.getValue(f.key) > it } ?: true }
        val was = live
        grown.maxByOrNull { it.recordedAt ?: Long.MIN_VALUE }?.let { g ->
            if (was?.key == g.key) {
                live = was.copy(lastGrowth = now)
                return null
            }
            val started = Live(g.key, g.title, startTime(g, now), now)
            live = started
            return Event.Started(started)
        }
        if (was != null && (was.key !in current || now - was.lastGrowth >= quiet)) {
            live = null
            return Event.Ended(was)
        }
        return null
    }

    companion object {
        /** Size in bytes when the list gives one (55 AA), else the listed seconds (esp32). */
        fun measure(f: RecorderFile): Double = f.size?.toDouble() ?: f.durationSec

        /**
         * When the recording started: the time in its file name (Callfolio sets the recorder's clock on every sync),
         * unless that is far from what its length says, as with a recorder whose clock was never set.
         */
        fun startTime(f: RecorderFile, now: Long): Long {
            val bySize = if (f.durationSec > 0) now - (f.durationSec * 1000).toLong() else now
            val named = f.recordedAt
            if (named != null && named <= now + 60_000 && abs(named - bySize) < 300_000) return min(named, now)
            return bySize
        }
    }
}
