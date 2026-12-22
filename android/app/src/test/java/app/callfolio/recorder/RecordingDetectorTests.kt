package app.callfolio.recorder

import app.callfolio.recorder.RecordingDetector.Event
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingDetectorTests {
    private val t0 = 1_766_300_000_000L

    private fun file(name: String, size: Int, start: Long? = null) =
        RecorderFile(name, ascii(name), name, size, durationSec = size / 2000.0, recordedAt = start)

    @Test fun firstListOnlySetsTheBaseline() {
        val d = RecordingDetector()
        assertNull(d.update(listOf(file("a", 10_000)), t0))
        assertNull(d.live)
    }

    @Test fun aGrowingFileIsARecordingUntilItStopsGrowing() {
        val d = RecordingDetector()
        d.quiet = 8_000
        val start = t0 - 5_000
        fun list(size: Int) = listOf(file("old", 50_000), file("rec", size, start))
        d.update(list(10_000), t0)

        // Grew: recording, timed from the name.
        val live = (d.update(list(18_000), t0 + 4_000) as Event.Started).live
        assertEquals("rec", live.key)
        assertEquals(start, live.startedAt)

        // Still growing: no new event.
        assertNull(d.update(list(26_000), t0 + 8_000))
        // Still for less than `quiet` (the recorder may write in blocks): still recording.
        assertNull(d.update(list(26_000), t0 + 12_000))
        assertEquals("rec", d.live?.key)
        // Still for longer: finished.
        assertEquals("rec", (d.update(list(26_000), t0 + 17_000) as Event.Ended).live.key)
        assertNull(d.live)
    }

    @Test fun aNewFileCountsAsARecordingThatStarted() {
        val d = RecordingDetector()
        d.update(listOf(file("old", 50_000)), t0)
        val e = d.update(listOf(file("old", 50_000), file("new", 4_000, t0 + 1_000)), t0 + 4_000)
        assertEquals("new", (e as Event.Started).live.key)
    }

    @Test fun startTimeFallsBackToTheLengthWhenTheClockIsWrong() {
        // Named a day earlier, but only 60 s long: the recorder's clock was off.
        assertEquals(t0 - 60_000, RecordingDetector.startTime(file("x", 120_000, t0 - DAY), t0))
        // No date in the name.
        assertEquals(t0 - 10_000, RecordingDetector.startTime(file("y", 20_000), t0))
    }

    @Test fun aFileThatDisappearsEndsTheRecording() {
        val d = RecordingDetector()
        d.update(listOf(file("rec", 1_000)), t0)
        d.update(listOf(file("rec", 5_000)), t0 + 4_000)
        assertNotNull(d.live)
        assertTrue(d.update(emptyList(), t0 + 8_000) is Event.Ended)
    }

    @Test fun resetForgetsTheBaseline() {
        val d = RecordingDetector()
        d.update(listOf(file("rec", 1_000)), t0)
        d.reset()
        assertNull("first list after a reset", d.update(listOf(file("rec", 5_000)), t0 + 4_000))
    }

    /** The quick recording check keeps list traffic out of the Bluetooth log, but not other frames. */
    @Test fun quietListStaysOutOfTheLog() = runTest {
        val fake = FakeRecorder.make(RecorderFamily.SZ2, listOf(System.currentTimeMillis() to ByteArray(4_000)), backgroundScope)
        val lines = mutableListOf<String>()
        val c = RecorderClient(RecorderFamily.SZ2, 2000.0, fake, { currentTime }) { lines += it }
        assertEquals(1, c.list(quiet = true).size)
        assertTrue("unexpected log lines: $lines", lines.isEmpty())
        c.list()
        assertFalse(lines.isEmpty())
    }

    /** The S100525 closes the connection itself when it starts recording; a timeout means out of range or asleep. */
    @Test fun onlyTheRecordersOwnDisconnectMeansRecording() {
        assertTrue(RecorderCore.isRecordingDisconnect(GattDisconnect(0x13)))
        assertFalse(RecorderCore.isRecordingDisconnect(GattDisconnect(0x08)))   // timed out
        assertFalse(RecorderCore.isRecordingDisconnect(GattDisconnect(0x16)))   // the phone disconnected
        assertFalse(RecorderCore.isRecordingDisconnect(GattDisconnect(133)))    // Android's "something went wrong"
        assertFalse(RecorderCore.isRecordingDisconnect(null))
        assertFalse(RecorderCore.isRecordingDisconnect(RecorderError.Disconnected()))
    }
}
