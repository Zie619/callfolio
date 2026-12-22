package app.callfolio.recorder

import android.bluetooth.BluetoothGattCharacteristic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

// The parts of Bluetooth that need no phone, so they can be tested.

/** Which of the two command sets the recorder's characteristics belong to. */
internal enum class GattLayout {
    /** ats / sz. */
    AA55,
    /** sz2 in the official app: the service UUID reads `00200a` at [2:8]. */
    AA55_ZERO,
    ESP32,
}

/** A characteristic as found on the device. [ref] is Android's own object. */
internal class GattChar<T>(val service: UUID, val uuid: UUID, val properties: Int, val ref: T) {
    fun has(property: Int) = properties and property != 0

    fun describe(): String = listOf(
        "read" to BluetoothGattCharacteristic.PROPERTY_READ,
        "write" to BluetoothGattCharacteristic.PROPERTY_WRITE,
        "writeNoResp" to BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
        "notify" to BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        "indicate" to BluetoothGattCharacteristic.PROPERTY_INDICATE,
    ).filter { has(it.second) }.joinToString(",") { it.first }
}

/** The recorder's channels, found by matching UUIDs the way the official app does. */
internal class GattChannels<T>(
    val layout: GattLayout,
    val write: GattChar<T>,
    val withResponse: Boolean,
    val notify: Map<GattChar<T>, RecorderChannel>,
) {
    companion object {
        /** Null: this is not a recorder Callfolio knows. */
        fun <T> find(all: List<GattChar<T>>): GattChannels<T>? {
            fun UUID.slice(from: Int, to: Int) = toString().substring(from, to)
            val notify = LinkedHashMap<GattChar<T>, RecorderChannel>()
            for (c in all) when (c.uuid.slice(4, 8)) {
                "203a" -> notify[c] = RecorderChannel.REPLY
                "204a" -> notify[c] = RecorderChannel.DATA
                "201a" -> notify[c] = RecorderChannel.LIVE
            }
            val write = all.lastOrNull { it.uuid.slice(4, 8) == "202a" }
            if (write != null && RecorderChannel.REPLY in notify.values) {
                val layout = if (write.service.slice(2, 4) == "00") GattLayout.AA55_ZERO else GattLayout.AA55
                return GattChannels(layout, write, !write.has(BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE), notify)
            }
            val esp = all.lastOrNull { it.service.slice(4, 8) == "ff01" && it.uuid.slice(4, 8) == "aa01" } ?: return null
            return GattChannels(GattLayout.ESP32, esp, esp.has(BluetoothGattCharacteristic.PROPERTY_WRITE), mapOf(esp to RecorderChannel.REPLY))
        }
    }
}

/** Why Android says a connection ended. [status] is the Bluetooth reason code. */
class GattDisconnect(val status: Int) : Exception("Bluetooth reason $status") {
    /**
     * The recorder itself ended the connection, as it does when a recording starts, rather than the link timing out
     * (8: out of range or asleep) or Callfolio disconnecting (22).
     */
    val byRecorder: Boolean get() = status in BY_THE_OTHER_SIDE

    private companion object {
        /** 0x13 the other side disconnected, 0x14 it is low on resources, 0x15 it is powering off. */
        val BY_THE_OTHER_SIDE = 0x13..0x15
    }
}

/**
 * Android runs one GATT operation per connection at a time and drops any other without a word, so each operation
 * here waits for the callback of the one before. One queue per connection.
 */
internal class GattQueue {
    enum class Op { MTU, SERVICES, NOTIFY, WRITE }

    private class Pending(val op: Op) {
        val status = CompletableDeferred<Int?>()
    }

    private val turn = Mutex()
    private var pending: Pending? = null
    private var closed = false

    /** The status from the callback. Null: no answer in time, or the connection is gone. */
    suspend fun run(op: Op, timeout: Long, start: () -> Boolean): Int? = turn.withLock {
        val p = Pending(op)
        pending = p
        try {
            // "Busy" can be the phone's own Bluetooth traffic: try again shortly.
            var tries = 0
            while (!closed && !start()) {
                if (++tries >= 20) return null
                delay(25)
            }
            if (closed) null else withTimeoutOrNull(timeout) { p.status.await() }
        } finally {
            pending = null
        }
    }

    fun done(op: Op, status: Int) {
        pending?.let { if (it.op == op) it.status.complete(status) }
    }

    /** The connection is gone: nothing more will answer. */
    fun close() {
        closed = true
        pending?.status?.complete(null)
    }
}
