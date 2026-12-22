package app.callfolio.recorder

import app.callfolio.recorder.RecorderLedger.State
import app.callfolio.recorder.RecorderSync.Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The whole of a sync against the simulated recorder, with a pretend Bluetooth link in between. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecorderSyncTests {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val zone = InUtc()

    /** A recorder in or out of range. Connecting takes a moment, as it does for real. */
    private class FakeLink(private val scope: CoroutineScope, var recorder: FakeRecorder) : RecorderLink {
        var inRange = true
        var known = true
        var layout = if (recorder.family == RecorderFamily.ESP32) GattLayout.ESP32 else GattLayout.AA55_ZERO
        var scans = 0
        private var waiting: Job? = null

        override var radio = Radio.ON
        override var isConnected = false
        override var onReceive: ((RecorderChannel, ByteArray) -> Unit)? = null
        override var onRadio: ((Radio) -> Unit)? = null
        override var onScan: ((ScannedRecorder) -> Unit)? = null
        override var onScanFailed: ((String) -> Unit)? = null
        override var onReady: ((GattLayout) -> Unit)? = null
        override var onDisconnect: ((Exception?) -> Unit)? = null
        override var log: (String) -> Unit = {}

        override fun startScan(known: RecorderSync.Paired?) { scans++ }
        override fun stopScan() {}
        override fun refresh() { onRadio?.invoke(radio) }
        override fun connect(id: String) = known && connect()
        override fun connect(scanned: ScannedRecorder) = connect()

        private fun connect(): Boolean {
            if (isConnected || waiting?.isActive == true) return true
            waiting = scope.launch {
                while (!inRange) delay(100)
                delay(300)
                isConnected = true
                recorder.onReceive = { channel, data -> if (isConnected) onReceive?.invoke(channel, data) }
                onReady?.invoke(layout)
            }
            return true
        }

        override fun disconnect() {
            waiting?.cancel()
            isConnected = false
        }

        /** The connection ends by itself, for this Bluetooth reason. */
        fun drop(reason: Int) {
            disconnect()
            onDisconnect?.invoke(GattDisconnect(reason))
        }

        override suspend fun send(data: ByteArray) {
            if (!isConnected) throw RecorderError.Disconnected()
            recorder.send(data)
        }
    }

    private class Saved(val file: File, val seconds: Double, val recordedAt: Long, val name: String)

    private class Host : RecorderHost {
        override var keepAudioDays = 30
        var accepts = true
        val calls = mutableListOf<Saved>()
        override suspend fun addRecording(file: File, durationSec: Double, recordedAt: Long, originalName: String): Boolean {
            assertTrue("the file is there when the app gets it", file.length() > 0)
            if (accepts) calls += Saved(file, durationSec, recordedAt, originalName)
            return accepts
        }
    }

    private class MapStore : RecorderStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun set(key: String, value: String?) { if (value == null) map -= key else map[key] = value }
    }

    /** One phone and one recorder. The date starts 60 days ago, so that tests can move it on by a month. */
    private inner class Rig(private val test: TestScope, family: RecorderFamily = RecorderFamily.SZ2, vararg recordings: Pair<Long, ByteArray>) {
        var today = System.currentTimeMillis() - 60 * DAY
        val fake = FakeRecorder.make(family, recordings.map { (ago, audio) -> today - ago to audio }, test.backgroundScope)
        val link = FakeLink(test.backgroundScope, fake)
        val host = Host()
        val store = MapStore()
        val dir: File = tmp.newFolder()
        val files = RecorderFiles(dir)
        var decodes = true
        var state = RecorderState()
        lateinit var core: RecorderCore
        val scanned = ScannedRecorder("AA:BB:CC:DD:EE:FF", if (family == RecorderFamily.ESP32) "FOCASE" else "S100525", -50, family, 0)

        init {
            launchApp()
            // Deleting is off until the user turns it on. Here it is on, so that every test also shows what is not deleted.
            core.setOptions(state.options.value.copy(cleanup = true))
        }

        private var process: CoroutineScope? = null

        /**
         * Also stands for Android stopping the app and starting it again: the old one ends with its connection, and
         * everything but the saved files and settings is new.
         */
        fun launchApp() {
            process?.cancel()
            link.disconnect()
            val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext[Job]))
            process = scope
            state = RecorderState()
            core = RecorderCore(state, scope, store, files, host, { link }, { decodes },
                io = StandardTestDispatcher(test.testScheduler), now = { today + test.currentTime }, steady = { test.currentTime })
        }

        suspend fun pair() {
            core.appOpened()
            core.pair(scanned)
            settle()
        }

        /** Pairs and says yes to importing what is there. */
        suspend fun pairAndImport() {
            pair()
            core.importExisting(true)
            settle()
        }

        /** Long enough for any sync. */
        suspend fun settle() = delay(60_000)

        suspend fun syncAgain() {
            core.sync()
            settle()
        }

        fun ledger() = files.loadLedger(scanned.id)
        fun states() = ledger().entries.values.map { it.state }
        fun leftovers() = dir.walk().filter { it.extension == "raw" || it.extension == "converted" }.map { it.name }.toList()
    }

    private val opus = fixture("call1.opus40")
    private val amr = fixture("call1.amr")

    // MARK: Importing

    @Test fun firstSyncAsksBeforeImportingWhatIsThere() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus, HOUR to opus.copyOf(40_000))
        r.pair()
        assertEquals(Phase.CONNECTED, r.state.phase.value)
        assertEquals(2, r.state.files.value.size)
        assertEquals(2, r.state.waitingChoice.value)
        assertEquals(listOf(State.SKIPPED, State.SKIPPED), r.states())
        assertTrue(r.host.calls.isEmpty())

        // The question survives a restart of the app.
        r.launchApp()
        assertEquals(2, r.state.waitingChoice.value)
        r.core.appOpened()
        r.settle()

        r.core.importExisting(true)
        r.settle()
        assertEquals(0, r.state.waitingChoice.value)
        assertEquals(listOf(State.IMPORTED, State.IMPORTED), r.states())
        // Newest first.
        assertEquals(listOf(20.0, 56.32), r.host.calls.map { it.seconds })
        val call = r.host.calls.last()
        assertEquals("ogg", call.file.extension)
        assertEquals("Recorder ${r.fake.files[0].title}", call.name)
        assertEquals((r.today - 2 * HOUR) / 1000, call.recordedAt / 1000)
        assertEquals(emptyList<String>(), r.leftovers())
        assertTrue(r.state.paired.value!!.verified)
        assertNull(r.state.lastError.value)
        assertNull(r.state.progress.value)
    }

    @Test fun onlyNewOnesLeavesTheOldOnesAlone() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pair()
        r.core.importExisting(false)
        r.settle()
        assertTrue(r.host.calls.isEmpty())

        // A new recording while connected: the check every few seconds finds it.
        r.fake.files += FakeRecorder.Recording(ascii(RecorderDates.format(r.today + currentTime, "yyyyMMddHHmmss")), opus)
        r.settle()
        assertEquals(1, r.host.calls.size)
        assertEquals(setOf(State.SKIPPED, State.IMPORTED), r.states().toSet())

        // And the old one can still be imported by hand.
        r.core.importOne(r.state.files.value.first { r.ledger()[it.key]?.state == State.SKIPPED })
        r.settle()
        assertEquals(2, r.host.calls.size)
    }

    @Test fun esp32RecordingsAreKeptAsAMR() = runTest {
        val r = Rig(this, RecorderFamily.ESP32, 2 * HOUR to amr)
        r.pairAndImport()
        val call = r.host.calls.single()
        assertEquals("amr", call.file.extension)
        assertArrayEquals(amr, call.file.readBytes())
        assertEquals(56.32, call.seconds, 0.001)
    }

    @Test fun aRecordingTheAppCannotSaveIsTriedAgain() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.host.accepts = false
        r.pairAndImport()
        assertEquals(listOf(State.NEW), r.states())
        assertFalse(r.state.paired.value!!.verified)
        assertEquals(RecorderError.NotSaved().message, r.state.lastError.value)
        assertTrue("nothing is left behind for the app", File(r.dir, "audio").list()!!.isEmpty())

        // The download is still on the phone: only the import is repeated.
        fun downloads() = r.fake.sent.count { it.startsWith(0x55, 0xAA, 0x13, 0x07) }
        val before = downloads()
        r.host.accepts = true
        r.syncAgain()
        assertEquals(1, r.host.calls.size)
        assertEquals(listOf(State.IMPORTED), r.states())
        assertEquals(before, downloads())
    }

    @Test fun audioNobodyCanDecodeIsKept() = runTest {
        val asc = (0 until 200).fold(ByteArray(0)) { b, i -> b + bytes(0x5B, 0x50) + ByteArray(80) { (i * it).toByte() } }
        val r = Rig(this, RecorderFamily.ATS, 2 * HOUR to asc)
        r.link.layout = GattLayout.AA55
        r.core.appOpened()
        r.core.pair(r.scanned.copy(name = "X100524"))
        r.settle()
        r.core.importExisting(true)
        r.settle()
        assertTrue(r.host.calls.isEmpty())
        assertEquals(listOf(State.UNDECODABLE), r.states())
        assertTrue("says why", "ASC" in r.state.lastError.value!!)
        assertArrayEquals(asc, r.files.raw(r.scanned.id, r.ledger().entries.keys.single()).readBytes())
    }

    @Test fun aRecordingTooShortToHearIsGivenUpAfterThreeTries() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus.copyOf(400))
        r.pairAndImport()
        assertEquals(listOf(State.NEW), r.states())
        repeat(2) { r.syncAgain() }
        assertEquals(listOf(State.UNDECODABLE), r.states())
        assertTrue(r.host.calls.isEmpty())
    }

    @Test fun aRecordingInProgressIsLeftForLater() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        r.fake.startRecording(opus, r.today + currentTime)
        delay(20_000)
        assertNotNull(r.state.recordingNow.value)
        r.core.sync()
        delay(10_000)
        assertEquals("not while it is being written", 1, r.host.calls.size)
        r.fake.stopRecording()
        r.settle()
        assertNull(r.state.recordingNow.value)
        assertEquals(2, r.host.calls.size)
        assertEquals(r.fake.files.last().audio.size / 40 * 0.02, r.host.calls.last().seconds, 0.001)
    }

    // MARK: Deleting from the recorder

    @Test fun deletesOnlyWhatIsSavedOldAndVerified() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus, HOUR to opus.copyOf(40_000))
        r.pairAndImport()
        val old = r.fake.files.map { it.title }

        r.today += 29 * DAY
        r.syncAgain()
        assertEquals("the keep period has not passed", 2, r.fake.files.size)

        // One more, recorded now.
        r.fake.files += FakeRecorder.Recording(ascii(RecorderDates.format(r.today + currentTime, "yyyyMMddHHmmss")), opus)
        r.today += 2 * DAY
        r.syncAgain()
        assertEquals(old, r.fake.deleted)
        assertEquals(1, r.fake.files.size)
        assertEquals(1, r.state.files.value.size)
        assertEquals(mapOf(State.DELETED to 2, State.IMPORTED to 1), r.states().groupingBy { it }.eachCount())
        assertHarmless(r.fake.sent)
    }

    @Test fun deletesNothingWhenAnyConditionIsMissing() = runTest {
        suspend fun check(why: String, recordings: Int = 1, change: suspend Rig.() -> Unit) {
            val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
            r.change()
            r.today += 45 * DAY
            r.syncAgain()
            r.syncAgain()
            assertEquals(why, emptyList<String>(), r.fake.deleted)
            assertFalse(why, r.fake.sent.any { it.startsWith(0x55, 0xAA, 0x0F, 0x0A) })
            assertEquals(why, recordings, r.fake.files.size)
        }
        check("switched off") {
            core.setOptions(RecorderSync.Options(cleanup = false))
            pairAndImport()
        }
        check("never switched on") {
            store.map.remove("cleanup")
            launchApp()
            pairAndImport()
        }
        check("the app keeps audio forever") {
            host.keepAudioDays = 0
            pairAndImport()
        }
        check("never imported") {
            pair()
            core.importExisting(false)
        }
        check("the app did not save it") {
            host.accepts = false
            pairAndImport()
        }
        check("this phone could not decode it") {
            decodes = false
            pairAndImport()
            assertEquals("imported all the same", 1, host.calls.size)
            assertFalse(state.paired.value!!.verified)
        }
        check("this phone could not decode it, though it did decode another one") {
            decodes = false
            pairAndImport()
            decodes = true
            fake.files += FakeRecorder.Recording(ascii(RecorderDates.format(today + currentTime, "yyyyMMddHHmmss")), opus)
            settle()
            assertTrue(state.paired.value!!.verified)
            fake.files.removeLast()
        }
        check("seen only just now, whatever its name says") {
            pairAndImport()
            // The date moves on in check(), so the first sight has to move with it.
            files.saveLedger(scanned.id, ledger().let { l -> l.update(l.entries.keys.single()) { it.copy(firstSeen = it.firstSeen + 40 * DAY) } })
        }
        check("the recorder was not verified") {
            pairAndImport()
            store.map["paired"] = store.map.getValue("paired").replace("\"verified\":true", "\"verified\":false")
            launchApp()
            core.appOpened()
        }
    }

    /** Factory reset, password, USB and settings commands are never sent, whatever a sync does. */
    @Test fun aWholeSyncSendsOnlyHarmlessCommands() = runTest {
        for (family in RecorderFamily.entries) {
            val r = Rig(this, family, 2 * HOUR to if (family == RecorderFamily.ESP32) amr else opus)
            r.fake.stallAfter = 20_000
            r.core.setOptions(RecorderSync.Options(cleanup = true, password = "888888"))
            r.pairAndImport()
            assertEquals("$family", 1, r.host.calls.size)
            r.today += 31 * DAY
            r.syncAgain()
            assertEquals("$family", 1, r.fake.deleted.size)
            r.core.forget()
            assertHarmless(r.fake.sent)
        }
    }

    // MARK: Connection

    @Test fun theRecorderLeavesToRecordAndComesBack() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        val left = r.today + currentTime
        r.link.inRange = false
        r.link.drop(0x13)
        assertEquals(left, r.state.recordingNow.value?.startedAt)
        assertEquals(Phase.SEARCHING, r.state.phase.value)
        delay(5 * 60_000)

        // Still so after a restart of the app.
        r.launchApp()
        assertEquals(left, r.state.recordingNow.value?.startedAt)
        r.core.appOpened()

        r.fake.files += FakeRecorder.Recording(ascii(RecorderDates.format(left, "yyyyMMddHHmmss")), opus)
        r.link.inRange = true
        r.settle()
        assertNull(r.state.recordingNow.value)
        assertEquals(2, r.host.calls.size)
        assertTrue(r.state.log.value.any { "recorded while offline" in it })
    }

    @Test fun anyOtherDisconnectIsNotARecording() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        r.link.drop(0x08)
        assertNull(r.state.recordingNow.value)
        r.settle()
        assertEquals("connected again by itself", Phase.CONNECTED, r.state.phase.value)
    }

    @Test fun aDownloadGoesOnWhereTheConnectionBroke() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.fake.pace = 20
        r.pair()
        r.core.importExisting(true)
        while ((r.state.progress.value?.bytes ?: 0) < 30_000) delay(10)
        r.link.drop(0x08)
        r.settle()
        val offsets = r.fake.sent.filter { it.startsWith(0x55, 0xAA, 0x13, 0x07) }.map { be32(it, 18) }
        assertEquals(2, offsets.size)
        assertEquals(0L, offsets[0])
        assertTrue("resumed from $offsets", offsets[1] >= 30_000)
        assertEquals(56.32, r.host.calls.single().seconds, 0.001)
        assertEquals("a lost connection is not a failed download", 0, r.ledger().entries.values.single().failures)
    }

    @Test fun letsGoWhenCallfolioLeavesTheScreen() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        // Turning the phone: closed and open again at once.
        r.core.appClosed()
        delay(300)
        r.core.appOpened()
        delay(10_000)
        assertTrue(r.link.isConnected)

        r.core.appClosed()
        delay(10_000)
        assertFalse(r.link.isConnected)
        assertNull("Callfolio left, not the recorder", r.state.recordingNow.value)
        val sent = r.fake.sent.size
        delay(10 * 60_000)
        assertEquals("nothing goes on in the background", sent, r.fake.sent.size)

        r.core.appOpened()
        r.settle()
        assertEquals(Phase.CONNECTED, r.state.phase.value)
    }

    @Test fun backgroundSyncIsLimitedInTime() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        r.core.appClosed()
        r.settle()

        // Out of range: gives up and lets go.
        r.link.inRange = false
        var start = currentTime
        assertFalse(r.core.backgroundSync(connectWithin = 45_000, limit = 540_000))
        assertEquals(45_000L, currentTime - start)
        assertFalse(r.link.isConnected)

        // Too little time for the whole download: stops the transfer and keeps what it has.
        val title = RecorderDates.format(r.today + currentTime, "yyyyMMddHHmmss")
        r.fake.files += FakeRecorder.Recording(ascii(title), opus)
        r.fake.pace = 100
        r.link.inRange = true
        start = currentTime
        assertFalse(r.core.backgroundSync(connectWithin = 45_000, limit = 30_000))
        assertTrue(currentTime - start < 40_000)
        assertFalse(r.link.isConnected)
        assertArrayEquals(AA55.cancel, r.fake.sent.last())
        assertEquals(1, r.host.calls.size)
        val entry = r.ledger().entries.values.single { it.title == title }
        assertEquals(State.NEW, entry.state)
        assertEquals(0, entry.failures)

        // The next one finishes it.
        r.fake.pace = 0
        assertTrue(r.core.backgroundSync(connectWithin = 45_000, limit = 540_000))
        assertEquals(2, r.host.calls.size)
        assertTrue(be32(r.fake.sent.last { it.startsWith(0x55, 0xAA, 0x13, 0x07) }, 18) > 0)
        assertFalse(r.link.isConnected)

        // Not when the user switched automatic syncing off.
        r.core.setOptions(RecorderSync.Options(autoSync = false))
        assertFalse(r.core.backgroundSync(connectWithin = 45_000, limit = 540_000))
    }

    @Test fun aRecorderAndroidForgotIsFoundByScanning() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        r.link.known = false
        r.launchApp()
        r.core.appOpened()
        delay(1_000)
        assertEquals(1, r.link.scans)
        // Another recorder of the same model has the same name. It is someone else's: left alone, however long it takes.
        repeat(3) {
            r.link.onScan?.invoke(r.scanned.copy(id = "11:22:33:44:55:66"))
            r.settle()
        }
        assertEquals(Phase.SEARCHING, r.state.phase.value)
        assertFalse(r.link.isConnected)
        assertEquals(1, r.state.log.value.count { "another S100525 is nearby" in it })
        r.link.onScan?.invoke(r.scanned)
        r.settle()
        assertEquals(Phase.CONNECTED, r.state.phase.value)
        assertEquals(r.scanned.id, r.state.paired.value?.id)
        assertEquals("not imported twice", 1, r.host.calls.size)
    }

    // MARK: Pairing

    @Test fun forgettingDeletesNothingAndPairingAgainRemembers() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        r.core.forget()
        r.settle()
        assertNull(r.state.paired.value)
        assertEquals(Phase.NOT_PAIRED, r.state.phase.value)
        assertNull(r.store["paired"])
        assertFalse(r.link.isConnected)
        assertEquals(1, r.fake.files.size)
        assertTrue(r.host.calls.single().file.exists())

        r.pair()
        assertEquals(0, r.state.waitingChoice.value)
        assertEquals(1, r.host.calls.size)
        assertEquals(listOf(State.IMPORTED), r.states())
    }

    @Test fun forgettingInTheMiddleOfADownloadStopsIt() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.fake.pace = 20
        r.pair()
        r.core.importExisting(true)
        delay(8_000)
        assertNotNull(r.state.progress.value)
        r.core.forget()
        r.settle()
        assertNull(r.state.progress.value)
        assertEquals(Phase.NOT_PAIRED, r.state.phase.value)
        assertTrue(r.host.calls.isEmpty())
        // And a new pairing works.
        r.fake.pace = 0
        r.pair()
        r.syncAgain()
        assertEquals(Phase.CONNECTED, r.state.phase.value)
    }

    @Test fun pairingThatFailsSaysWhatToDo() = runTest {
        val r = Rig(this, RecorderFamily.SZ2)
        r.link.inRange = false
        r.core.appOpened()
        r.core.pair(r.scanned)
        assertEquals(Phase.CONNECTING, r.state.phase.value)
        r.link.drop(133)
        assertEquals(Phase.NOT_PAIRED, r.state.phase.value)
        assertTrue(r.state.lastError.value!!.startsWith("Could not connect."))
        r.core.pair(r.scanned)
        r.link.disconnect()
        r.link.onDisconnect?.invoke(RecorderError.UnknownDevice())
        assertEquals(RecorderError.UnknownDevice().message, r.state.lastError.value)
        assertNull(r.state.paired.value)
    }

    @Test fun optionsAndPairingSurviveARestart() = runTest {
        val r = Rig(this, RecorderFamily.ESP32, 2 * HOUR to amr)
        r.fake.password = "123456"
        r.core.setOptions(RecorderSync.Options(autoSync = true, cleanup = false, password = "123456"))
        r.pairAndImport()
        assertEquals(1, r.host.calls.size)
        r.launchApp()
        assertEquals(RecorderSync.Options(autoSync = true, cleanup = false, password = "123456"), r.state.options.value)
        assertEquals(RecorderFamily.ESP32, r.state.paired.value?.family)
        assertTrue(r.state.paired.value!!.verified)
        assertNotNull(r.state.lastSync.value)
        // Settings that make no sense read as "not paired" rather than crash.
        r.store.map["paired"] = "{\"id\":"
        r.launchApp()
        assertNull(r.state.paired.value)
    }

    @Test fun bluetoothOffAndNotAllowed() = runTest {
        val r = Rig(this, RecorderFamily.SZ2, 2 * HOUR to opus)
        r.pairAndImport()
        r.link.disconnect()
        r.link.radio = Radio.OFF
        r.link.onDisconnect?.invoke(null)
        r.link.refresh()
        r.settle()
        assertEquals(Phase.BLUETOOTH_OFF, r.state.phase.value)
        r.link.radio = Radio.UNAUTHORIZED
        r.core.startScan()
        r.core.refresh()
        assertEquals(Phase.UNAUTHORIZED, r.state.phase.value)
        assertFalse(r.state.scanning.value)
        r.link.radio = Radio.ON
        r.core.refresh()
        r.settle()
        assertEquals(Phase.CONNECTED, r.state.phase.value)
    }

    @Test fun demoRecorderWorksWithoutBluetooth() = runTest {
        val r = Rig(this)
        r.link.radio = Radio.UNSUPPORTED
        r.core = RecorderCore(r.state, backgroundScope, r.store, r.files, r.host, { r.link }, { true },
            demoAudio = { listOf(r.today - HOUR to opus) }, io = StandardTestDispatcher(testScheduler),
            now = { r.today + currentTime }, steady = { currentTime })
        r.core.appOpened()
        r.core.pairDemo(RecorderFamily.SZ2)
        r.settle()
        r.core.importExisting(true)
        r.settle()
        assertEquals(1, r.host.calls.size)
        r.core.toggleDemoRecording()
        assertNotNull(r.state.recordingNow.value)
        delay(30_000)
        r.core.toggleDemoRecording()
        r.settle()
        assertNull(r.state.recordingNow.value)
        assertEquals(2, r.host.calls.size)
    }
}
