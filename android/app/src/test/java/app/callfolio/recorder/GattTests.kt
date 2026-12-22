package app.callfolio.recorder

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class GattTests {
    // Android's property bits: read 2, write without response 4, write 8, notify 16.
    private fun short(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
    private fun char(service: UUID, uuid: UUID, properties: Int) = GattChar(service, uuid, properties, uuid.toString())

    /** The S100525 as seen on real hardware (docs/PROTOCOL.md, section 7). */
    @Test fun findsTheS100525sChannels() {
        val s = short("200a")
        val found = GattChannels.find(listOf(
            char(short("1800"), short("2a00"), 2),
            char(s, short("202a"), 8 or 4), char(s, short("203a"), 16), char(s, short("204a"), 2 or 16),
        ))!!
        assertEquals(GattLayout.AA55_ZERO, found.layout)
        assertEquals(short("202a"), found.write.uuid)
        assertFalse(found.withResponse)
        assertEquals(mapOf(short("203a") to RecorderChannel.REPLY, short("204a") to RecorderChannel.DATA),
            found.notify.entries.associate { it.key.uuid to it.value })
        assertEquals("write,writeNoResp", found.write.describe())
        assertEquals("read,notify", found.notify.keys.last().describe())
    }

    @Test fun findsTheOtherLayouts() {
        fun long(slice: String) = UUID.fromString("00$slice-f69a-11e8-8eb2-f2801f1b9fd1")
        val sz = GattChannels.find(listOf(
            char(long("11200a"), long("11201a"), 16), char(long("11200a"), long("11202a"), 8),
            char(long("11200a"), long("11203a"), 16), char(long("11200a"), long("11204a"), 16),
        ))!!
        assertEquals(GattLayout.AA55, sz.layout)
        assertTrue("it only takes writes with response", sz.withResponse)
        assertTrue(RecorderChannel.LIVE in sz.notify.values)

        val esp = GattChannels.find(listOf(char(short("ff01"), short("aa01"), 8 or 4 or 16)))!!
        assertEquals(GattLayout.ESP32, esp.layout)
        assertTrue(esp.withResponse)
        assertEquals(listOf(RecorderChannel.REPLY), esp.notify.values.toList())

        assertNull("headphones", GattChannels.find(listOf(char(short("180f"), short("2a19"), 2 or 16))))
        assertNull("aa01 of another service", GattChannels.find(listOf(char(short("180f"), short("aa01"), 8 or 16))))
    }

    @Test fun nameAndLayoutDecideTheFamily() {
        val lines = mutableListOf<String>()
        fun family(name: String?, layout: GattLayout) = RecorderCore.family(name, layout) { lines += it }
        assertEquals(RecorderFamily.SZ2 to 2000.0, family("S100525_A1", GattLayout.AA55_ZERO))
        assertEquals(RecorderFamily.ATS to 32_000.0, family("VC_1", GattLayout.AA55))
        assertTrue(lines.isEmpty())
        // The layout wins over a name that contradicts it, and stands in for one Callfolio does not know.
        assertEquals(RecorderFamily.ESP32 to 0.0, family("S100525", GattLayout.ESP32))
        assertEquals(RecorderFamily.SZ to 2000.0, family("FOCASE", GattLayout.AA55))
        assertEquals(RecorderFamily.SZ2 to 2000.0, family("Something", GattLayout.AA55_ZERO))
        assertEquals(3, lines.size)
    }

    @Test fun gattOperationsWaitForEachOther() = runTest {
        val q = GattQueue()
        var running = 0
        val order = mutableListOf<Int>()
        val all = (1..5).map { n ->
            async {
                q.run(GattQueue.Op.WRITE, 1_000) {
                    assertEquals("two operations at once", 0, running)
                    running++
                    order += n
                    backgroundScope.launch {
                        delay(20)
                        running--
                        q.done(GattQueue.Op.WRITE, 0)
                    }
                    true
                }
            }
        }
        assertEquals(List(5) { 0 }, all.awaitAll())
        assertEquals((1..5).toList(), order)
        assertEquals(100L, currentTime)
    }

    @Test fun gattQueueHandlesBusySilenceAndALostConnection() = runTest {
        val q = GattQueue()
        // Busy twice, then accepted. A callback for another operation does not count.
        var tries = 0
        val busy = q.run(GattQueue.Op.NOTIFY, 1_000) {
            if (++tries == 3) backgroundScope.launch {
                q.done(GattQueue.Op.MTU, 7)
                delay(10)
                q.done(GattQueue.Op.NOTIFY, 0)
            }
            tries == 3
        }
        assertEquals(0, busy)
        assertNull("no callback", q.run(GattQueue.Op.WRITE, 1_000) { true })
        assertNull("never accepted", q.run(GattQueue.Op.WRITE, 1_000) { false })
        // A lost connection ends the wait at once, and everything after it.
        val start = currentTime
        backgroundScope.launch {
            delay(50)
            q.close()
        }
        assertNull(q.run(GattQueue.Op.WRITE, 60_000) { true })
        assertEquals(50L, currentTime - start)
        var started = false
        assertNull(q.run(GattQueue.Op.WRITE, 60_000) { started = true; true })
        assertFalse(started)
    }
}
