package app.callfolio.recorder

/** Which notify characteristic a frame came from. */
enum class RecorderChannel {
    /** Command replies (x1203a on 55 AA recorders; the single aa01 characteristic on esp32). */
    REPLY,
    /** Recording bytes (x1204a, 55 AA only). */
    DATA,
    /** x1201a: probably live audio. The official app ignores it. */
    LIVE,
}

/**
 * A connected recorder: Bluetooth on the phone, or a fake one in tests and the demo.
 * Everything in this package runs on one thread at a time, and [onReceive] is called on it.
 */
interface RecorderTransport {
    var onReceive: ((RecorderChannel, ByteArray) -> Unit)?
    suspend fun send(data: ByteArray)
}

/** A recorder seen while scanning. [id] is its Bluetooth address. */
data class ScannedRecorder(
    val id: String,
    val name: String,
    val rssi: Int,
    val family: RecorderFamily?,
    val lastSeen: Long,
)

/** Whether Callfolio can use Bluetooth right now. */
enum class Radio { UNKNOWN, ON, OFF, UNAUTHORIZED, UNSUPPORTED }

/** The phone's Bluetooth side as [RecorderCore] uses it: [BleLink], or a pretend one in tests. */
internal interface RecorderLink : RecorderTransport {
    val radio: Radio
    val isConnected: Boolean
    var onRadio: ((Radio) -> Unit)?
    var onScan: ((ScannedRecorder) -> Unit)?
    var onScanFailed: ((String) -> Unit)?
    var onReady: ((GattLayout) -> Unit)?
    var onDisconnect: ((Exception?) -> Unit)?
    var log: (String) -> Unit

    /** Looks for recorders. With [known], only for that one, which also works with the screen off. */
    fun startScan(known: RecorderSync.Paired? = null)
    fun stopScan()

    /** Connects to a known recorder as soon as it is in range, with no time limit. False: Android does not know it (any more). */
    fun connect(id: String): Boolean

    /** Connects to a recorder that was just seen. */
    fun connect(scanned: ScannedRecorder): Boolean
    fun disconnect()

    /** Looks again at the permissions and the Bluetooth switch. */
    fun refresh()
}

sealed class RecorderError(message: String) : Exception(message) {
    class Timeout(what: String) : RecorderError("The recorder did not answer ($what).")
    class NotFound(name: String) : RecorderError("The recorder says $name is not there.")
    class Busy : RecorderError("The recorder is busy. Callfolio will try again.")
    class WrongPassword : RecorderError("The recorder rejected the password. Set it under Call recorder › Password.")
    class Stalled(name: String) : RecorderError("The download of $name kept stalling. Callfolio will resume it next time.")
    class Disconnected : RecorderError("The recorder disconnected.")
    class Refused(what: String) : RecorderError("The recorder refused: $what.")
    class UnknownDevice : RecorderError("This device does not look like a FOCASE recorder. The Bluetooth log has its layout.")
    /** The app could not store the recording. It stays on the recorder and is tried again. */
    class NotSaved : RecorderError("Callfolio could not save the recording. It will try again.")
}
