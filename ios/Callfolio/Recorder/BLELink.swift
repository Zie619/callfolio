import Foundation
import CoreBluetooth

/// A recorder seen while scanning.
struct ScannedRecorder: Identifiable, Equatable {
    var id: UUID
    var name: String
    var rssi: Int
    var family: RecorderFamily?
    var lastSeen: Date
}

/// The phone's Bluetooth side: scans, connects, finds the recorder's characteristics and carries frames.
/// All callbacks run on the main queue.
@MainActor
final class BLELink: NSObject, RecorderTransport {
    enum Layout: Equatable {
        /// ats / sz / sz2. `zeroVariant`: the service UUID reads `00200a` at [2:8] (sz2 in the official app).
        case aa55(zeroVariant: Bool)
        case esp32
    }

    static let restoreId = "callfolio.recorder"

    var onReceive: ((RecorderChannel, Data) -> Void)?
    var onState: ((CBManagerState) -> Void)?
    var onScan: ((ScannedRecorder) -> Void)?
    var onReady: ((Layout, String) -> Void)?
    var onDisconnect: ((Error?) -> Void)?
    var log: (String) -> Void = { _ in }

    private var central: CBCentralManager!
    private(set) var peripheral: CBPeripheral?
    private var writeChar: CBCharacteristic?
    private var channels: [CBUUID: RecorderChannel] = [:]
    private var servicesLeft = 0
    private var notifyLeft = 0
    private var layout: Layout?
    private var withResponse = false
    private var writeWaiters: [CheckedContinuation<Void, Error>] = []
    private var readyWaiters: [CheckedContinuation<Void, Never>] = []
    private var wantScan = false
    private var advertisedNames: [UUID: String] = [:]

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main, options: [
            CBCentralManagerOptionRestoreIdentifierKey: Self.restoreId,
            CBCentralManagerOptionShowPowerAlertKey: true,
        ])
    }

    var state: CBManagerState { central.state }
    var isConnected: Bool { peripheral?.state == .connected && writeChar != nil }

    func name(of p: CBPeripheral) -> String { advertisedNames[p.identifier] ?? p.name ?? "Recorder" }

    // MARK: Scan and connect

    func startScan() {
        wantScan = true
        guard central.state == .poweredOn else { return }
        // No service filter: the official app matches names, and the full UUIDs are unknown.
        central.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    }

    func stopScan() {
        wantScan = false
        if central.state == .poweredOn { central.stopScan() }
    }

    /// Connects to a known recorder. The request never times out: iOS connects when the recorder is in range,
    /// even with Callfolio in the background.
    @discardableResult
    func connect(id: UUID) -> Bool {
        guard central.state == .poweredOn else { return false }
        if let p = peripheral, p.identifier == id {
            if p.state == .connecting { return true }
            if p.state == .connected {
                // Restored by iOS after a relaunch: find the characteristics again.
                if writeChar == nil { p.delegate = self; p.discoverServices(nil) }
                return true
            }
        }
        guard let p = central.retrievePeripherals(withIdentifiers: [id]).first else { return false }
        connect(p)
        return true
    }

    func connect(_ p: CBPeripheral) {
        reset()
        peripheral = p
        p.delegate = self
        log("connecting to \(name(of: p))")
        central.connect(p, options: nil)
    }

    func connect(scanned: ScannedRecorder) -> Bool {
        guard let p = central.retrievePeripherals(withIdentifiers: [scanned.id]).first else { return false }
        advertisedNames[p.identifier] = scanned.name
        connect(p)
        return true
    }

    func disconnect() {
        if let p = peripheral { central.cancelPeripheralConnection(p) }
        peripheral = nil
        reset()
    }

    private func reset() {
        writeChar = nil
        channels = [:]
        layout = nil
        failWaiters(RecorderError.disconnected)
    }

    private func failWaiters(_ error: Error) {
        let w = writeWaiters
        writeWaiters = []
        w.forEach { $0.resume(throwing: error) }
        let r = readyWaiters
        readyWaiters = []
        r.forEach { $0.resume() }
    }

    // MARK: Send

    func send(_ data: Data) async throws {
        guard let p = peripheral, p.state == .connected, let ch = writeChar else { throw RecorderError.disconnected }
        let type: CBCharacteristicWriteType = withResponse ? .withResponse : .withoutResponse
        // The official app splits writes over 100 bytes into 100-byte packets, 6 ms apart.
        let size = max(20, min(100, p.maximumWriteValueLength(for: type)))
        var i = 0
        while i < data.count {
            let part = data.subdata(in: i..<min(i + size, data.count))
            if withResponse {
                try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
                    writeWaiters.append(c)
                    p.writeValue(part, for: ch, type: .withResponse)
                }
            } else {
                var waited = 0
                while !p.canSendWriteWithoutResponse && waited < 20 {
                    await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
                        readyWaiters.append(c)
                        Task { @MainActor [weak self] in
                            try? await Task.sleep(nanoseconds: 50_000_000)
                            if let self, let idx = self.readyWaiters.firstIndex(where: { _ in true }) {
                                self.readyWaiters.remove(at: idx).resume()
                            }
                        }
                    }
                    waited += 1
                }
                guard p.state == .connected else { throw RecorderError.disconnected }
                p.writeValue(part, for: ch, type: .withoutResponse)
            }
            i += size
            if i < data.count { try await Task.sleep(nanoseconds: 6_000_000) }
        }
    }

    // MARK: UUID matching, as the official app does it

    /// The 128-bit form of any UUID, lowercased (16- and 32-bit UUIDs expand on the Bluetooth base UUID).
    nonisolated static func full(_ u: CBUUID) -> String {
        let d = [UInt8](u.data)
        switch d.count {
        case 2: return String(format: "0000%02x%02x-0000-1000-8000-00805f9b34fb", d[0], d[1])
        case 4: return String(format: "%02x%02x%02x%02x-0000-1000-8000-00805f9b34fb", d[0], d[1], d[2], d[3])
        default: return u.uuidString.lowercased()
        }
    }

    nonisolated static func slice(_ s: String, _ a: Int, _ b: Int) -> String {
        let chars = Array(s)
        guard chars.count >= b else { return "" }
        return String(chars[a..<b])
    }

    private func setUp(_ p: CBPeripheral) {
        var esp: (svc: CBService, ch: CBCharacteristic)?
        var write: CBCharacteristic?
        var notify: [(CBCharacteristic, RecorderChannel)] = []
        var zeroVariant = false
        for svc in p.services ?? [] {
            let s = Self.full(svc.uuid)
            log("service \(s)")
            for ch in svc.characteristics ?? [] {
                log("  char \(Self.full(ch.uuid)) \(describe(ch.properties))")
            }
            if Self.slice(s, 4, 8) == "ff01", let ch = svc.characteristics?.first(where: { Self.slice(Self.full($0.uuid), 4, 8) == "aa01" }) {
                esp = (svc, ch)
            }
            for ch in svc.characteristics ?? [] {
                switch Self.slice(Self.full(ch.uuid), 4, 8) {
                case "202a":
                    write = ch
                    zeroVariant = Self.slice(s, 2, 4) == "00"
                case "203a": notify.append((ch, .reply))
                case "204a": notify.append((ch, .data))
                case "201a": notify.append((ch, .live))
                default: break
                }
            }
        }
        if let write, notify.contains(where: { $0.1 == .reply }) {
            layout = .aa55(zeroVariant: zeroVariant)
            writeChar = write
            withResponse = !write.properties.contains(.writeWithoutResponse)
        } else if let esp {
            layout = .esp32
            writeChar = esp.ch
            notify = [(esp.ch, .reply)]
            withResponse = esp.ch.properties.contains(.write)
        } else {
            log("no recorder characteristics found; this layout is new to Callfolio")
            onDisconnect?(RecorderError.refused("this device does not look like a FOCASE recorder. The Bluetooth log has its layout."))
            disconnect()
            return
        }
        channels = Dictionary(notify.map { ($0.0.uuid, $0.1) }, uniquingKeysWith: { a, _ in a })
        notifyLeft = notify.count
        log("layout \(layout!), write \(withResponse ? "with" : "without") response, max \(p.maximumWriteValueLength(for: withResponse ? .withResponse : .withoutResponse)) B")
        for (ch, _) in notify { p.setNotifyValue(true, for: ch) }
    }

    private func describe(_ p: CBCharacteristicProperties) -> String {
        var s: [String] = []
        if p.contains(.read) { s.append("read") }
        if p.contains(.write) { s.append("write") }
        if p.contains(.writeWithoutResponse) { s.append("writeNoResp") }
        if p.contains(.notify) { s.append("notify") }
        if p.contains(.indicate) { s.append("indicate") }
        return s.joined(separator: ",")
    }
}

// MARK: - Central delegate

extension BLELink: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            log("bluetooth \(central.state.rawValue)")
            if central.state == .poweredOn, wantScan { startScan() }
            onState?(central.state)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        let restored = (dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral])?.first
        MainActor.assumeIsolated {
            guard let p = restored else { return }
            log("restored \(p.name ?? "recorder"), state \(p.state.rawValue)")
            peripheral = p
            p.delegate = self
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                                    advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let local = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        MainActor.assumeIsolated {
            guard let name = local ?? peripheral.name, !name.isEmpty else { return }
            advertisedNames[peripheral.identifier] = name
            onScan?(ScannedRecorder(id: peripheral.identifier, name: name, rssi: RSSI.intValue,
                                    family: RecorderNames.match(name)?.family, lastSeen: .now))
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        MainActor.assumeIsolated {
            log("connected to \(name(of: peripheral))")
            peripheral.delegate = self
            peripheral.discoverServices(nil)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        MainActor.assumeIsolated {
            log("connect failed: \(error?.localizedDescription ?? "unknown")")
            reset()
            onDisconnect?(error)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        MainActor.assumeIsolated {
            log("disconnected\(error.map { ": \($0.localizedDescription)" } ?? "")")
            reset()
            onDisconnect?(error)
        }
    }
}

// MARK: - Peripheral delegate

extension BLELink: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        MainActor.assumeIsolated {
            let services = peripheral.services ?? []
            servicesLeft = services.count
            if services.isEmpty { setUp(peripheral) }
            for s in services { peripheral.discoverCharacteristics(nil, for: s) }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        MainActor.assumeIsolated {
            servicesLeft -= 1
            if servicesLeft == 0 { setUp(peripheral) }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            if let error { log("notify \(Self.full(characteristic.uuid)) failed: \(error.localizedDescription)") }
            notifyLeft -= 1
            if notifyLeft == 0, let layout {
                onReady?(layout, name(of: peripheral))
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let value = characteristic.value
        let uuid = characteristic.uuid
        MainActor.assumeIsolated {
            guard let value, let channel = channels[uuid] else { return }
            onReceive?(channel, value)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            guard !writeWaiters.isEmpty else { return }
            let w = writeWaiters.removeFirst()
            if let error { w.resume(throwing: error) } else { w.resume() }
        }
    }

    nonisolated func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        MainActor.assumeIsolated {
            let r = readyWaiters
            readyWaiters = []
            r.forEach { $0.resume() }
        }
    }
}
