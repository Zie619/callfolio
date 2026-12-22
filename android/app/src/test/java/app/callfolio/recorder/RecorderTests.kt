package app.callfolio.recorder

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.random.Random

internal const val HOUR = 3_600_000L
internal const val DAY = 24 * HOUR

internal fun fixture(name: String): ByteArray =
    checkNotNull(RecorderTests::class.java.getResourceAsStream("/$name")) { "missing fixture $name" }.use { it.readBytes() }

internal fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

internal fun ByteArray.startsWith(vararg b: Int) = size >= b.size && b.indices.all { u8(it) == b[it] }

/** Commands that wipe the recorder or change its password, USB mode, light or voice activation. */
internal val DANGEROUS_AA55 = listOf(0x1D, 0x1B, 0x1C, 0x1A, 0x30, 0x32)
internal val DANGEROUS_ESP32 = listOf(0x05, 0x06)

/** The only commands Callfolio has a use for. */
internal val ALLOWED_AA55 = listOf(0x02, 0x05, 0x07, 0x08, 0x0A, 0x0B, 0x0E, 0x12)
internal val ALLOWED_ESP32 = listOf(0x01, 0x02, 0x03, 0x04, 0x07)

internal fun assertHarmless(sent: List<ByteArray>) {
    assertTrue("nothing was sent", sent.isNotEmpty())
    for (b in sent) {
        if (b.startsWith(0x55, 0xAA)) {
            assertFalse("sent ${hex(b)}", b.u8(3) in DANGEROUS_AA55)
            assertTrue("sent ${hex(b)}", b.u8(3) in ALLOWED_AA55)
        } else {
            assertTrue("sent ${hex(b)}", b.startsWith(0x6A, 0xA6, 0xFC))
            assertFalse("sent ${hex(b)}", b.u8(3) in DANGEROUS_ESP32)
            assertTrue("sent ${hex(b)}", b.u8(3) in ALLOWED_ESP32)
        }
    }
}

/** Recorders name files in local time, which skips or repeats an hour twice a year. Tests should not. */
class InUtc : ExternalResource() {
    private val before = TimeZone.getDefault()
    override fun before() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    override fun after() = TimeZone.setDefault(before)
}

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderTests {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val zone = InUtc()

    private val utc: ZoneId = ZoneOffset.UTC
    private val now get() = System.currentTimeMillis()

    // MARK: Names and frames

    @Test fun namePrefixesPickTheFamily() {
        assertEquals(RecorderFamily.SZ2, RecorderNames.match("S100525_A1B2")?.family)
        assertEquals(RecorderFamily.SZ, RecorderNames.match("S100524")?.family)
        assertEquals(RecorderFamily.SZ, RecorderNames.match("SmartLink BLE")?.family)   // spaces become "_"
        assertEquals(RecorderFamily.ATS, RecorderNames.match("X100524-77")?.family)
        assertEquals(RecorderFamily.ATS, RecorderNames.match("VC_123")?.family)
        assertEquals(32_000.0, RecorderNames.match("Voice Recorder")!!.bytesPerSec, 0.0)
        assertEquals(RecorderFamily.ESP32, RecorderNames.match("FOCASE-9")?.family)
        assertNull(RecorderNames.match("AirPods"))
        assertNull(RecorderNames.match(null))
    }

    @Test fun aa55RequestBytes() {
        assertArrayEquals(bytes(0x55, 0xAA, 0x01, 0x05), AA55.list)
        assertArrayEquals(bytes(0x55, 0xAA, 0x01, 0x08), AA55.cancel)
        assertArrayEquals(bytes(0x55, 0xAA, 0x01, 0x0E), AA55.battery)
        assertArrayEquals(bytes(0x55, 0xAA, 0x01, 0x12), AA55.firmware)
        assertArrayEquals(bytes(0x55, 0xAA, 0x01, 0x0B), AA55.storage)
        val name = ascii("20261210153045")
        assertArrayEquals(bytes(0x55, 0xAA, 0x13, 0x07) + name + bytes(0x01, 0x02, 0x03, 0x04), AA55.download(name, 0x0102_0304))
        assertArrayEquals(bytes(0x55, 0xAA, 0x0F, 0x0A) + name, AA55.delete(name))
        val date = 1_796_916_645_000L // 2026-12-10 15:30:45 UTC
        assertArrayEquals(bytes(0x55, 0xAA, 0x0F, 0x02) + name, AA55.setTime(date, utc))
    }

    @Test fun aa55ListEntryAndInfoReplies() {
        val entry = bytes(0xAA, 0x55, 0x13, 0x05) + ascii("20261210153045") + bytes(0x00, 0x01, 0xB8, 0x00)
        val f = AA55.listEntry(AA55.parse(entry)!!, bytesPerSec = 2000.0)!!
        assertEquals(112_640, f.size)
        assertEquals(57.0, f.durationSec, 0.0)          // ceil(112640 / 2000)
        assertArrayEquals(ascii("20261210153045"), f.nameBytes)
        assertEquals("20261210153045", f.title)
        assertNotNull(f.recordedAt)

        assertTrue(AA55.isListEnd(AA55.parse(bytes(0xAA, 0x55, 0x01, 0x06))!!))
        assertTrue(AA55.isListEnd(AA55.parse(bytes(0xAA, 0x55, 0x01, 0xFE))!!))
        assertNull(AA55.parse(bytes(0x55, 0xAA, 0x01, 0x06)))

        assertEquals("1.0.3", AA55.firmware(AA55.parse(bytes(0xAA, 0x55, 0x06, 0x12) + ascii("1.0.3") + bytes(0, 0))!!))
        assertEquals(27_800.0, AA55.megabytes(AA55.parse(bytes(0xAA, 0x55, 0x03, 0x0C, 0x6C, 0x98))!!)!!, 0.0)
        assertEquals(65_536.0, AA55.megabytes(AA55.parse(bytes(0xAA, 0x55, 0x04, 0x0D, 0x01, 0x00, 0x00))!!)!!, 0.0)
    }

    @Test fun packedRepliesAreSplit() {
        fun assertSplit(packed: ByteArray, vararg frames: ByteArray) =
            assertEquals(frames.map { hex(it) }, AA55.split(packed).map { hex(it) })

        val e1 = bytes(0xAA, 0x55, 0x13, 0x05) + ascii("20261210153045") + bytes(0, 0, 1, 0)
        val e2 = bytes(0xAA, 0x55, 0x13, 0x05) + ascii("20261210160000") + bytes(0, 0, 2, 0)
        val end = bytes(0xAA, 0x55, 0x01, 0x06)
        assertSplit(e1 + e2 + end, e1, e2, end)
        // A frame with 2 trailing bytes (firmware) stays whole; so does one followed by its own trailer.
        val fw = bytes(0xAA, 0x55, 0x06, 0x12) + ascii("1.0.3") + bytes(0, 0)
        assertSplit(fw, fw)
        assertSplit(fw + end, fw, end)
        assertSplit(e1, e1)
    }

    @Test fun esp32Frames() {
        assertArrayEquals(bytes(0x6A, 0xA6, 0xFC, 0x01, 0x01, 0xF4, 0x00, 0x05, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36), ESP32.login("123456"))
        assertArrayEquals(bytes(0x31, 0x32, 0, 0, 0, 0), ESP32.login("12").takeLast(6).toByteArray())
        val file = RecorderFile("25010112300000060", ascii("250101123000"), "250101123000",
            size = null, durationSec = 60.0, recordedAt = null, esp32Duration = "00060")
        assertArrayEquals(bytes(0x6A, 0xA6, 0xFC, 0x04) + ascii("/25010112300000060"), ESP32.delete(file))
        assertArrayEquals(bytes(0x6A, 0xA6, 0xFC, 0x07) + ascii("202612101530"), ESP32.setTime(1_796_916_645_000, utc))

        val fw = ascii("E1.2")
        val reply = bytes(0x6A, 0xA6, 0xFC, 0x01, 0x01, 0x00, 0x50, 0x6C, 0x98, 0x78, 0x00, fw.size) + fw + bytes(0x00, 0x00, 0x02, 0x00, 0x01)
        assertEquals(ESP32.Login(ok = true, battery = 80, freeMB = 27_800.0, totalMB = 30_720.0, firmware = "E1.2", fileCount = 2, packageCount = 1),
            ESP32.parseLogin(reply))

        val list = ESP32.parseList("25010112300000060,25010213000000120,bad")
        assertEquals(listOf("250101123000", "250102130000"), list.map { it.title })
        assertEquals(listOf(60.0, 120.0), list.map { it.durationSec })
        assertEquals("00060", list.first().esp32Duration)
    }

    @Test fun datesFromFileNames() {
        assertEquals(1_765_377_000_000, RecorderDates.fromName("20251210143000", utc))
        assertEquals(1_765_324_800_000, RecorderDates.fromName("01_20251210_01", utc))
        assertNull(RecorderDates.fromName("hello"))
        assertNull(RecorderDates.fromName("20991231235959"))   // in the future: the clock was wrong
        assertNull(RecorderDates.fromName("20259910"))         // not a date
    }

    // MARK: Audio. What Android's own decoders make of these files is checked on the phone (AudioCheck).

    @Test fun sniffAndWrapOpus() {
        val opus = fixture("call1.opus40")
        assertEquals(RecorderAudio.Format.OPUS40, RecorderAudio.sniff(opus, RecorderFamily.SZ2))
        assertEquals(RecorderAudio.Format.OPUS40, RecorderAudio.sniff(opus, RecorderFamily.ATS))  // the bytes win over the name
        val raw = tmp.newFile("a.opus40").apply { writeBytes(opus) }
        assertEquals(56.32, RecorderAudio.convert(raw, RecorderAudio.Format.OPUS40, tmp.root.resolve("a.ogg")), 0.05)
    }

    @Test fun sniffAndKeepAMR() {
        val amr = fixture("call1.amr")
        assertEquals(RecorderAudio.Format.AMR, RecorderAudio.sniff(amr, RecorderFamily.ESP32))
        val raw = tmp.newFile("raw.amr")
        val out = tmp.root.resolve("b.amr")
        raw.writeBytes(amr)
        assertEquals(56.32, RecorderAudio.convert(raw, RecorderAudio.Format.AMR, out), 0.1)
        assertArrayEquals(amr, out.readBytes())
        // Frames with no file header get the one Android needs.
        raw.writeBytes(amr.copyOfRange(6, amr.size))
        assertEquals(56.32, RecorderAudio.convert(raw, RecorderAudio.Format.AMR, out), 0.1)
        assertArrayEquals(amr, out.readBytes())
        // A frame cut off at the end is left out.
        raw.writeBytes(amr + amr.copyOfRange(6, 20))
        assertEquals(56.32, RecorderAudio.convert(raw, RecorderAudio.Format.AMR, out), 0.0001)
        assertArrayEquals(amr, out.readBytes())
    }

    @Test fun ascAndUnknownAreKeptNotDecoded() {
        val asc = (0 until 60).fold(ByteArray(0)) { b, _ -> b + bytes(0x5B, 0x50) + Random.nextBytes(80) }
        assertEquals(RecorderAudio.Format.ASC, RecorderAudio.sniff(asc, RecorderFamily.ATS))
        val raw = tmp.newFile("c.raw").apply { writeBytes(asc) }
        val e = assertThrows(RecorderAudio.Failure.Unsupported::class.java) {
            RecorderAudio.convert(raw, RecorderAudio.Format.ASC, tmp.root.resolve("c.ogg"))
        }
        assertEquals(RecorderAudio.Format.ASC, e.format)
        assertArrayEquals(asc, raw.readBytes())
        val noise = Random.nextBytes(4_000)
        assertEquals(RecorderAudio.Format.UNKNOWN, RecorderAudio.sniff(noise, RecorderFamily.SZ))
        assertEquals(RecorderAudio.Format.PCM16, RecorderAudio.sniff(noise, RecorderFamily.ATS, 32_000.0))
    }

    // MARK: Client against the fake recorder

    private fun TestScope.fake(family: RecorderFamily, recordings: List<Pair<Long, ByteArray>>) =
        FakeRecorder.make(family, recordings, backgroundScope)

    private fun TestScope.client(fake: FakeRecorder, log: (String) -> Unit = {}): RecorderClient =
        RecorderClient(fake.family, RecorderNames.bytesPerSec(null, fake.family), fake, { currentTime }, log).apply { stallTimeout = 300 }

    @Test fun aa55ListDownloadResumeDelete() = runTest {
        val opus = fixture("call1.opus40")
        val small = opus.copyOf(8_000)
        val fake = fake(RecorderFamily.SZ2, listOf(now - 2 * HOUR to opus, now - HOUR to small))
        fake.stallAfter = 30_000     // goes silent once at 30 KB
        fake.chunk = 200
        val lines = mutableListOf<String>()
        val c = client(fake) { lines += it }

        val files = c.list()
        assertEquals(2, files.size)
        assertEquals(listOf(opus.size, small.size), files.map { it.size })

        val part = tmp.root.resolve("dl.raw")
        assertEquals(opus.size, c.download(files[0], part))
        assertArrayEquals(opus, part.readBytes())
        assertTrue("expected a stall and a resume", lines.any { "stalled at" in it })
        // The resume asked for the bytes after the ones already received.
        val resumes = fake.sent.filter { it.startsWith(0x55, 0xAA, 0x13, 0x07) }
        assertEquals(2, resumes.size)
        assertEquals(30_000L, be32(resumes[1], 18))

        // A download already complete on the phone is not requested again.
        val sentBefore = fake.sent.size
        c.download(files[0], part)
        assertEquals(sentBefore, fake.sent.size)

        c.delete(files[1])
        assertEquals(1, fake.files.size)
        try {
            c.delete(files[1])
            fail("deleting a missing file should fail")
        } catch (_: RecorderError.Refused) {
        }
    }

    @Test fun aa55ResumesAPartialFileFromAnEarlierConnection() = runTest {
        val opus = fixture("call1.opus40")
        val fake = fake(RecorderFamily.SZ, listOf(now to opus))
        val c = client(fake)
        val files = c.list()
        val part = tmp.newFile("partial.raw").apply { writeBytes(opus.copyOf(50_000)) }
        c.download(files[0], part)
        assertArrayEquals(opus, part.readBytes())
        val req = fake.sent.last { it.startsWith(0x55, 0xAA, 0x13, 0x07) }
        assertEquals(50_000L, be32(req, 18))
    }

    @Test fun aFileLargerThanTheRecordersStartsOver() = runTest {
        val opus = fixture("call1.opus40")
        val c = client(fake(RecorderFamily.SZ2, listOf(now to opus)))
        val part = tmp.newFile("large.raw").apply { writeBytes(Random.nextBytes(opus.size + 40)) }
        c.download(c.list()[0], part)
        assertArrayEquals(opus, part.readBytes())
    }

    @Test fun aa55InfoAndClock() = runTest {
        val fake = fake(RecorderFamily.SZ2, emptyList())
        val c = client(fake)
        c.setClock()
        assertEquals(14, fake.clock?.length)
        assertEquals(RecorderClient.Info(battery = 87, freeMB = 27_800.0, totalMB = 30_720.0, firmware = "1.0.3"), c.readInfo())
        assertTrue(c.list().isEmpty())
    }

    @Test fun esp32ListDownloadDelete() = runTest {
        val amr = fixture("call1.amr")
        // 12 files make a list longer than one 100-byte page.
        val fake = fake(RecorderFamily.ESP32, (0 until 12).map { now - (it + 1) * HOUR to amr })
        fake.stallAfter = 1        // drops a packet once
        val c = client(fake)

        val info = c.readInfo()
        assertEquals(87, info.battery)
        assertEquals("E1.2", info.firmware)

        val files = c.list()
        assertEquals(12, files.size)
        assertEquals(12, files.map { it.title }.toSet().size)

        val part = tmp.root.resolve("esp.amr")
        assertEquals(amr.size, c.download(files[0], part))
        assertArrayEquals(amr, part.readBytes())
        assertEquals(56.32, RecorderAudio.convert(part, RecorderAudio.Format.AMR, tmp.root.resolve("esp-out.amr")), 0.1)

        c.delete(files[0])
        assertEquals(11, fake.files.size)
    }

    @Test fun thePasswordIsNotInTheLog() = runTest {
        val fake = fake(RecorderFamily.ESP32, emptyList())
        fake.password = "481516"
        val lines = mutableListOf<String>()
        val c = client(fake, log = lines::add)
        c.password = "481516"
        c.list()
        val text = lines.joinToString("\n")
        assertTrue("the login itself should be logged", "6a a6 fc 01" in text)
        assertFalse("34 38 31 35 31 36" in text)
        assertFalse("481516" in text)
    }

    @Test fun deletingFromTheRecorderIsOffUntilTurnedOn() = assertFalse(RecorderSync.Options().cleanup)

    @Test fun esp32WrongPassword() = runTest {
        val fake = fake(RecorderFamily.ESP32, emptyList())
        fake.password = "123456"
        val c = client(fake)
        try {
            c.list()
            fail("expected wrong password")
        } catch (_: RecorderError.WrongPassword) {
        }
        c.password = "123456"
        assertTrue(c.list().isEmpty())
    }

    /** Callfolio must never send factory reset, password, USB or settings commands. */
    @Test fun noDangerousCommandsAreEverSent() = runTest {
        for (family in RecorderFamily.entries) {
            val data = fixture(if (family == RecorderFamily.ESP32) "call1.amr" else "call1.opus40")
            val fake = fake(family, listOf(now to data))
            val c = client(fake)
            c.setClock()
            c.readInfo()
            val file = c.list().first()
            c.download(file, tmp.root.resolve("$family.raw"))
            c.delete(file)
            c.cancel()
            assertHarmless(fake.sent)
        }
    }

    // MARK: Ledger

    @Test fun ledgerDeletesOnlyOldSavedRecordings() {
        val now = now
        fun file(key: String, daysAgo: Long) = RecorderFile(key, ascii(key), key, 100, 60.0, now - daysAgo * DAY)
        fun saved(e: RecorderLedger.Entry) = e.copy(state = RecorderLedger.State.IMPORTED, decodedSeconds = 60.0)
        val old = file("old", 40)
        val recent = file("recent", 5)
        val oldSkipped = file("skip", 60)
        val oldNew = file("new", 45)
        val oldBad = file("bad", 50)
        val l = RecorderLedger()
            .see(listOf(old, recent, oldNew, oldBad), now - 50 * DAY)
            .see(listOf(oldSkipped), now - 60 * DAY, RecorderLedger.State.SKIPPED)
            .update("old", ::saved).update("recent", ::saved)
            .update("bad") { it.copy(state = RecorderLedger.State.UNDECODABLE) }

        val all = listOf(old, recent, oldSkipped, oldNew, oldBad)
        assertEquals(listOf("old"), l.toDelete(all, keepDays = 30, now = now).map { it.key })
        assertEquals(emptyList<RecorderFile>(), l.toDelete(all, keepDays = 0, now = now))
        assertEquals(listOf("new"), l.toDownload(all).map { it.key })

        // Imported but seen only recently (clock was wrong on the recorder): kept.
        val l2 = RecorderLedger().see(listOf(old), now).update("old", ::saved)
        assertEquals(emptyList<RecorderFile>(), l2.toDelete(listOf(old), keepDays = 30, now = now))

        // Saved, but this phone never decoded it: kept.
        val l3 = l.update("old") { it.copy(decodedSeconds = null) }
        assertEquals(emptyList<RecorderFile>(), l3.toDelete(all, keepDays = 30, now = now))

        // Saved once, but not in any other state it may be in now, such as waiting to be imported again.
        for (state in RecorderLedger.State.entries - RecorderLedger.State.IMPORTED) {
            val l4 = l.update("old") { it.copy(state = state) }
            assertEquals("$state", emptyList<RecorderFile>(), l4.toDelete(all, keepDays = 30, now = now))
        }
    }

    @Test fun ledgerSurvivesARestart() {
        val files = RecorderFiles(tmp.root.resolve("recorder"))
        assertEquals(RecorderLedger(), files.loadLedger("AA:BB"))
        val l = RecorderLedger().see(listOf(RecorderFile("k", ascii("k"), "k", 100, 60.0, now)), now)
            .update("k") { it.copy(state = RecorderLedger.State.IMPORTED, decodedSeconds = 56.32, format = "opus40") }
        files.saveLedger("AA:BB", l)
        assertEquals(l, files.loadLedger("AA:BB"))
        assertEquals(RecorderLedger(), files.loadLedger("AA:CC"))
        // A damaged file reads as "nothing known", which deletes nothing.
        tmp.root.resolve("recorder").listFiles()!!.single { it.extension == "json" }.writeText("{\"entries\":{\"k\":")
        assertEquals(RecorderLedger(), files.loadLedger("AA:BB"))
    }
}
