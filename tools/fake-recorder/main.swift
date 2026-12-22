// A stand-in FOCASE recorder over real Bluetooth, run on the Mac, so Callfolio on the iPhone can be tested before
// the device arrives. Advertises as "S100525 Callfolio" (sz2 family, 55 AA protocol) and serves .opus40 files.
// It reuses Callfolio's FakeRecorder for the protocol and adds BLE: one ordered queue across both notify
// characteristics, with flow control.
//
//   tools/fake-recorder.sh [folder with .opus40 files]   (default: CallfolioTests/Fixtures)
import Foundation
import CoreBluetooth

// UUIDs shaped like the vendor's: chars [2:8] = "11200a" for the service, [4:8] = 202a/203a/204a.
let serviceUUID = CBUUID(string: "A011200A-1D2B-4C3E-8F40-5A6B7C8D9E0F")
let writeUUID = CBUUID(string: "A011202A-1D2B-4C3E-8F40-5A6B7C8D9E0F")
let replyUUID = CBUUID(string: "A011203A-1D2B-4C3E-8F40-5A6B7C8D9E0F")
let dataUUID = CBUUID(string: "A011204A-1D2B-4C3E-8F40-5A6B7C8D9E0F")
let name = "S100525 Callfolio"

func stamp() -> String { RecorderDates.format(.now, "HH:mm:ss.SSS") }

@MainActor
final class Peripheral: NSObject, CBPeripheralManagerDelegate {
    var manager: CBPeripheralManager!
    let fake: FakeRecorder
    let write = CBMutableCharacteristic(type: writeUUID, properties: [.writeWithoutResponse, .write], value: nil, permissions: [.writeable])
    let reply = CBMutableCharacteristic(type: replyUUID, properties: [.notify], value: nil, permissions: [.readable])
    let data = CBMutableCharacteristic(type: dataUUID, properties: [.notify], value: nil, permissions: [.readable])
    var queue: [(CBMutableCharacteristic, Data)] = []
    var central: CBCentral?
    var sentBytes = 0

    init(fake: FakeRecorder) {
        self.fake = fake
        super.init()
        fake.onReceive = { [weak self] channel, d in
            guard let self else { return }
            self.queue.append((channel == .data ? self.data : self.reply, d))
            self.pump()
        }
        manager = CBPeripheralManager(delegate: self, queue: .main)
    }

    func pump() {
        while let (ch, d) = queue.first {
            // Split to what the central accepts per notification.
            let maxLen = central?.maximumUpdateValueLength ?? 20
            if d.count > maxLen {
                queue[0] = (ch, d.subdata(in: maxLen..<d.count))
                if !manager.updateValue(d.subdata(in: 0..<maxLen), for: ch, onSubscribedCentrals: nil) {
                    queue[0] = (ch, d)   // not sent: put it back whole
                    return
                }
                if ch === data { sentBytes += maxLen }
                continue
            }
            if !manager.updateValue(d, for: ch, onSubscribedCentrals: nil) { return }   // wait for "ready"
            queue.removeFirst()
            if ch === data { sentBytes += d.count } else { print("\(stamp()) ← \(hex(d))") }
        }
    }

    nonisolated func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        MainActor.assumeIsolated {
            print("Bluetooth state: \(peripheral.state.rawValue) (5 = on, 3 = not allowed)")
            guard peripheral.state == .poweredOn else {
                if peripheral.state == .unauthorized { print("Allow Bluetooth for your terminal app in System Settings › Privacy & Security › Bluetooth.") }
                return
            }
            let service = CBMutableService(type: serviceUUID, primary: true)
            service.characteristics = [write, reply, data]
            peripheral.add(service)
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        MainActor.assumeIsolated {
            if let error { print("add service failed: \(error)"); return }
            peripheral.startAdvertising([CBAdvertisementDataLocalNameKey: name, CBAdvertisementDataServiceUUIDsKey: [serviceUUID]])
        }
    }

    nonisolated func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        MainActor.assumeIsolated {
            if let error { print("advertising failed: \(error)") } else { print("Advertising as \"\(name)\". In Callfolio: Settings › Call recorder › Find recorder.") }
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        MainActor.assumeIsolated {
            self.central = central
            print("\(stamp()) phone subscribed to \(characteristic.uuid.uuidString.prefix(8)) (max \(central.maximumUpdateValueLength) B per notification)")
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        MainActor.assumeIsolated { print("\(stamp()) phone unsubscribed (disconnected?)"); queue.removeAll() }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        MainActor.assumeIsolated {
            for r in requests {
                guard let v = r.value else { continue }
                print("\(stamp()) → \(hex(v))")
                Task { try? await fake.send(v) }
            }
            if let first = requests.first { peripheral.respond(to: first, withResult: .success) }
        }
    }

    nonisolated func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        MainActor.assumeIsolated { pump() }
    }
}

setvbuf(stdout, nil, _IOLBF, 0)
let folder = URL(fileURLWithPath: CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "fixtures")
let files = ((try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? [])
    .filter { $0.pathExtension == "opus40" }.sorted { $0.lastPathComponent < $1.lastPathComponent }
let recordings = files.enumerated().map { i, u in (Date().addingTimeInterval(-Double(files.count - i) * 3_600), try! Data(contentsOf: u)) }
print("Serving \(recordings.count) recording(s) from \(folder.path)")
let fake = MainActor.assumeIsolated { () -> FakeRecorder in
    let f = FakeRecorder.make(family: .sz2, recordings: recordings)
    f.stallAfter = 20_000      // goes silent once per file at 20 KB, to test resume over real Bluetooth
    f.chunk = 160
    f.pace = 0.004
    return f
}
let peripheral = MainActor.assumeIsolated { Peripheral(fake: fake) }
Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { _ in
    MainActor.assumeIsolated {
        if peripheral.sentBytes > 0 { print("\(stamp()) sent \(peripheral.sentBytes) B of audio so far") }
    }
}
RunLoop.main.run()
