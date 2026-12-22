package app.callfolio.recorder

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Test

class StressTests {
    /**
     * The same client does clock, info and list, many times, for each family: the list must never come back empty.
     * In real time, unlike the other tests, so that the timeouts and the replies really race.
     */
    @Test fun listAfterInfoNeverEmpty() = runBlocking {
        val opus = fixture("call1.opus40")
        val amr = fixture("call1.amr")
        repeat(8) { round ->
            for (family in listOf(RecorderFamily.SZ, RecorderFamily.SZ2, RecorderFamily.ESP32)) {
                val audio = if (family == RecorderFamily.ESP32) amr else opus
                val fake = FakeRecorder.make(family, listOf(System.currentTimeMillis() to audio), this)
                val lines = mutableListOf<String>()
                val c = RecorderClient(family, 2000.0, fake) { lines += it }
                c.stallTimeout = 300
                c.setClock()
                c.readInfo()
                assertFalse("round $round $family: empty list\n" + lines.joinToString("\n"), c.list().isEmpty())
            }
        }
    }
}
