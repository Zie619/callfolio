package app.callfolio.recorder

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.math.max
import kotlin.math.min

/**
 * Plays the recorder's side of the protocol, for tests and the demo mode (the emulator has no recorder nearby).
 * Follows docs/PROTOCOL.md, including a stall partway through a download to exercise resume.
 */
class FakeRecorder(
    val family: RecorderFamily,
    recordings: List<Recording>,
    private val scope: CoroutineScope,
) : RecorderTransport {
    /** [name]: 14 bytes on 55 AA recorders, the 12-char title on esp32. */
    class Recording(val name: ByteArray, var audio: ByteArray, val esp32Duration: String = "00000") {
        val title: String get() = name.toString(Charsets.UTF_8)
    }

    override var onReceive: ((RecorderChannel, ByteArray) -> Unit)? = null
    val files = recordings.toMutableList()
    var password = "888888"
    var battery = 87

    /** Stop sending after this many bytes, once per download (0 = never). */
    var stallAfter = 0

    /** Bytes per data notification. */
    var chunk = 180

    /** Pause between notifications, in milliseconds (0 = as fast as possible). */
    var pace = 0L

    /** Every frame the phone sent, for the tests. */
    val sent = mutableListOf<ByteArray>()
    val deleted = mutableListOf<String>()
    var clock: String? = null
        private set

    private var streaming: Job? = null
    private val stalledOnce = mutableSetOf<String>()

    override suspend fun send(data: ByteArray) {
        sent += data
        if (family.usesAA55) handleAA55(data) else handleESP32(data)
    }

    private val outbox = ArrayDeque<ByteArray>()
    private var delivering = false

    /** Replies go out one at a time, in order, like notifications on one characteristic. */
    private fun reply(frame: ByteArray) {
        outbox += frame
        if (delivering) return
        delivering = true
        scope.launch {
            while (outbox.isNotEmpty()) {
                yield()
                onReceive?.invoke(RecorderChannel.REPLY, outbox.removeFirst())
            }
            delivering = false
        }
    }

    // MARK: 55 AA

    private fun handleAA55(b: ByteArray) {
        if (b.size < 4 || b.u8(0) != 0x55 || b.u8(1) != 0xAA) return
        val payload = b.copyOfRange(4, b.size)
        when (b.u8(3)) {
            0x05 -> {
                for (f in files) reply(bytes(0xAA, 0x55, 0x13, 0x05) + f.name + be32(f.audio.size))
                reply(bytes(0xAA, 0x55, 0x01, 0x06))
            }
            0x07 -> {
                if (payload.size < 4) return
                val name = payload.copyOf(payload.size - 4)
                val f = files.firstOrNull { it.name.contentEquals(name) }
                    ?: return reply(bytes(0xAA, 0x55, 0x01, 0xFD))
                reply(bytes(0xAA, 0x55, 0x13, 0x07) + name + be32(f.audio.size))
                stream(f, be32(payload, payload.size - 4).toInt())
            }
            0x08 -> {
                streaming?.cancel()
                reply(bytes(0xAA, 0x55, 0x01, 0x08))
            }
            0x0A -> {
                val f = files.firstOrNull { it.name.contentEquals(payload) }
                if (f != null) {
                    files -= f
                    deleted += f.title
                }
                reply(bytes(0xAA, 0x55, 0x01, if (f != null) 0x0A else 0xFC))
            }
            0x0E -> reply(bytes(0xAA, 0x55, 0x02, 0x0E, battery))
            0x12 -> reply(bytes(0xAA, 0x55, 0x06, 0x12) + "1.0.3".toByteArray() + bytes(0x00, 0x00))
            0x0B -> {
                reply(bytes(0xAA, 0x55, 0x03, 0x0C) + be16(27_800))
                reply(bytes(0xAA, 0x55, 0x03, 0x0D) + be16(30_720))
            }
            0x02 -> clock = payload.toString(Charsets.UTF_8)
        }
    }

    private fun stream(f: Recording, offset: Int) {
        streaming?.cancel()
        val stallAt = if (stallAfter > 0 && offset < stallAfter && stalledOnce.add(f.title)) stallAfter else null
        val audio = f.audio
        streaming = scope.launch {
            var at = offset
            yield()
            while (at < audio.size) {
                if (stallAt != null && at >= stallAt) return@launch   // goes silent; the client re-requests
                val end = min(at + chunk, audio.size)
                onReceive?.invoke(RecorderChannel.DATA, audio.copyOfRange(at, end))
                at = end
                if (pace > 0) delay(pace) else yield()
            }
            onReceive?.invoke(RecorderChannel.REPLY, bytes(0xAA, 0x55, 0x01, 0x09))
        }
    }

    // MARK: Pretend recording (demo only)

    private var growing: Job? = null
    val isRecording: Boolean get() = growing != null

    /**
     * Starts a new file that grows like a recording in progress, from the given audio (whole 40-byte
     * Opus packets, 2000 bytes a second, added every 2 s).
     */
    fun startRecording(source: ByteArray, at: Long) {
        stopRecording()
        val f = Recording(RecorderDates.format(at, "yyyyMMddHHmmss").toByteArray(), ByteArray(0))
        files += f
        val usable = source.copyOf(source.size - source.size % 40)
        if (usable.isEmpty()) return
        growing = scope.launch {
            var from = 0
            while (true) {
                delay(2_000)
                var add = ByteArray(0)
                while (add.size < 4_000) {
                    val end = min(from + 4_000 - add.size, usable.size)
                    add += usable.copyOfRange(from, end)
                    from = if (end == usable.size) 0 else end
                }
                f.audio += add
            }
        }
    }

    fun stopRecording() {
        growing?.cancel()
        growing = null
    }

    // MARK: esp32

    private fun handleESP32(b: ByteArray) {
        if (!ESP32.isFrame(b)) return
        val h = ESP32.header
        fun text(from: Int, to: Int = b.size) = b.copyOfRange(from, to).toString(Charsets.UTF_8)
        when (b.u8(3)) {
            0x01 -> {
                val ok = if (text(8, min(14, b.size)).trimEnd('\u0000') == password) 1 else 0
                val fw = "E1.2".toByteArray()
                reply(h + bytes(0x01, ok, 0x00, battery) + be16(27_800) + be16(30_720) + bytes(fw.size) + fw + bytes(0x00) +
                    be16(files.size) + be16(listPages().size))
            }
            0x02 -> {
                val pages = listPages()
                for (i in 14 until b.size - 1 step 2) {
                    val idx = be16(b, i)
                    if (idx < pages.size) reply(h + bytes(0x02, 0x00) + be16(idx) + pages[idx])
                }
                reply(h + bytes(0x02, 0x01))
            }
            0x03 -> if (b.size > 9 && b.u8(4) == 0x01) startESP32(text(9)) else if (b.size > 9 && b.u8(4) == 0x02) sendPackets(b)
            0x04 -> {
                val f = files.firstOrNull { "/" + it.title + it.esp32Duration == text(4) }
                if (f != null) {
                    files -= f
                    deleted += f.title
                }
                reply(h + bytes(0x04, if (f != null) 0x01 else 0x00))
            }
            0x07 -> {
                clock = text(4)
                reply(h + bytes(0x07, 0x01))
            }
        }
    }

    private fun startESP32(name: String) {
        val h = ESP32.header
        val f = files.firstOrNull { it.title + it.esp32Duration + ".amr" == name }
            ?: return reply(h + bytes(0x03, 0x01, 0x00, 0x00))
        reply(h + bytes(0x03, 0x01, 0x01) + be32(f.audio.size) + be16((f.audio.size + 199) / 200) + be16(200))
    }

    private fun sendPackets(b: ByteArray) {
        val h = ESP32.header
        val from = 10 + b.u8(9)
        val name = b.copyOfRange(10, from).toString(Charsets.UTF_8)
        val f = files.firstOrNull { it.title + ".amr" == name } ?: return
        for (i in from until b.size - 1 step 2) {
            val idx = be16(b, i)
            val start = idx * 200
            // Drops one packet the first time, so the client must ask again.
            val drop = i == from && stallAfter > 0 && stalledOnce.add(f.title)
            if (!drop && start < f.audio.size) {
                reply(h + bytes(0x03, 0x02) + be16(idx) + f.audio.copyOfRange(start, min(start + 200, f.audio.size)))
            }
        }
        reply(h + bytes(0x03, 0x03, 0x01))
    }

    /** The list as text pages of up to 100 bytes. */
    private fun listPages(): List<ByteArray> {
        val text = files.joinToString(",") { it.title + it.esp32Duration }.toByteArray()
        return (text.indices step 100).map { text.copyOfRange(it, min(it + 100, text.size)) }
    }

    companion object {
        /** A recorder holding the given audio as files named for the given times (epoch milliseconds). */
        fun make(family: RecorderFamily, recordings: List<Pair<Long, ByteArray>>, scope: CoroutineScope): FakeRecorder {
            val files = recordings.map { (at, audio) ->
                when (family) {
                    RecorderFamily.ESP32 -> Recording(
                        RecorderDates.format(at, "yyMMddHHmmss").toByteArray(), audio,
                        esp32Duration = max(1, audio.size / 1_600).toString().padStart(5, '0'),
                    )
                    RecorderFamily.ATS -> Recording(("01_20" + RecorderDates.format(at, "yyMMdd") + "_01").toByteArray(), audio)
                    RecorderFamily.SZ, RecorderFamily.SZ2 ->
                        Recording(RecorderDates.format(at, "yyyyMMddHHmmss").toByteArray(), audio)
                }
            }
            return FakeRecorder(family, files, scope)
        }
    }
}
