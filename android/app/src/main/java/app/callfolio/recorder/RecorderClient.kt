package app.callfolio.recorder

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max

/** Holds reply frames until someone waits for them. */
internal class FrameInbox {
    private class Waiter(val match: (ByteArray) -> Boolean) {
        val woken = CompletableDeferred<Unit>()
        var frame: ByteArray? = null
    }

    private val buffer = ArrayDeque<ByteArray>()
    private var waiter: Waiter? = null

    fun push(frame: ByteArray) {
        val w = waiter
        if (w != null && w.match(frame)) {
            waiter = null
            w.frame = frame
            w.woken.complete(Unit)
        } else {
            buffer += frame
            if (buffer.size > 2_000) repeat(500) { buffer.removeFirst() }
        }
    }

    fun clear() = buffer.clear()

    /** The next frame that matches, or null after [timeout] milliseconds. */
    suspend fun next(timeout: Long, match: (ByteArray) -> Boolean): ByteArray? {
        val i = buffer.indexOfFirst(match)
        if (i >= 0) return buffer.removeAt(i)
        val w = Waiter(match)
        waiter = w
        try {
            withTimeoutOrNull(timeout) { w.woken.await() }
        } finally {
            if (waiter === w) waiter = null
        }
        // Read from the waiter: a frame that arrives together with the timeout still counts.
        return w.frame
    }

    /** Wakes a waiter with null (on disconnect). */
    fun cancelWaiter() {
        waiter?.woken?.complete(Unit)
        waiter = null
    }
}

/**
 * Speaks the recorder's protocol over a transport. One command at a time: a second caller waits for the first.
 * [clock] is a steady clock in milliseconds; tests pass their own.
 */
class RecorderClient(
    val family: RecorderFamily,
    val bytesPerSec: Double,
    private val transport: RecorderTransport,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit,
) {
    data class Info(
        val battery: Int? = null,
        val freeMB: Double? = null,
        val totalMB: Double? = null,
        val firmware: String? = null,
    )

    var password = "888888"

    /** Milliseconds without data before a download is re-requested from the current offset. */
    var stallTimeout = 2_000L
    var maxStalls = 4
    var connected = true
        private set

    /**
     * Called for every notification on the live channel (x1201a). Its meaning is unknown; Callfolio uses it only
     * as a hint to look at the file list.
     */
    var onLive: (() -> Unit)? = null

    private val turn = Mutex()
    private val inbox = FrameInbox()
    private var dataSink: ((ByteArray) -> Unit)? = null
    private var packetSink: ((ByteArray) -> Unit)? = null
    private var liveBytes = 0

    /** While true, list traffic stays out of the Bluetooth log (the recording check lists every few seconds). */
    private var quietList = false

    init {
        transport.onReceive = ::receive
    }

    fun disconnected() {
        connected = false
        inbox.cancelWaiter()
    }

    private fun receive(channel: RecorderChannel, data: ByteArray) {
        when (channel) {
            RecorderChannel.DATA -> dataSink?.invoke(data) ?: log("← data ${data.size} B with no download running")
            RecorderChannel.LIVE -> {
                liveBytes += data.size
                if (liveBytes <= 400) log("← live ${hex(data, 24)}")
                onLive?.invoke()
            }
            RecorderChannel.REPLY -> {
                val packets = packetSink
                if (packets != null && ESP32.isFrame(data, 0x03) && data.size > 7 && data.u8(4) == 0x02) {
                    packets(data)
                    return
                }
                if (!(quietList && isListTraffic(data))) log("← ${shown(data)}")
                if (family.usesAA55) AA55.split(data).forEach(inbox::push) else inbox.push(data)
            }
        }
    }

    /** List requests and replies: AA 55 05/06/FE, or esp32 login (01) and list pages (02). */
    private fun isListTraffic(data: ByteArray): Boolean =
        if (family.usesAA55) AA55.split(data).all { it.size > 3 && it.u8(3) in listOf(0x05, 0x06, 0xFE) }
        else ESP32.isFrame(data) && data.u8(3) in 0x01..0x02

    /** Bytes for the log. People attach that log to public bug reports, so the recorder's password is left out. */
    private fun shown(data: ByteArray) = hex(data).replace(hex(ESP32.password6(password)), "(password)")

    private suspend fun send(data: ByteArray, quiet: Boolean = false) {
        if (!connected) throw RecorderError.Disconnected()
        if (!quiet && !(quietList && isListTraffic(data))) log("→ ${shown(data)}")
        transport.send(data)
    }

    /** Null after the timeout, and at once when the recorder is gone. */
    private suspend fun replyAA55(timeout: Long, vararg cmd: Int): AA55.Reply? {
        if (!connected) return null
        return inbox.next(timeout) { d -> AA55.parse(d)?.let { it.cmd in cmd } ?: false }?.let(AA55::parse)
    }

    private suspend fun replyESP(timeout: Long, match: (ByteArray) -> Boolean): ByteArray? =
        if (connected) inbox.next(timeout) { ESP32.isFrame(it) && match(it) } else null

    // MARK: Clock and device info

    /** Sets the recorder's clock to the phone's, so file names carry the right time. */
    suspend fun setClock(now: Long = System.currentTimeMillis()) = turn.withLock {
        attempt("set clock") {
            if (family.usesAA55) {
                send(AA55.setTime(now))
                delay(150)
            } else {
                send(ESP32.setTime(now))
                replyESP(2_000) { it.u8(3) == 0x07 }
            }
        }
    }

    suspend fun readInfo(): Info = turn.withLock {
        var info = Info()
        if (family.usesAA55) {
            inbox.clear()
            attempt("battery") { send(AA55.battery) }
            replyAA55(2_000, 0x0E)?.let { if (it.bytes.size > 4) info = info.copy(battery = it.bytes.u8(4)) }
            attempt("firmware") { send(AA55.firmware) }
            replyAA55(2_000, 0x12)?.let { info = info.copy(firmware = AA55.firmware(it)) }
            attempt("storage") { send(AA55.storage) }
            replyAA55(2_000, 0x0C)?.let { info = info.copy(freeMB = AA55.megabytes(it)) }
            replyAA55(1_000, 0x0D)?.let { info = info.copy(totalMB = AA55.megabytes(it)) }
        } else {
            attempt("info") { esp32Login().let { info = Info(it.battery, it.freeMB, it.totalMB, it.firmware) } }
        }
        info
    }

    /** For steps a sync can do without. */
    private suspend fun attempt(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("$what: ${e.message}")
        }
    }

    // MARK: List

    /** [quiet]: keep the list's frames out of the Bluetooth log (for the frequent recording check). */
    suspend fun list(quiet: Boolean = false): List<RecorderFile> = turn.withLock {
        quietList = quiet
        try {
            if (family.usesAA55) listAA55() else listESP32()
        } finally {
            quietList = false
        }
    }

    private suspend fun listAA55(): List<RecorderFile> {
        inbox.clear()
        send(AA55.list)
        val files = LinkedHashMap<String, RecorderFile>()
        fun add(r: AA55.Reply) { AA55.listEntry(r, bytesPerSec)?.let { files.putIfAbsent(it.key, it) } }
        // The official app allows 5 s for the first entry; entries then come back to back.
        var wait = 6_000L
        while (true) {
            val r = replyAA55(wait, 0x05, 0x06, 0xFE)
            if (r == null) {
                if (!connected) throw RecorderError.Disconnected()
                if (files.isEmpty()) throw RecorderError.Timeout("list")
                log("list: no end frame, using the ${files.size} entries received")
                break
            }
            if (AA55.isListEnd(r)) {
                // Take any entry that arrives just after the end frame too.
                while (true) add(replyAA55(300, 0x05) ?: break)
                break
            }
            add(r)
            wait = 4_000
        }
        return files.values.toList()
    }

    private suspend fun esp32Login(): ESP32.Login {
        inbox.clear()
        send(ESP32.login(password))
        val login = replyESP(6_000) { it.u8(3) == 0x01 }?.let(ESP32::parseLogin) ?: throw RecorderError.Timeout("login")
        if (!login.ok) throw RecorderError.WrongPassword()
        return login
    }

    private suspend fun listESP32(): List<RecorderFile> {
        val total = esp32Login().packageCount
        val pages = arrayOfNulls<ByteArray>(total)
        var rounds = 0
        while (pages.any { it == null }) {
            if (++rounds > 20) throw RecorderError.Timeout("list pages")
            send(ESP32.listPages(password, pages.indices.filter { pages[it] == null }.take(20)))
            // Pages: FC 02 00 <idx u16> <data>. Anything else on FC 02 ends the batch (02 = failed).
            while (true) {
                val b = replyESP(3_000) { it.u8(3) == 0x02 } ?: break
                if (b.size > 6 && b.u8(4) == 0x00) {
                    val idx = be16(b, 5)
                    if (idx < total) pages[idx] = b.copyOfRange(7, b.size)
                    continue
                }
                if (b.size > 4 && b.u8(4) == 0x02) log("list: the recorder reported an error")
                break
            }
        }
        return ESP32.parseList(pages.fold(ByteArray(0)) { all, p -> all + p!! }.toString(Charsets.UTF_8))
    }

    // MARK: Download

    /**
     * Downloads into [part], appending (resumes from the bytes already there). Returns the size on completion.
     * [progress] gets the bytes so far and the total, once known.
     */
    suspend fun download(file: RecorderFile, part: File, progress: (Int, Int?) -> Unit = { _, _ -> }): Int = turn.withLock {
        if (family.usesAA55) downloadAA55(file, part, progress) else downloadESP32(file, part, progress)
    }

    private suspend fun downloadAA55(file: RecorderFile, part: File, progress: (Int, Int?) -> Unit): Int =
        RandomAccessFile(part, "rw").use { out ->
            var got = out.length().toInt()
            var total = file.size
            if (total != null && total > 0 && got == total) return got
            if (total != null && got > total) {
                // Larger than the recorder's file: start over.
                out.setLength(0)
                got = 0
            }
            out.seek(got.toLong())

            var lastData = clock()
            var writeError: IOException? = null
            dataSink = { data ->
                try {
                    out.write(data)
                } catch (e: IOException) {
                    writeError = e
                }
                got += data.size
                lastData = clock()
                progress(got, total)
            }
            try {
                inbox.clear()
                send(AA55.download(file.nameBytes, got))
                var stalls = 0
                var done = false
                var notFound = 0
                while (!done) {
                    writeError?.let { throw it }
                    if (!connected) throw RecorderError.Disconnected()
                    val r = replyAA55(500, 0x07, 0x09, 0xFD, 0x08)
                    when (r?.cmd) {
                        0x07 -> if (r.bytes.size >= 8) {
                            val t = be32(r.bytes, r.bytes.size - 4).toInt()
                            // The official app reads this as the full size. If it is smaller than the listed size
                            // (a remainder), the list wins; if larger, the file grew since the list.
                            total = max(file.size ?: 0, t)
                            log("download ${file.title}: recorder says $t B, listed ${file.size ?: 0} B, from $got")
                        }
                        0x09 -> done = true
                        0xFD -> {
                            if (++notFound > 1) throw RecorderError.NotFound(file.title)
                            delay(1_000)
                            send(AA55.download(file.nameBytes, got))
                        }
                        0x08 -> throw RecorderError.Refused("download cancelled by the recorder")
                        null -> if (clock() - lastData > stallTimeout) {
                            if (++stalls > maxStalls) throw RecorderError.Stalled(file.title)
                            out.fd.sync()
                            log("download ${file.title}: stalled at $got B, resuming (try $stalls)")
                            lastData = clock()
                            send(AA55.download(file.nameBytes, got))
                        }
                    }
                }
                writeError?.let { throw it }
                out.fd.sync()
                if (total != null && got < total) throw RecorderError.Stalled(file.title)
                got
            } finally {
                dataSink = null
            }
        }

    private suspend fun downloadESP32(file: RecorderFile, part: File, progress: (Int, Int?) -> Unit): Int {
        val fullName = file.title + (file.esp32Duration ?: "") + ".amr"
        val packetName = file.title + ".amr"
        inbox.clear()
        send(ESP32.startDownload(fullName))
        val start = replyESP(6_000) { it.u8(3) == 0x03 && it.size > 5 && it.u8(4) == 0x01 }
            ?: throw RecorderError.Timeout("download start")
        if (start.u8(5) == 0x00) {
            if (start.size > 6 && start.u8(6) == 0x01) throw RecorderError.Busy()
            throw RecorderError.NotFound(file.title)
        }
        if (start.size < 14) throw RecorderError.Refused("short download reply ${hex(start)}")
        val total = be32(start, 6).toInt()
        val count = be16(start, 10)
        val packetLen = be16(start, 12)
        if (count == 0 || packetLen == 0) throw RecorderError.Refused("empty file")
        log("download ${file.title}: $total B in $count packets of $packetLen B")

        val packets = arrayOfNulls<ByteArray>(count)
        var received = 0
        var lastData = clock()
        packetSink = { b ->
            val idx = be16(b, 5)
            val expected = if (idx == count - 1) total - packetLen * (count - 1) else packetLen
            if (idx < count && packets[idx] == null && b.size - 7 == expected) {
                packets[idx] = b.copyOfRange(7, b.size)
                received += expected
                lastData = clock()
                progress(received, total)
            }
        }
        try {
            var stalls = 0
            while (packets.any { it == null }) {
                val missing = packets.indices.filter { packets[it] == null }.take(20)
                send(ESP32.requestPackets(packetName, missing), quiet = true)
                lastData = clock()
                // `FC 03 03 01`: this batch is finished.
                while (replyESP(500) { it.u8(3) == 0x03 && it.size > 4 && it.u8(4) == 0x03 } == null) {
                    if (!connected) throw RecorderError.Disconnected()
                    if (clock() - lastData > stallTimeout) {
                        if (++stalls > maxStalls * 3) throw RecorderError.Stalled(file.title)
                        break
                    }
                }
            }
        } finally {
            packetSink = null
        }
        part.outputStream().use { out -> packets.forEach { out.write(it!!) } }
        return received
    }

    /** Stops a running transfer. Does not wait for its turn: the transfer has it. */
    suspend fun cancel() {
        if (family.usesAA55) attempt("cancel") { send(AA55.cancel) }
    }

    // MARK: Delete

    /** Deletes one recording. Only called for recordings Callfolio has downloaded, decoded and saved. */
    suspend fun delete(file: RecorderFile) = turn.withLock {
        inbox.clear()
        if (family.usesAA55) {
            send(AA55.delete(file.nameBytes))
            val r = replyAA55(4_000, 0x0A, 0xFC) ?: throw RecorderError.Timeout("delete")
            if (r.cmd != 0x0A) throw RecorderError.Refused("delete ${file.title}")
        } else {
            send(ESP32.delete(file))
            val b = replyESP(4_000) { it.u8(3) == 0x04 } ?: throw RecorderError.Timeout("delete")
            if (b.size < 5 || b.u8(4) != 0x01) throw RecorderError.Refused("delete ${file.title}")
        }
    }
}
