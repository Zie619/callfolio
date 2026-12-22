package app.callfolio.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** What Android asks the user for before Callfolio may look for a recorder. */
object RecorderPermissions {
    /** Android 12 has its own Bluetooth permissions; before that, scanning counts as location. */
    val needed: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun granted(context: Context): Boolean = needed.all { has(context, it) }

    /** Connecting to a recorder that is already paired needs no permission before Android 12. */
    internal fun mayConnect(context: Context) =
        Build.VERSION.SDK_INT < 31 || has(context, Manifest.permission.BLUETOOTH_CONNECT)

    private fun has(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

/**
 * The phone's Bluetooth side: scans, connects, finds the recorder's characteristics and carries frames.
 * Everything runs on [handler]'s thread, which is also the one [scope] uses.
 */
@SuppressLint("MissingPermission")   // Checked in `radio` and `startScan`; `allowed` catches one taken away in between.
internal class BleLink(
    private val context: Context,
    private val handler: Handler,
    private val scope: CoroutineScope,
) : RecorderLink {
    override var onReceive: ((RecorderChannel, ByteArray) -> Unit)? = null
    override var onRadio: ((Radio) -> Unit)? = null
    override var onScan: ((ScannedRecorder) -> Unit)? = null
    override var onScanFailed: ((String) -> Unit)? = null
    override var onReady: ((GattLayout) -> Unit)? = null
    override var onDisconnect: ((Exception?) -> Unit)? = null
    override var log: (String) -> Unit = {}

    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
        .takeIf { context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) }
    private var session: Session? = null
    private var retry: Job? = null

    /** Set while a scan is wanted, so it starts again when Bluetooth is switched back on. */
    private var wantedScan: Pair<RecorderSync.Paired?, ScanCallback>? = null

    init {
        val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                radioChanged(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR))
            }
        }
        // "Exported" because the message comes from Android's Bluetooth app, not from the system itself.
        // No other app can send it.
        ContextCompat.registerReceiver(context, changes, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, handler,
            ContextCompat.RECEIVER_EXPORTED)
    }

    override val radio: Radio
        get() = when {
            adapter == null -> Radio.UNSUPPORTED
            !RecorderPermissions.mayConnect(context) -> Radio.UNAUTHORIZED
            adapter.isEnabled -> Radio.ON
            else -> Radio.OFF
        }

    override val isConnected: Boolean get() = session?.channels != null

    override fun refresh() {
        onRadio?.invoke(radio)
    }

    private fun radioChanged(state: Int) {
        if (state != BluetoothAdapter.STATE_ON && state != BluetoothAdapter.STATE_OFF) return
        log("bluetooth ${if (state == BluetoothAdapter.STATE_ON) "on" else "off"}")
        if (state == BluetoothAdapter.STATE_OFF && session != null) {
            // Android does not always report the lost connection.
            disconnect()
            onDisconnect?.invoke(null)
        }
        // A scan for the paired recorder is started again by whoever wants it back.
        if (state == BluetoothAdapter.STATE_ON && wantedScan?.first == null && wantedScan != null) startScan(null)
        refresh()
    }

    /** Null when Android refuses, because a permission was taken away or Bluetooth just went off. */
    private fun <T> allowed(what: String, block: () -> T): T? = try {
        block()
    } catch (e: SecurityException) {
        log("$what: not allowed (${e.message})")
        null
    } catch (e: IllegalStateException) {
        log("$what: ${e.message}")
        null
    }

    // MARK: Scan

    override fun startScan(known: RecorderSync.Paired?) {
        stopScan()
        if (!RecorderPermissions.granted(context)) {
            onRadio?.invoke(Radio.UNAUTHORIZED)
            return
        }
        val callback = scanCallback()
        wantedScan = known to callback
        if (radio != Radio.ON) {
            refresh()
            return
        }
        // No filter when pairing: the official app matches names, and the full UUIDs are unknown.
        val filters = known?.let {
            listOf(ScanFilter.Builder().setDeviceAddress(it.id).build(), ScanFilter.Builder().setDeviceName(it.name).build())
        }
        val mode = if (known == null) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED
        allowed("scan") {
            adapter?.bluetoothLeScanner?.startScan(filters, ScanSettings.Builder().setScanMode(mode).build(), callback)
        }
    }

    override fun stopScan() {
        val callback = wantedScan?.second ?: return
        wantedScan = null
        if (radio == Radio.ON) allowed("stop scan") { adapter?.bluetoothLeScanner?.stopScan(callback) }
    }

    /** Scan results come on the main thread; they move to the recorder's own. */
    private fun scanCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post {
                if (wantedScan?.second !== this) return@post
                val name = result.scanRecord?.deviceName ?: allowed("name") { result.device.name }
                if (name.isNullOrEmpty()) return@post
                onScan?.invoke(ScannedRecorder(result.device.address, name, result.rssi, RecorderNames.match(name)?.family,
                    System.currentTimeMillis()))
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                log("scan failed: $errorCode")
                if (wantedScan?.second !== this) return@post
                wantedScan = null
                onScanFailed?.invoke(
                    if (errorCode == SCAN_FAILED_SCANNING_TOO_FREQUENTLY) "Android limits how often an app may look for devices. Wait half a minute and try again."
                    else "Android could not look for Bluetooth devices. Turn Bluetooth off and on, then try again."
                )
            }
        }
    }

    // MARK: Connect

    override fun connect(id: String): Boolean {
        if (session?.device?.address == id) return true
        val device = allowed("connect") { adapter?.getRemoteDevice(id) } ?: return false
        // Android remembers a recorder only while Bluetooth stays on. One it does not know, it might look for under
        // the wrong kind of address and never find.
        if (allowed("connect") { device.type } == BluetoothDevice.DEVICE_TYPE_UNKNOWN) return false
        return open(device, device.address, whenInRange = true, retries = 0)
    }

    override fun connect(scanned: ScannedRecorder): Boolean {
        val device = allowed("connect") { adapter?.getRemoteDevice(scanned.id) } ?: return false
        return open(device, scanned.name, whenInRange = false, retries = 2)
    }

    private fun open(device: BluetoothDevice, name: String, whenInRange: Boolean, retries: Int): Boolean {
        disconnect()
        if (radio != Radio.ON) return false
        log(if (whenInRange) "waiting for the recorder to come in range" else "connecting to $name")
        val s = Session(device, name, whenInRange, retries)
        session = s
        // The variant with a handler, so that callbacks arrive on the recorder's own thread, in order.
        @Suppress("DEPRECATION")
        s.gatt = allowed("connect") {
            device.connectGatt(context, whenInRange, s, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
        }
        if (s.gatt == null) session = null
        return s.gatt != null
    }

    override fun disconnect() {
        retry?.cancel()
        retry = null
        session?.end()
        session = null
    }

    // MARK: Send

    override suspend fun send(data: ByteArray) {
        val s = session?.takeIf { it.channels != null } ?: throw RecorderError.Disconnected()
        // The official app splits writes over 100 bytes into 100-byte packets, 6 ms apart.
        val size = (s.mtu - 3).coerceIn(20, 100)
        for (from in data.indices step size) {
            if (from > 0) delay(6)
            s.write(data.copyOfRange(from, minOf(from + size, data.size)))
        }
    }

    // MARK: One connection

    /** One connection attempt and what comes of it. A late callback from an earlier one is ignored. */
    private inner class Session(
        val device: BluetoothDevice,
        val name: String,
        val whenInRange: Boolean,
        val retries: Int,
    ) : BluetoothGattCallback() {
        var gatt: BluetoothGatt? = null
        var mtu = 23

        /** Set once the recorder is ready for commands. */
        var channels: GattChannels<BluetoothGattCharacteristic>? = null
        private var receiving: Map<UUID, RecorderChannel> = emptyMap()
        private val queue = GattQueue()
        private var setUp: Job? = null
        private val openedAt = SystemClock.elapsedRealtime()

        /** Android has room for only a few of these at once: always closed, also when it never connected. */
        fun end() {
            queue.close()
            setUp?.cancel()
            gatt?.let { g ->
                allowed("disconnect") { g.disconnect() }
                allowed("close") { g.close() }
            }
            gatt = null
            channels = null
        }

        private fun lost(error: Exception?) {
            if (session !== this) return
            session = null
            end()
            onDisconnect?.invoke(error)
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (session !== this) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                log("connected")
                setUp = scope.launch { setUp(gatt) }
                return
            }
            if (newState != BluetoothProfile.STATE_DISCONNECTED && status == BluetoothGatt.GATT_SUCCESS) return
            log(if (setUp != null) "disconnected: reason $status" else "connect failed: reason $status")
            // Android's first attempt often fails at once for no lasting reason. A slow failure means it is not there.
            if (setUp == null && retries > 0 && SystemClock.elapsedRealtime() - openedAt < 5_000) {
                session = null
                end()
                retry = scope.launch {
                    delay(600)
                    retry = null   // so that open() does not cancel this very coroutine
                    if (!open(device, name, whenInRange, retries - 1)) onDisconnect?.invoke(null)
                }
                return
            }
            lost(GattDisconnect(status))
        }

        private suspend fun setUp(gatt: BluetoothGatt) {
            queue.run(GattQueue.Op.MTU, 5_000) { allowed("mtu") { gatt.requestMtu(512) } ?: false }
            if (queue.run(GattQueue.Op.SERVICES, 20_000) { allowed("services") { gatt.discoverServices() } ?: false } != BluetoothGatt.GATT_SUCCESS) {
                return lost(RecorderError.Timeout("services"))
            }
            val all = gatt.services.flatMap { s ->
                log("service ${s.uuid}")
                s.characteristics.map { c -> GattChar(s.uuid, c.uuid, c.properties, c).also { log("  char ${c.uuid} ${it.describe()}") } }
            }
            val found = GattChannels.find(all)
            if (found == null) {
                log("no recorder characteristics found; this layout is new to Callfolio")
                return lost(RecorderError.UnknownDevice())
            }
            log("layout ${found.layout}, write ${if (found.withResponse) "with" else "without"} response, mtu $mtu")
            receiving = found.notify.entries.associate { it.key.uuid to it.value }
            for (c in found.notify.keys) {
                if (!listen(gatt, c)) log("notify ${c.uuid} failed")
            }
            if (session !== this) return
            channels = found
            onReady?.invoke(found.layout)
        }

        /** Asks for a characteristic's notifications: from Android, and from the recorder through its CCCD descriptor. */
        private suspend fun listen(gatt: BluetoothGatt, c: GattChar<BluetoothGattCharacteristic>): Boolean {
            if (allowed("notify") { gatt.setCharacteristicNotification(c.ref, true) } != true) return false
            val cccd = c.ref.getDescriptor(CCCD) ?: return false
            val on = if (c.has(BluetoothGattCharacteristic.PROPERTY_NOTIFY)) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            return queue.run(GattQueue.Op.NOTIFY, 5_000) {
                allowed("notify") {
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(cccd, on) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = on
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                } ?: false
            } == BluetoothGatt.GATT_SUCCESS
        }

        /** Also without response, Android calls back when it has room for the next packet. */
        suspend fun write(part: ByteArray) {
            val gatt = gatt
            val ch = channels
            if (gatt == null || ch == null) throw RecorderError.Disconnected()
            val type = if (ch.withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            val status = queue.run(GattQueue.Op.WRITE, 5_000) {
                allowed("write") {
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeCharacteristic(ch.write.ref, part, type) == BluetoothStatusCodes.SUCCESS
                    } else {
                        ch.write.ref.writeType = type
                        @Suppress("DEPRECATION")
                        ch.write.ref.value = part
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(ch.write.ref)
                    }
                } ?: false
            }
            if (status == null) {
                // Android takes no further operation on a connection that never answered this one.
                log("write: no answer from Bluetooth")
                lost(null)
                throw RecorderError.Disconnected()
            }
            if (status != BluetoothGatt.GATT_SUCCESS) throw RecorderError.Refused("a Bluetooth write failed, reason $status")
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
            queue.done(GattQueue.Op.MTU, status)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = queue.done(GattQueue.Op.SERVICES, status)

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            queue.done(GattQueue.Op.NOTIFY, status)

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            queue.done(GattQueue.Op.WRITE, status)

        /** Android 13 and later. */
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            received(characteristic, value)

        /** Before Android 13: the value is in a shared object that the next notification overwrites, so it is copied. */
        @Deprecated("Android 13 calls the variant with the value.")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            characteristic.value?.let { received(characteristic, it.copyOf()) }
        }

        private fun received(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (session !== this) return
            receiving[characteristic.uuid]?.let { onReceive?.invoke(it, value) }
        }
    }

    private companion object {
        /** The standard descriptor that switches a characteristic's notifications on. */
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
