package app.callfolio.recorder

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.ceil

// The FOCASE recorder's Bluetooth protocol, worked out for interoperability (docs/PROTOCOL.md).
// Two command framings: "55 AA" (ats, sz, sz2) and "6A A6 FC" (esp32).
// Callfolio never builds the factory-reset, password or settings commands: they are not in this file on purpose.

/** Recorder families the official app knows. The advertised Bluetooth name picks the family. */
@Serializable
enum class RecorderFamily(val label: String, val audioLabel: String) {
    @SerialName("ats") ATS("ATS", "ASC (Actions codec)"),
    @SerialName("sz") SZ("SZ", "Opus"),
    @SerialName("sz2") SZ2("SZ2", "Opus"),
    @SerialName("esp32") ESP32("ESP32", "AMR");

    val usesAA55: Boolean get() = this != ESP32
}

object RecorderNames {
    data class Model(val prefix: String, val family: RecorderFamily, val bytesPerSec: Double)

    /** Name prefix (spaces become "_"), family, and the bytes per second the official app uses to estimate length. */
    val models = listOf(
        Model("X100524", RecorderFamily.ATS, 4100.0),
        Model("S100524", RecorderFamily.SZ, 2000.0),
        Model("S100525", RecorderFamily.SZ2, 2000.0),
        Model("SmartLink_BLE", RecorderFamily.SZ, 2000.0),
        Model("FOCASE", RecorderFamily.ESP32, 0.0),
        Model("Voice_Recorder", RecorderFamily.ATS, 32000.0),
        Model("VC_", RecorderFamily.ATS, 32000.0),
    )

    fun match(name: String?): Model? {
        val n = name?.replace(" ", "_") ?: return null
        return models.firstOrNull { n.startsWith(it.prefix) }
    }

    fun bytesPerSec(name: String?, family: RecorderFamily): Double {
        match(name)?.let { if (it.family == family && it.bytesPerSec > 0) return it.bytesPerSec }
        return when (family) {
            RecorderFamily.ATS -> 4100.0
            RecorderFamily.SZ, RecorderFamily.SZ2 -> 2000.0
            RecorderFamily.ESP32 -> 0.0
        }
    }
}

/** One recording on the recorder, as listed. */
data class RecorderFile(
    /** Stable key across lists: the device name as hex (55 AA) or the list entry text (esp32). */
    val key: String,
    /** 55 AA: the raw 14-byte name, sent back unchanged. esp32: UTF-8 of the 12-char title. */
    val nameBytes: ByteArray,
    /** Printable name, for the log and the screen. */
    val title: String,
    /** Size in bytes (55 AA list); null on esp32 until the download starts. */
    val size: Int?,
    /** Seconds: from the list (esp32) or size / bytes per second (55 AA). */
    val durationSec: Double,
    /** Epoch milliseconds. */
    val recordedAt: Long?,
    /** esp32 only: the 5-digit duration text that is part of its file name. */
    val esp32Duration: String? = null,
) {
    // An array compares by identity, and two lists of the same files have to compare as equal.
    override fun equals(other: Any?): Boolean = other is RecorderFile && key == other.key &&
        nameBytes.contentEquals(other.nameBytes) && title == other.title && size == other.size &&
        durationSec == other.durationSec && recordedAt == other.recordedAt && esp32Duration == other.esp32Duration

    override fun hashCode(): Int = 31 * key.hashCode() + (size ?: 0)
}

// MARK: 55 AA family (ats, sz, sz2)

object AA55 {
    // Private: a command that is not in this file cannot be built anywhere else.
    private fun request(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        bytes(0x55, 0xAA, 1 + payload.size, cmd) + payload

    val list: ByteArray get() = request(0x05)
    val cancel: ByteArray get() = request(0x08)
    val battery: ByteArray get() = request(0x0E)
    val firmware: ByteArray get() = request(0x12)
    val storage: ByteArray get() = request(0x0B)

    /** Start or resume a download at a byte offset (resume = bytes already on the phone). */
    fun download(name: ByteArray, offset: Int): ByteArray = request(0x07, name + be32(offset))

    fun delete(name: ByteArray): ByteArray = request(0x0A, name)

    /** Phone time as 14 ASCII digits, yyyyMMddHHmmss. The recorder names files with its clock. */
    fun setTime(at: Long, zone: ZoneId = ZoneId.systemDefault()): ByteArray =
        request(0x02, RecorderDates.format(at, "yyyyMMddHHmmss", zone).toByteArray())

    /** A reply frame: AA 55 <len> <cmd> <payload>. [bytes] is the whole frame. */
    class Reply(val len: Int, val cmd: Int, val bytes: ByteArray)

    fun parse(b: ByteArray): Reply? {
        if (b.size < 4 || b.u8(0) != 0xAA || b.u8(1) != 0x55) return null
        return Reply(b.u8(2), b.u8(3), b)
    }

    /**
     * Splits a notification that carries several reply frames back to back (open question: whether the
     * recorder packs list entries). Splits only where another `AA 55` header follows, right after the frame
     * or after 2 extra bytes, so a frame with trailing bytes stays whole.
     */
    fun split(b: ByteArray): List<ByteArray> {
        fun headerAt(i: Int) = i + 1 < b.size && b.u8(i) == 0xAA && b.u8(i + 1) == 0x55
        if (b.size < 4 || !headerAt(0)) return listOf(b)
        val out = mutableListOf<ByteArray>()
        var start = 0
        while (start < b.size) {
            val end = if (start + 3 < b.size && headerAt(start)) start + 3 + b.u8(start + 2) else b.size
            val next = listOf(end, end + 2).firstOrNull(::headerAt) ?: b.size
            out += b.copyOfRange(start, next)
            start = next
        }
        return out
    }

    /** `AA 55 13 05 <name> <size u32 BE>`: one recording in the list. */
    fun listEntry(r: Reply, bytesPerSec: Double): RecorderFile? {
        val b = r.bytes
        if (r.len != 0x13 || r.cmd != 0x05 || b.size < 9) return null
        val name = b.copyOfRange(4, b.size - 4)
        val size = be32(b, b.size - 4).toInt()
        val title = name.toString(Charsets.UTF_8)
        return RecorderFile(
            key = name.joinToString("") { "%02x".format(Locale.ROOT, it) },
            nameBytes = name,
            title = title.trim(::isControl),
            size = size,
            durationSec = if (bytesPerSec > 0) ceil(size / bytesPerSec) else 0.0,
            recordedAt = RecorderDates.fromName(title),
        )
    }

    /** End of the list: `AA 55 01 06`, or any `AA 55 xx FE`. */
    fun isListEnd(r: Reply): Boolean = (r.len == 0x01 && r.cmd == 0x06) || r.cmd == 0xFE

    /** Storage replies `AA 55 03 0C|0D <value>`: megabytes, big-endian, 2 or 3 bytes. */
    fun megabytes(r: Reply): Double? {
        val b = r.bytes
        if (b.size > 6) return (b.u8(4) shl 16 or (b.u8(5) shl 8) or b.u8(6)).toDouble()
        if (b.size > 5) return be16(b, 4).toDouble()
        return null
    }

    /** Firmware reply `AA 55 06 12 <ascii>`; the official app drops the last 2 bytes. */
    fun firmware(r: Reply): String? {
        val b = r.bytes
        if (b.size <= 6) return null
        return b.copyOfRange(4, b.size - 2).toString(Charsets.UTF_8).trim(::isBlankOrControl).ifEmpty { null }
    }
}

// MARK: esp32 family (name "FOCASE")

object ESP32 {
    val header: ByteArray get() = bytes(0x6A, 0xA6, 0xFC)

    /** "mtu" 500 and the inter-packet delay (ms, default 5) the official app sends. */
    private val mtuAndDelay get() = bytes(0x01, 0xF4, 0x00, 0x05)

    private fun frame(cmd: Int, payload: ByteArray): ByteArray = header + bytes(cmd) + payload

    /** The 6 bytes of the password, padded with zeros. */
    fun password6(s: String): ByteArray = s.toByteArray().copyOf(6)

    private fun indices(of: List<Int>): ByteArray = of.take(20).fold(ByteArray(0)) { b, i -> b + be16(i) }

    /** Login, device info and the list header in one request. Default password 888888. */
    fun login(password: String): ByteArray = frame(0x01, mtuAndDelay + password6(password))

    /** Ask for up to 20 list pages by index. */
    fun listPages(password: String, indices: List<Int>): ByteArray =
        frame(0x02, mtuAndDelay + password6(password) + indices(indices))

    fun startDownload(fileName: String): ByteArray = frame(0x03, bytes(0x01) + mtuAndDelay + fileName.toByteArray())

    fun requestPackets(fileName: String, indices: List<Int>): ByteArray {
        val name = fileName.toByteArray()
        return frame(0x03, bytes(0x02) + mtuAndDelay + bytes(name.size) + name + indices(indices))
    }

    fun delete(file: RecorderFile): ByteArray =
        frame(0x04, ("/" + file.title + (file.esp32Duration ?: "")).toByteArray())

    fun setTime(at: Long, zone: ZoneId = ZoneId.systemDefault()): ByteArray =
        frame(0x07, RecorderDates.format(at, "yyyyMMddHHmm", zone).toByteArray())

    fun isFrame(b: ByteArray, cmd: Int? = null): Boolean =
        b.size >= 4 && b.u8(0) == 0x6A && b.u8(1) == 0xA6 && b.u8(2) == 0xFC && (cmd == null || b.u8(3) == cmd)

    data class Login(
        val ok: Boolean,
        val battery: Int,
        val freeMB: Double,
        val totalMB: Double,
        val firmware: String,
        val fileCount: Int,
        val packageCount: Int,
    )

    /** `6A A6 FC 01 <ok> <?> <battery> <free u16> <total u16> <fwLen> <fw> <len2> <skip> <fileCount u16> <packageCount u16>` */
    fun parseLogin(b: ByteArray): Login? {
        if (!isFrame(b, 0x01) || b.size < 12) return null
        val head = Login(b.u8(4) == 1, b.u8(6), be16(b, 7).toDouble(), be16(b, 9).toDouble(), "", 0, 0)
        val afterFirmware = 12 + b.u8(11)
        if (b.size <= afterFirmware) return head
        val i = afterFirmware + 1 + b.u8(afterFirmware)
        return head.copy(
            firmware = b.copyOfRange(12, afterFirmware).toString(Charsets.UTF_8),
            fileCount = if (b.size >= i + 2) be16(b, i) else 0,
            packageCount = if (b.size >= i + 4) be16(b, i + 2) else 0,
        )
    }

    /** The joined list pages: comma-separated `yyMMddHHmmss` + 5-digit duration. */
    fun parseList(text: String): List<RecorderFile> = text.split(",").mapNotNull { raw ->
        val e = raw.trim(::isBlankOrControl)
        if (e.length < 17) return@mapNotNull null
        val title = e.take(12)
        val dur = e.drop(12)
        RecorderFile(
            key = e, nameBytes = title.toByteArray(), title = title, size = null,
            durationSec = (dur.toIntOrNull() ?: 0).toDouble(), recordedAt = RecorderDates.fromName("20$title"),
            esp32Duration = dur,
        )
    }
}

// MARK: Helpers

internal fun bytes(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }
internal fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF
internal fun be32(v: Int): ByteArray = bytes(v shr 24, v shr 16, v shr 8, v)
internal fun be16(v: Int): ByteArray = bytes(v shr 8, v)
internal fun be32(b: ByteArray, i: Int): Long =
    (b.u8(i).toLong() shl 24) or (b.u8(i + 1).toLong() shl 16) or (b.u8(i + 2).toLong() shl 8) or b.u8(i + 3).toLong()
internal fun be16(b: ByteArray, i: Int): Int = (b.u8(i) shl 8) or b.u8(i + 1)

internal fun hex(d: ByteArray, limit: Int = 48): String {
    val s = d.take(limit).joinToString(" ") { "%02x".format(Locale.ROOT, it) }
    return if (d.size > limit) "$s … (${d.size} B)" else s
}

private fun isControl(c: Char) = c.category == CharCategory.CONTROL || c.category == CharCategory.FORMAT
private fun isBlankOrControl(c: Char) = c.isWhitespace() || isControl(c)

object RecorderDates {
    private const val YEAR_2020 = 1_577_836_800_000L
    private const val DAY = 86_400_000L

    // Locale.ROOT: some languages would otherwise write the digits in their own script.
    fun format(at: Long, pattern: String, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern(pattern, Locale.ROOT).format(Instant.ofEpochMilli(at).atZone(zone))

    /** The recorder names files by its clock. Finds `yyyyMMddHHmmss` (sz) or `20yyMMdd…` digits in the name. */
    fun fromName(name: String, zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis()): Long? {
        val digits = name.filter { it in '0'..'9' }
        val start = digits.indexOf("20")
        if (start < 0) return null
        val tail = digits.substring(start)
        for (pattern in listOf("uuuuMMddHHmmss", "uuuuMMddHHmm", "uuuuMMdd")) {
            if (tail.length < pattern.length) continue
            val at = parse(tail.take(pattern.length), pattern, zone) ?: continue
            if (at > YEAR_2020 && at < now + DAY) return at
        }
        return null
    }

    private fun parse(text: String, pattern: String, zone: ZoneId): Long? = try {
        // Strict: 20261399 is not a date, rather than some day in the next year.
        val f = DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
        val local = if (pattern.length > 8) LocalDateTime.parse(text, f) else LocalDate.parse(text, f).atStartOfDay()
        local.atZone(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }
}
