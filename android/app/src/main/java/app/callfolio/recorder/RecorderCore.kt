package app.callfolio.recorder

import app.callfolio.recorder.RecorderSync.Options
import app.callfolio.recorder.RecorderSync.Paired
import app.callfolio.recorder.RecorderSync.Phase
import app.callfolio.recorder.RecorderSync.Progress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

/** What the screen shows. Only [RecorderCore] writes to it. */
internal class RecorderState {
    val paired = MutableStateFlow<Paired?>(null)
    val phase = MutableStateFlow(Phase.NOT_PAIRED)
    val radio = MutableStateFlow(Radio.UNKNOWN)
    val info = MutableStateFlow(RecorderClient.Info())
    val files = MutableStateFlow<List<RecorderFile>>(emptyList())
    val ledger = MutableStateFlow(RecorderLedger())
    val progress = MutableStateFlow<Progress?>(null)
    val lastSync = MutableStateFlow<Long?>(null)
    val lastError = MutableStateFlow<String?>(null)
    val scanResults = MutableStateFlow<List<ScannedRecorder>>(emptyList())
    val scanning = MutableStateFlow(false)
    val waitingChoice = MutableStateFlow(0)
    val recordingNow = MutableStateFlow<RecordingDetector.Live?>(null)
    val options = MutableStateFlow(Options())
    val log = MutableStateFlow<List<String>>(emptyList())
}

/** Pairing and options, as text by name: SharedPreferences on the phone, a map in tests. */
internal interface RecorderStore {
    operator fun get(key: String): String?
    operator fun set(key: String, value: String?)
}

/**
 * Keeps Callfolio in sync with the paired recorder: connects when it is in range, downloads new recordings,
 * hands them to the app, and deletes recordings Callfolio already saved once they are older than the keep period.
 * Everything runs in [scope], on one thread. Nothing here needs Android, so all of it is tested.
 */
internal class RecorderCore(
    private val state: RecorderState,
    private val scope: CoroutineScope,
    private val store: RecorderStore,
    private val files: RecorderFiles,
    private val host: RecorderHost,
    private val makeLink: () -> RecorderLink,
    /** Whether this phone really decodes the file. */
    private val decodes: suspend (File) -> Boolean,
    /** The recordings a demo recorder holds. */
    private val demoAudio: (RecorderFamily) -> List<Pair<Long, ByteArray>> = { emptyList() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
    private val steady: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var link: RecorderLink? = null
    private var fake: FakeRecorder? = null
    private var client: RecorderClient? = null
    private var pairing: ScannedRecorder? = null

    /** Callfolio is on screen, or a background sync is running. Only then does it hold on to the recorder. */
    private var open = false
    private var inBackground = false
    private val wanted get() = open || inBackground

    private var syncJob: Job? = null
    private var queuedSync = false
    private var watchJob: Job? = null
    private var reconnectJob: Job? = null
    private var closeJob: Job? = null
    private var reconnectDelay = FIRST_RETRY
    private val detector = RecordingDetector()
    private var probing = false
    private var lastLiveHint: Long? = null
    private var lastProgress = 0L
    private var sawAnother = false

    /**
     * When the recorder dropped the connection on its own. The S100525 turns Bluetooth off while it records:
     * it disconnects the second a recording starts and comes back a second after it stops.
     * Kept across restarts of the app; cleared when the recorder is back.
     */
    private var offlineSince: Long? = null

    /** After the recorder is back: check that a recording really was made, for the log. */
    private var confirmSince: Long? = null

    private val paired get() = state.paired.value
    private val options get() = state.options.value

    init {
        state.options.value = Options(
            autoSync = store["autoSync"] != "false",
            cleanup = store["cleanup"] == "true",
            password = store["password"] ?: "888888",
        )
        state.paired.value = store["paired"]?.let {
            try {
                json.decodeFromString<Paired>(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        state.lastSync.value = store["lastSync"]?.toLongOrNull()
        trimLog()
        paired?.let { p ->
            state.ledger.value = files.loadLedger(p.id)
            state.waitingChoice.value = store["waitingChoice"]?.toIntOrNull() ?: 0
            state.phase.value = Phase.SEARCHING
            offlineSince = store["offlineSince"]?.toLongOrNull()?.also { state.recordingNow.value = offlineRecording(it) }
        }
    }

    // MARK: Open and closed

    /** Callfolio came on screen. */
    fun appOpened() {
        open = true
        closeJob?.cancel()
        val p = paired ?: return
        if (p.demo) {
            if (client == null) connectDemo(p)
            return
        }
        ensureLink().refresh()
        if (client != null && options.autoSync && now() - (state.lastSync.value ?: 0) > 30_000) sync()
    }

    /**
     * Callfolio left the screen. Android soon stops an app that is not on screen, so the recorder is let go: it is
     * free for another phone, and Callfolio does not hear late, all at once, that it left to record.
     */
    fun appClosed() {
        open = false
        closeJob?.cancel()
        closeJob = scope.launch {
            // Turning the phone also closes the screen for a moment. A running sync goes on for as long as Android lets it.
            delay(5_000)
            while (syncJob != null) syncJob?.join()
            if (!wanted) letGo()
        }
    }

    private fun letGo() {
        stopScan()
        reconnectJob?.cancel()
        pairing = null
        client?.disconnected()
        client = null
        stopWatching()
        if (paired?.demo == true) return
        if (link?.isConnected == true) log("Callfolio is not on screen: disconnecting")
        link?.disconnect()
        link?.stopScan()
        when (state.phase.value) {
            Phase.CONNECTING, Phase.CONNECTED, Phase.SYNCING ->
                state.phase.value = if (paired == null) Phase.NOT_PAIRED else Phase.SEARCHING
            else -> {}
        }
    }

    /** Permissions may have changed. */
    fun refresh() = ensureLink().refresh()

    private fun ensureLink(): RecorderLink = link ?: makeLink().also { l ->
        l.log = ::log
        l.onRadio = ::radioChanged
        l.onScan = ::scanned
        l.onScanFailed = {
            state.scanning.value = false
            state.lastError.value = it
        }
        l.onReady = ::ready
        l.onDisconnect = ::lost
        link = l
        state.radio.value = l.radio
    }

    private fun radioChanged(r: Radio) {
        state.radio.value = r
        if (paired?.demo == true) return
        when (r) {
            Radio.ON -> if (paired != null) reconnect() else if (pairing == null) state.phase.value = Phase.NOT_PAIRED
            Radio.UNAUTHORIZED -> {
                state.scanning.value = false
                state.phase.value = Phase.UNAUTHORIZED
            }
            Radio.OFF, Radio.UNSUPPORTED -> state.phase.value = if (paired == null) Phase.NOT_PAIRED else Phase.BLUETOOTH_OFF
            Radio.UNKNOWN -> {}
        }
    }

    /** Connects to the paired recorder, now or when it comes in range. */
    fun reconnect() {
        val p = paired ?: return
        val link = link ?: return
        if (p.demo || client != null || pairing != null || !wanted || link.radio != Radio.ON) return
        state.phase.value = Phase.SEARCHING
        if (link.connect(p.id)) return
        log("Android does not know this recorder any more; scanning for it")
        sawAnother = false
        link.startScan(p)
    }

    // MARK: Pairing

    fun startScan() {
        val link = ensureLink()
        state.scanResults.value = emptyList()
        state.lastError.value = null
        state.scanning.value = true
        link.startScan()
        state.radio.value = link.radio
    }

    fun stopScan() {
        if (!state.scanning.value) return
        state.scanning.value = false
        link?.stopScan()
    }

    private fun scanned(r: ScannedRecorder) {
        if (state.scanning.value) state.scanResults.update { seen ->
            val i = seen.indexOfFirst { it.id == r.id }
            if (i < 0) seen + r else seen.toMutableList().apply { this[i] = r }
        }
        val p = paired ?: return
        if (pairing != null || p.demo || client != null || state.phase.value != Phase.SEARCHING) return
        if (r.id == p.id) {
            log("found ${r.name}")
            link?.stopScan()
            link?.connect(r)
        } else if (r.name == p.name && !sawAnother) {
            // Every recorder of a model has the same name, and on Android the address is the device's own. So this is
            // most likely someone else's, while the paired one is away recording: never switch to it unasked.
            sawAnother = true
            log("another ${r.name} is nearby, with a different Bluetooth address. If it is yours, forget this one and pair again")
        }
    }

    fun pair(r: ScannedRecorder) {
        stopScan()
        val link = ensureLink()
        link.stopScan()
        pairing = r
        state.phase.value = Phase.CONNECTING
        state.lastError.value = null
        if (!link.connect(r)) {
            state.lastError.value = "Could not reach ${r.name}. Turn it on and try again."
            pairing = null
            state.phase.value = if (paired == null) Phase.NOT_PAIRED else Phase.SEARCHING
        }
    }

    fun forget() {
        syncJob?.cancel()
        syncJob = null
        queuedSync = false
        reconnectJob?.cancel()
        stopWatching()
        setOffline(null)
        confirmSince = null
        link?.stopScan()
        link?.disconnect()
        client?.disconnected()
        client = null
        fake?.stopRecording()
        fake = null
        pairing = null
        savePaired(null)
        state.files.value = emptyList()
        state.info.value = RecorderClient.Info()
        state.progress.value = null
        state.lastError.value = null
        setWaitingChoice(0)
        state.phase.value = Phase.NOT_PAIRED
        log("forgot the recorder")
    }

    private fun savePaired(p: Paired?) {
        state.paired.value = p
        store["paired"] = p?.let { json.encodeToString(it) }
    }

    private fun setWaitingChoice(n: Int) {
        state.waitingChoice.value = n
        store["waitingChoice"] = if (n > 0) n.toString() else null
    }

    fun setOptions(o: Options) {
        state.options.value = o
        store["autoSync"] = o.autoSync.toString()
        store["cleanup"] = o.cleanup.toString()
        store["password"] = o.password
    }

    // MARK: Connected

    private fun ready(layout: GattLayout) {
        val link = link ?: return
        val new = pairing
        val old = paired
        if (new != null) {
            // The name seen while scanning (the advertised name) decides the family, as in the official app.
            val (family, bps) = family(new.name, layout, ::log)
            pairing = null
            savePaired(Paired(new.id, new.name, family, bps))
            state.ledger.value = files.loadLedger(new.id)
            log("paired with ${new.name} (${family.label})")
        } else if (old != null && (layout == GattLayout.ESP32) != (old.family == RecorderFamily.ESP32)) {
            // Reconnects keep the paired name and family, unless the Bluetooth layout contradicts the command set.
            val (family, bps) = family(null, layout, ::log)
            savePaired(old.copy(family = family, bytesPerSec = bps))
        }
        attach(link)
    }

    private fun attach(transport: RecorderTransport) {
        val p = paired ?: return
        reconnectJob?.cancel()
        reconnectDelay = FIRST_RETRY
        val c = RecorderClient(p.family, p.bytesPerSec, transport, steady, ::log)
        c.password = options.password
        c.onLive = ::liveHint
        client = c
        state.phase.value = Phase.CONNECTED
        log("ready: ${p.family.label}")
        startWatching()
        offlineSince?.let { since ->
            // Back after recording: the recording has ended. The sync below downloads it.
            log("recorder back after ${(now() - since) / 60_000} min offline: recording finished")
            confirmSince = since
            setOffline(null)
        }
        if (options.autoSync || state.ledger.value.entries.isEmpty()) sync()
    }

    private fun setOffline(since: Long?) {
        offlineSince = since
        store["offlineSince"] = since?.toString()
        if (since != null) state.recordingNow.value = offlineRecording(since)
        else if (state.recordingNow.value.isOffline) state.recordingNow.value = null
    }

    private fun lost(error: Exception?) {
        val wasConnected = client != null
        client?.disconnected()
        client = null
        state.progress.value = null
        stopWatching()
        if (wasConnected && pairing == null && paired != null && isRecordingDisconnect(error)) {
            log("the recorder closed the connection: it does this when it starts recording")
            setOffline(now())
        }
        if (error is RecorderError.UnknownDevice) state.lastError.value = error.message
        if (pairing != null) {
            pairing = null
            if (state.lastError.value == null) {
                state.lastError.value = "Could not connect. Make sure the recorder is on and not connected to its own app."
            }
            state.phase.value = if (paired == null) Phase.NOT_PAIRED else Phase.SEARCHING
        }
        val p = paired ?: return
        state.phase.value = Phase.SEARCHING
        if (p.demo) return
        // Wait for it to come back in range. Longer each time, so a connection that keeps failing at once does not spin.
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(reconnectDelay)
            reconnectDelay = (reconnectDelay * 2).coerceAtMost(LAST_RETRY)
            reconnect()
        }
    }

    // MARK: Sync

    /** Lists the recorder and downloads anything new. Safe to call any time; it runs once at a time. */
    fun sync() {
        if (client == null) return reconnect()
        if (syncJob != null) {
            queuedSync = true
            return
        }
        syncJob = scope.launch {
            try {
                runSync()
            } finally {
                // Unless it was stopped, and another one may already be running.
                if (syncJob === coroutineContext.job) syncJob = null
            }
            if (queuedSync && syncJob == null) {
                queuedSync = false
                sync()
            }
        }
    }

    /** Stops a running sync. A download goes on where it stopped at the next one. */
    private suspend fun stopSync() {
        queuedSync = false
        val job = syncJob ?: return
        val c = client
        job.cancel()
        c?.cancel()
        // Handing a recording to the app is not cut short.
        job.join()
        // A job stopped before it began never cleared this itself.
        if (syncJob === job) syncJob = null
    }

    /** Looks for the recorder for a limited time and syncs, for a background worker. True when it reached the recorder. */
    suspend fun backgroundSync(connectWithin: Long, limit: Long): Boolean {
        val p = paired ?: return false
        if (p.demo || !options.autoSync || inBackground) return false
        inBackground = true
        try {
            return withTimeoutOrNull(limit) {
                ensureLink().refresh()
                withTimeoutOrNull(connectWithin) { while (client == null) delay(250) } ?: return@withTimeoutOrNull false
                if (syncJob == null) sync()
                while (syncJob != null) syncJob?.join()
                true
            } ?: false
        } finally {
            inBackground = false
            if (!open) withContext(NonCancellable) {
                stopSync()
                if (!wanted) letGo()
            }
        }
    }

    // MARK: Recording check

    /**
     * While connected and Callfolio is on screen, list the recorder every 4 s: keeps "On the recorder" current and, on a
     * recorder that stays connected while recording, spots the growing file.
     */
    private fun startWatching() {
        stopWatching()
        watchJob = scope.launch {
            var lastFullSync = steady()
            while (true) {
                delay(4_000)
                if (!open) continue
                probe()
                // With Callfolio open, a full sync every two minutes.
                if (options.autoSync && steady() - lastFullSync > 120_000) {
                    lastFullSync = steady()
                    sync()
                }
            }
        }
    }

    private fun stopWatching() {
        watchJob?.cancel()
        watchJob = null
        detector.reset()
        if (!state.recordingNow.value.isOffline) state.recordingNow.value = null
    }

    /** One quiet list, compared with the last one. */
    private suspend fun probe() {
        val c = client ?: return
        if (syncJob != null || probing) return
        probing = true
        try {
            val listed = c.list(quiet = true)
            if (c !== client) return
            observe(listed)
            if (syncJob == null) state.files.value = listed
            // A finished recording Callfolio has not seen (too short to catch growing, or recorded while away).
            if (options.autoSync && syncJob == null &&
                listed.any { state.ledger.value[it.key] == null && it.key != detector.live?.key }) sync()
        } catch (_: RecorderError) {
            // The next check is a few seconds away, and a sync reports what is wrong.
        } finally {
            probing = false
        }
    }

    /** Feeds a list to the recording detector and acts on what changed. */
    private fun observe(listed: List<RecorderFile>) {
        when (val e = detector.update(listed, now())) {
            is RecordingDetector.Event.Started -> {
                log("recording now: ${e.live.title}, since ${RecorderDates.format(e.live.startedAt, "HH:mm:ss")}")
                state.recordingNow.value = e.live
            }
            is RecordingDetector.Event.Ended -> {
                log("recording finished: ${e.live.title}")
                state.recordingNow.value = null
                if (options.autoSync) sync()
            }
            null -> state.recordingNow.value = detector.live
        }
    }

    /** Data on the live channel: a hint that something changed. Look at the list now rather than in a few seconds. */
    private fun liveHint() {
        val since = lastLiveHint?.let { steady() - it } ?: Long.MAX_VALUE
        if (since > 60_000) log("live channel active")
        if (since <= 2_000) return
        lastLiveHint = steady()
        scope.launch { probe() }
    }

    // MARK: One sync

    private suspend fun runSync() {
        val client = client ?: return
        val rid = paired?.id ?: return
        state.phase.value = Phase.SYNCING
        state.lastError.value = null
        client.password = options.password
        log("sync start")
        try {
            val imported = syncWith(client, rid)
            state.lastSync.value = now()
            store["lastSync"] = now().toString()
            log("sync done: $imported imported")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
        } finally {
            state.progress.value = null
            if (state.phase.value == Phase.SYNCING) state.phase.value = if (client.connected) Phase.CONNECTED else Phase.SEARCHING
        }
    }

    private suspend fun syncWith(client: RecorderClient, rid: String): Int {
        state.ledger.value = files.loadLedger(rid)
        val firstTime = state.ledger.value.entries.isEmpty()

        client.setClock(now())
        client.readInfo().let { if (it != RecorderClient.Info()) state.info.value = it }

        val listed = listFinished(client)
        log("recorder has ${state.files.value.size} recording(s)")

        if (firstTime && listed.isNotEmpty()) {
            // Already on the recorder before pairing: ask before importing (and paying for) all of them.
            state.ledger.update { it.see(listed, now(), RecorderLedger.State.SKIPPED) }
            setWaitingChoice(listed.size)
        } else {
            val before = state.ledger.value
            state.ledger.update { it.see(listed, now()) }
            val new = state.ledger.value.entries.size - before.entries.size
            if (new > 0) log("$new new")
        }
        saveLedger(rid)

        val queue = state.ledger.value.toDownload(listed)
        var imported = 0
        for ((n, f) in queue.withIndex()) {
            if (!client.connected) break
            state.progress.value = Progress(f.title, n + 1, queue.size, 0, f.size)
            try {
                if (fetch(f, client, rid)) imported++
            } catch (e: CancellationException) {
                throw e
            } catch (e: RecorderError.Disconnected) {
                fail(e)
                break
            } catch (e: Exception) {
                state.ledger.update { l -> l.update(f.key) { it.copy(failures = it.failures + 1, note = e.message) } }
                fail(e)
            }
            saveLedger(rid)
        }
        state.progress.value = null

        cleanUp(client, state.files.value, rid)
        return imported
    }

    /** Lists the recorder twice and leaves out what is still being written. */
    private suspend fun listFinished(client: RecorderClient): List<RecorderFile> {
        val first = client.list()
        observe(first)
        // A recording still being written changes size between two lists: leave it for next time.
        delay(2_500)
        val second = try {
            client.list()
        } catch (e: RecorderError) {
            if (!client.connected) throw e
            first
        }
        observe(second)
        val before = first.associateBy { it.key }
        val growing = second.filter { f -> before[f.key]?.let { it.size != f.size || it.durationSec != f.durationSec } ?: true }
        // Also skip the file the recording check saw growing: the recorder may write in blocks, so a
        // recording can look still for 2.5 s.
        val recording = growing.map { it.key }.toSet() + setOfNotNull(detector.live?.key)
        if (recording.isNotEmpty()) log("still recording: ${recording.size} file(s), skipped for now")
        state.files.value = second
        confirmSince?.let { since ->
            confirmSince = null
            val made = second.filter { (it.recordedAt ?: 0) >= since - 90_000 }
            log(
                if (made.isEmpty()) "no new recording since ${RecorderDates.format(since, "HH:mm:ss")}: the recorder was switched off or asleep, not recording"
                else "recorded while offline: " + made.joinToString { "${it.title} (${it.durationSec.toInt()} s)" }
            )
        }
        return second.filter { it.key !in recording }
    }

    /** Downloads one recording, makes it playable and hands it to the app. True when a call was added. */
    private suspend fun fetch(f: RecorderFile, client: RecorderClient, rid: String): Boolean {
        val raw = files.raw(rid, f.key)
        val started = steady()
        val size = client.download(f, raw) { got, total ->
            if (steady() - lastProgress > 250 || got == total) {
                lastProgress = steady()
                state.progress.update { it?.copy(bytes = got, total = total ?: it.total) }
            }
        }
        log("downloaded ${f.title}: $size B in ${"%.1f".format(Locale.ROOT, (steady() - started) / 1000.0)} s")

        val head = withContext(io) { raw.inputStream().use { it.readUpTo(RecorderAudio.HEAD) } }
        val format = RecorderAudio.sniff(head, client.family, client.bytesPerSec)
        log("audio format: ${format.label} (first bytes ${hex(head, 8)})")
        state.ledger.update { l -> l.update(f.key) { it.copy(format = format.name.lowercase(), downloadedAt = now(), size = size) } }

        val converted = files.converted(rid, f.key)
        val seconds = try {
            withContext(io) { RecorderAudio.convert(raw, format, converted) }.also {
                if (it <= 0.5) throw RecorderAudio.Failure.Decode("no audio in it")
            }
        } catch (e: RecorderAudio.Failure) {
            converted.delete()
            val unsupported = e is RecorderAudio.Failure.Unsupported
            if (unsupported || (state.ledger.value[f.key]?.failures ?: 0) >= 2) {
                state.ledger.update { l -> l.update(f.key) { it.copy(state = RecorderLedger.State.UNDECODABLE, note = e.message) } }
            }
            if (!unsupported) throw e
            state.lastError.value = e.message
            log(e.message.orEmpty())
            return false
        }
        if (f.durationSec > 10 && abs(seconds - f.durationSec) / f.durationSec > 0.1) {
            log("length check: ${seconds.toInt()} s of audio, the size suggests ${f.durationSec.toInt()} s")
        }

        // Making the file playable moves the audio without decoding it. Before anything may be deleted from the
        // recorder, the phone has to have really decoded it.
        val sure = decodes(converted)
        if (!sure) log("this phone could not decode ${f.title}: it stays on the recorder")

        // Once the app has it, the ledger has to say so, also when the sync is stopped right here.
        withContext(NonCancellable) {
            save(f, rid, format, converted, seconds, sure)
            raw.delete()
        }
        return true
    }

    private suspend fun save(f: RecorderFile, rid: String, format: RecorderAudio.Format, converted: File, seconds: Double, sure: Boolean) {
        val file = files.handOver(checkNotNull(format.extension))
        if (!converted.renameTo(file)) throw RecorderError.NotSaved()
        val recordedAt = f.recordedAt ?: (now() - (seconds * 1000).toLong())
        val saved = try {
            withContext(io) { host.addRecording(file, seconds, recordedAt, "Recorder ${f.title}") }
        } catch (e: Exception) {
            log("the app could not save it: ${e.message}")
            false
        }
        if (!saved) {
            file.delete()
            throw RecorderError.NotSaved()
        }
        val imported = { e: RecorderLedger.Entry ->
            e.copy(state = RecorderLedger.State.IMPORTED, decodedSeconds = if (sure) seconds else null, note = null)
        }
        val p = paired
        if (p?.id != rid) {
            // The recorder was forgotten in the meantime: the ledger on screen is no longer this one's.
            files.saveLedger(rid, files.loadLedger(rid).update(f.key, imported))
            return
        }
        state.ledger.update { it.update(f.key, imported) }
        saveLedger(rid)
        if (sure && !p.verified) {
            savePaired(p.copy(verified = true))
            log("recorder verified: list, download and decode all work")
        }
    }

    /** Deletes recordings Callfolio has saved once they are older than the keep period. */
    private suspend fun cleanUp(client: RecorderClient, listed: List<RecorderFile>, rid: String) {
        if (!options.cleanup || paired?.verified != true || !client.connected) return
        val keepDays = host.keepAudioDays
        val old = state.ledger.value.toDelete(listed, keepDays, now())
        if (old.isEmpty()) return
        log("deleting ${old.size} recording(s) older than $keepDays days that Callfolio already saved")
        for (f in old) {
            try {
                client.delete(f)
            } catch (e: RecorderError) {
                log("delete ${f.title}: ${e.message}")
                break
            }
            state.ledger.update { l -> l.update(f.key) { it.copy(state = RecorderLedger.State.DELETED, deletedAt = now()) } }
            saveLedger(rid)
            state.files.update { all -> all.filter { it.key != f.key } }
        }
    }

    private fun saveLedger(rid: String) = files.saveLedger(rid, state.ledger.value)

    private fun fail(e: Exception) {
        state.lastError.value = e.message
        log("error: ${e.message}")
    }

    // MARK: User choices

    /** Answer to "import the recordings already on the recorder?". */
    fun importExisting(all: Boolean) {
        val p = paired ?: return
        setWaitingChoice(0)
        if (!all) return
        state.ledger.update { l ->
            l.copy(entries = l.entries.mapValues { (_, e) ->
                if (e.state == RecorderLedger.State.SKIPPED) e.copy(state = RecorderLedger.State.NEW) else e
            })
        }
        saveLedger(p.id)
        sync()
    }

    /** Import one recording that was skipped or failed. */
    fun importOne(f: RecorderFile) {
        val p = paired ?: return
        state.ledger.update { l ->
            l.see(listOf(f), now()).update(f.key) { it.copy(state = RecorderLedger.State.NEW, failures = 0) }
        }
        saveLedger(p.id)
        sync()
    }

    // MARK: Demo (the emulator has no recorder nearby)

    /** Pairs with a fake recorder that serves the files from the demo folder. */
    fun pairDemo(family: RecorderFamily) {
        stopScan()
        val name = if (family == RecorderFamily.ESP32) "FOCASE demo" else "S100525 demo"
        val p = Paired("demo-${now()}", name, family, RecorderNames.bytesPerSec(null, family), demo = true)
        savePaired(p)
        state.ledger.value = RecorderLedger()
        connectDemo(p)
    }

    /**
     * Demo recorder only: starts or stops a pretend recording. Like the real S100525, the demo recorder drops
     * the connection while it records and comes back when it stops.
     */
    fun toggleDemoRecording() {
        val f = fake ?: return
        if (f.isRecording) {
            f.stopRecording()
            log("demo: recording stopped, the recorder is back")
            attach(f)
        } else {
            f.startRecording(f.files.firstOrNull { it.audio.isNotEmpty() }?.audio ?: ByteArray(0), now())
            log("demo: recording started, the recorder drops Bluetooth")
            lost(GattDisconnect(0x13))
        }
    }

    private fun connectDemo(p: Paired) {
        val f = fake ?: FakeRecorder.make(p.family, demoAudio(p.family), scope).also {
            it.pace = 2
            it.chunk = 240
            it.stallAfter = 20_000
            fake = it
            log("demo recorder with ${it.files.size} file(s)")
        }
        attach(f)
    }

    // MARK: Log

    fun log(line: String) {
        val s = "${RecorderDates.format(now(), "HH:mm:ss.SSS")} $line"
        state.log.update { (if (it.size >= 1_500) it.drop(500) else it) + s }
        try {
            files.log.appendText(s + "\n")
        } catch (_: IOException) {
            // No room for the log is no reason to stop a sync.
        }
    }

    private fun trimLog() {
        val f = files.log
        if (f.length() <= 2_000_000) return
        try {
            val tail = ByteArray(1_000_000)
            RandomAccessFile(f, "r").use {
                it.seek(f.length() - tail.size)
                it.readFully(tail)
            }
            f.writeBytes(tail)
        } catch (_: IOException) {
        }
    }

    fun clearLog() {
        state.log.value = emptyList()
        files.log.delete()
    }

    companion object {
        private const val FIRST_RETRY = 1_000L
        private const val LAST_RETRY = 60_000L
        private val json = Json { ignoreUnknownKeys = true }

        /** True when the recorder itself closed the connection, as it does when a recording starts. */
        fun isRecordingDisconnect(e: Exception?): Boolean = (e as? GattDisconnect)?.byRecorder == true

        private fun offlineRecording(since: Long) = RecordingDetector.Live("offline-$since", "Recording", since, since)

        private val RecordingDetector.Live?.isOffline get() = this != null && key.startsWith("offline-")

        /** The family and bytes per second: from the name, unless the Bluetooth layout contradicts it. */
        fun family(name: String?, layout: GattLayout, log: (String) -> Unit): Pair<RecorderFamily, Double> {
            val esp = layout == GattLayout.ESP32
            val fromLayout = when (layout) {
                GattLayout.ESP32 -> RecorderFamily.ESP32
                GattLayout.AA55_ZERO -> RecorderFamily.SZ2
                GattLayout.AA55 -> RecorderFamily.SZ
            }
            val m = RecorderNames.match(name)
            if (m != null) {
                if (esp == (m.family == RecorderFamily.ESP32)) return m.family to m.bytesPerSec
                log("name says ${m.family.label} but the Bluetooth layout says ${if (esp) "ESP32" else "55 AA"}; following the layout")
            } else {
                log("unknown name ${name ?: "?"}; using ${fromLayout.label} from the Bluetooth layout")
            }
            return fromLayout to RecorderNames.bytesPerSec(null, fromLayout)
        }
    }
}
