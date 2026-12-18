import Foundation
import CoreBluetooth

protocol BleCarControllerListener: AnyObject {
    func onTransportChanged(connected: Bool, mode: String, label: String)
    func onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Bool, batPct: Int, batV: Float, camLedOn: Bool?)
    func onWifiStatus(json: String)
    func onOledStatus(json: String)
    func onOledUploadProgress(pct: Int, msg: String)
    func onOledPreviewData(slotName: String, fps: Int, frameCount: Int, base64Frames: String)
    func onToast(message: String)
}

final class BleCarController: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {

    enum Transport {
        case none
        case ble
        case wifi
    }

    static let targetName = "RC-1-CAR"
    static let serviceUUID = CBUUID(string: "4fafc201-1fb5-459e-8fcc-c5c9c331914b")
    static let cmdCharUUID = CBUUID(string: "beb5483e-36e1-4688-b7f5-ea07361b26a8")
    static let telCharUUID = CBUUID(string: "beb5483e-36e1-4688-b7f5-ea07361b26a9")
    static let cfgCharUUID = CBUUID(string: "beb5483e-36e1-4688-b7f5-ea07361b26aa")
    static let oledCmdCharUUID = CBUUID(string: "beb5483e-36e1-4688-b7f5-ea07361b26ab")
    static let oledDataCharUUID = CBUUID(string: "beb5483e-36e1-4688-b7f5-ea07361b26ac")
    static let wifiCarBase = "http://192.168.4.1"
    static let scanTimeoutSec: TimeInterval = 6.5

    private weak var listener: BleCarControllerListener?
    private lazy var centralManager: CBCentralManager = {
        CBCentralManager(delegate: self, queue: bleQueue)
    }()

    private let bleQueue = DispatchQueue(label: "com.bibek.rccarcockpit.ble")
    private let httpQueue = DispatchQueue(label: "com.bibek.rccarcockpit.httpcar", attributes: .concurrent)
    private let uploadQueue = DispatchQueue(label: "com.bibek.rccarcockpit.upload")

    private lazy var wifiSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 1.5
        cfg.timeoutIntervalForResource = 6.0
        cfg.allowsCellularAccess = false
        cfg.waitsForConnectivity = false
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: cfg)
    }()

    private(set) var transport: Transport = .none
    private var scanning = false
    private var pendingConnect = false
    private var scanTimeoutWork: DispatchWorkItem?

    private var peripheral: CBPeripheral?
    private var cmdChar: CBCharacteristic?
    private var telChar: CBCharacteristic?
    private var cfgChar: CBCharacteristic?
    private var oledCmdChar: CBCharacteristic?
    private var oledDataChar: CBCharacteristic?

    private let packetLock = NSLock()
    private var pendingPacket: Data?

    private let writeLock = NSLock()
    private var oledWriteSem: DispatchSemaphore?
    private var oledWriteSuccess = false

    private let prevLock = NSLock()
    private var prevActiveSlot = ""
    private var prevFps = 8
    private var prevSamples = 0
    private var prevParts: [String: Data] = [:]
    private var prevFrames: [Int: Data] = [:]
    private var prevSuccess = false
    private var prevSem: DispatchSemaphore?

    private let httpStateLock = NSLock()
    private var httpSending = false
    private var lastHttpTxMs: Int64 = 0

    private var lastSpeedPct = 75
    private var lastPanDeg = 90
    private var lastTiltDeg = 90

    init(listener: BleCarControllerListener) {
        self.listener = listener
        super.init()
        _ = centralManager
    }

    private static func nowMs() -> Int64 {
        return Int64(Date().timeIntervalSince1970 * 1000.0)
    }

    // MARK: - Connection Management

    func connect() {
        bleQueue.async { [weak self] in
            guard let self = self else { return }
            if self.transport != .none {
                self.disconnectInternal()
                return
            }

            let st = self.centralManager.state
            switch st {
            case .poweredOn:
                self.startBleScanInternal()
            case .unknown, .resetting:
                self.pendingConnect = true
                self.notifyTransport(connected: false, mode: "scan", label: "SCANNING...")
            case .poweredOff, .unauthorized, .unsupported:
                self.notifyToast("Bluetooth off/denied — checking Wi-Fi 192.168.4.1...")
                self.probeWifiCar(fallbackFromBle: false)
            @unknown default:
                self.probeWifiCar(fallbackFromBle: false)
            }
        }
    }

    func disconnect() {
        bleQueue.async { [weak self] in
            self?.disconnectInternal()
        }
    }

    private func disconnectInternal() {
        pendingConnect = false
        stopBleScanInternal()

        packetLock.lock()
        pendingPacket = nil
        packetLock.unlock()

        writeLock.lock()
        oledWriteSuccess = false
        oledWriteSem?.signal()
        writeLock.unlock()

        prevLock.lock()
        prevSuccess = false
        prevSem?.signal()
        prevLock.unlock()

        if let p = peripheral {
            p.delegate = nil
            centralManager.cancelPeripheralConnection(p)
        }
        peripheral = nil
        cmdChar = nil
        telChar = nil
        cfgChar = nil
        oledCmdChar = nil
        oledDataChar = nil

        transport = .none
        notifyTransport(connected: false, mode: "none", label: "CONNECT CAR")
        notifyTelemetry(leftPct: 0, rightPct: 0, smokeOn: false, batPct: 0, batV: 0.0)
    }

    private func startBleScanInternal() {
        stopBleScanInternal()
        scanning = true
        pendingConnect = false
        notifyTransport(connected: false, mode: "scan", label: "SCANNING...")

        centralManager.scanForPeripherals(
            withServices: [BleCarController.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )

        let item = DispatchWorkItem { [weak self] in
            guard let self = self, self.scanning else { return }
            self.stopBleScanInternal()
            if self.transport == .none && self.peripheral == nil {
                self.probeWifiCar(fallbackFromBle: true)
            }
        }
        scanTimeoutWork = item
        bleQueue.asyncAfter(deadline: .now() + BleCarController.scanTimeoutSec, execute: item)
    }

    private func stopBleScanInternal() {
        scanTimeoutWork?.cancel()
        scanTimeoutWork = nil
        if scanning {
            scanning = false
            if centralManager.state == .poweredOn {
                centralManager.stopScan()
            }
        }
    }

    func probeWifiCar(fallbackFromBle: Bool = false) {
        httpQueue.async { [weak self] in
            guard let self = self else { return }
            if fallbackFromBle {
                self.notifyTransport(connected: false, mode: "scan", label: "CHECKING WIFI...")
            } else {
                self.notifyTransport(connected: false, mode: "scan", label: "WIFI PROBE...")
            }

            guard let url = URL(string: "\(BleCarController.wifiCarBase)/status") else {
                self.notifyTransport(connected: false, mode: "none", label: "CONNECT CAR")
                return
            }

            var req = URLRequest(url: url, timeoutInterval: 1.5)
            req.httpMethod = "GET"

            let sem = DispatchSemaphore(value: 0)
            var okBody: String?

            let task = self.wifiSession.dataTask(with: req) { data, resp, _ in
                if let http = resp as? HTTPURLResponse, http.statusCode == 200,
                   let d = data, let txt = String(data: d, encoding: .utf8) {
                    okBody = txt
                }
                sem.signal()
            }
            task.resume()
            _ = sem.wait(timeout: .now() + 2.0)

            if let body = okBody, body.contains("\"ok\":true") {
                self.bleQueue.async { [weak self] in
                    guard let self = self else { return }
                    self.transport = .wifi
                    self.notifyTransport(connected: true, mode: "wifi", label: "WIFI: 192.168.4.1")
                    self.parseWifiJsonTelemetry(body)
                    self.readWifiStatus()
                }
            } else {
                self.bleQueue.async { [weak self] in
                    guard let self = self else { return }
                    if self.transport == .none {
                        self.notifyTransport(connected: false, mode: "none", label: "CONNECT CAR")
                        self.notifyToast("Car not found — check BLE (RC-1-CAR) or Wi-Fi (192.168.4.1)")
                    }
                }
            }
        }
    }

    // MARK: - CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            if pendingConnect {
                startBleScanInternal()
            }
        } else if central.state == .poweredOff || central.state == .unauthorized || central.state == .unsupported {
            let wasPending = pendingConnect || scanning
            pendingConnect = false
            stopBleScanInternal()
            if transport == .ble {
                disconnectInternal()
            }
            if wasPending {
                probeWifiCar(fallbackFromBle: false)
            }
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard scanning else { return }
        let advName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name ?? ""
        let uuids = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let matches = advName == BleCarController.targetName || uuids.contains(BleCarController.serviceUUID)
        if !matches && !uuids.isEmpty { return }

        stopBleScanInternal()
        notifyTransport(connected: false, mode: "scan", label: "LINKING...")
        self.peripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([BleCarController.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        self.peripheral = nil
        probeWifiCar(fallbackFromBle: true)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if self.peripheral === peripheral {
            self.peripheral = nil
            cmdChar = nil
            telChar = nil
            cfgChar = nil
            oledCmdChar = nil
            oledDataChar = nil

            writeLock.lock()
            oledWriteSuccess = false
            oledWriteSem?.signal()
            writeLock.unlock()

            prevLock.lock()
            prevSuccess = false
            prevSem?.signal()
            prevLock.unlock()

            if transport == .ble {
                transport = .none
                notifyTransport(connected: false, mode: "none", label: "CONNECT CAR")
                notifyTelemetry(leftPct: 0, rightPct: 0, smokeOn: false, batPct: 0, batV: 0.0)
                notifyToast("BLE link lost")
            }
        }
    }

    // MARK: - CBPeripheralDelegate

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let services = peripheral.services else {
            disconnectInternal()
            return
        }
        guard let svc = services.first(where: { $0.uuid == BleCarController.serviceUUID }) else {
            disconnectInternal()
            return
        }
        peripheral.discoverCharacteristics([
            BleCarController.cmdCharUUID,
            BleCarController.telCharUUID,
            BleCarController.cfgCharUUID,
            BleCarController.oledCmdCharUUID,
            BleCarController.oledDataCharUUID
        ], for: svc)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil, let chars = service.characteristics else {
            disconnectInternal()
            return
        }
        for ch in chars {
            switch ch.uuid {
            case BleCarController.cmdCharUUID:
                cmdChar = ch
            case BleCarController.telCharUUID:
                telChar = ch
                peripheral.setNotifyValue(true, for: ch)
            case BleCarController.cfgCharUUID:
                cfgChar = ch
            case BleCarController.oledCmdCharUUID:
                oledCmdChar = ch
                peripheral.setNotifyValue(true, for: ch)
            case BleCarController.oledDataCharUUID:
                oledDataChar = ch
            default:
                break
            }
        }

        if cmdChar != nil {
            transport = .ble
            notifyTransport(connected: true, mode: "ble", label: "BLE: \(BleCarController.targetName)")
            if let cfg = cfgChar {
                peripheral.readValue(for: cfg)
            }
            if let oledCmd = oledCmdChar {
                bleQueue.asyncAfter(deadline: .now() + 0.18) { [weak self] in
                    guard let self = self, self.transport == .ble else { return }
                    let listBytes = Data("{\"op\":\"list\"}".utf8)
                    peripheral.writeValue(listBytes, for: oledCmd, type: .withResponse)
                    self.bleQueue.asyncAfter(deadline: .now() + 0.15) { [weak self] in
                        guard let self = self, self.transport == .ble else { return }
                        peripheral.readValue(for: oledCmd)
                    }
                }
            }
        } else {
            disconnectInternal()
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, let data = characteristic.value else { return }
        if characteristic.uuid == BleCarController.telCharUUID {
            handleTelemetryBytes(data)
        } else if characteristic.uuid == BleCarController.cfgCharUUID {
            if let text = String(data: data, encoding: .utf8) {
                notifyWifiStatus(text)
            }
        } else if characteristic.uuid == BleCarController.oledCmdCharUUID {
            if let text = String(data: data, encoding: .utf8) {
                if text.contains("\"prev_") {
                    handleBlePreviewPacket(text)
                } else {
                    notifyOledStatus(text)
                }
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        if characteristic.uuid == BleCarController.oledCmdCharUUID || characteristic.uuid == BleCarController.oledDataCharUUID {
            writeLock.lock()
            oledWriteSuccess = (error == nil)
            let sem = oledWriteSem
            writeLock.unlock()
            sem?.signal()
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        packetLock.lock()
        let next = pendingPacket
        pendingPacket = nil
        packetLock.unlock()

        if let pkt = next, let ch = cmdChar, transport == .ble {
            if peripheral.canSendWriteWithoutResponse {
                peripheral.writeValue(pkt, for: ch, type: .withoutResponse)
            } else {
                packetLock.lock()
                if pendingPacket == nil {
                    pendingPacket = pkt
                }
                packetLock.unlock()
            }
        }
    }

    // MARK: - Telemetry & Preview Parsing

    private func handleTelemetryBytes(_ data: Data) {
        guard data.count >= 3 else { return }
        let leftPct = Int(Int8(bitPattern: data[0]))
        let rightPct = Int(Int8(bitPattern: data[1]))
        let smokeOn = data[2] == 1
        var batPct = 0
        var batV: Float = 0.0
        if data.count >= 6 {
            batPct = Int(data[3])
            let batMv = Int(data[4]) | (Int(data[5]) << 8)
            batV = Float(batMv) / 1000.0
        }
        let camLedOn: Bool? = data.count >= 7 ? ((data[6] & 0x01) != 0) : nil
        notifyTelemetry(leftPct: leftPct, rightPct: rightPct, smokeOn: smokeOn, batPct: batPct, batV: batV, camLedOn: camLedOn)
    }

    private func parseWifiJsonTelemetry(_ body: String) {
        guard let d = body.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] else { return }
        let l = (obj["l"] as? NSNumber)?.intValue ?? 0
        let r = (obj["r"] as? NSNumber)?.intValue ?? 0
        let smoke = ((obj["smoke"] as? NSNumber)?.intValue ?? 0) != 0
        let batPct = (obj["bat_pct"] as? NSNumber)?.intValue ?? 0
        let batV = (obj["bat_v"] as? NSNumber)?.floatValue ?? 0.0
        let camLedOn: Bool? = (obj["cam_led"] as? NSNumber).map { $0.intValue != 0 } ?? (obj["cam_led"] as? Bool)
        notifyTelemetry(leftPct: l, rightPct: r, smokeOn: smoke, batPct: batPct, batV: batV, camLedOn: camLedOn)
    }

    private func handleBlePreviewPacket(_ jsonText: String) {
        guard let d = jsonText.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] else { return }
        let op = obj["op"] as? String ?? ""
        let slot = obj["slot"] as? String ?? ""

        prevLock.lock()
        defer { prevLock.unlock() }

        guard !prevActiveSlot.isEmpty && (slot.isEmpty || slot == prevActiveSlot) else { return }

        switch op {
        case "prev_begin":
            let f = (obj["fps"] as? NSNumber)?.intValue ?? 8
            prevFps = min(15, max(1, f))
            prevSamples = (obj["samples"] as? NSNumber)?.intValue ?? 0
            prevParts.removeAll()
            prevFrames.removeAll()

        case "prev_chunk":
            let idx = (obj["i"] as? NSNumber)?.intValue ?? -1
            let sub = (obj["sub"] as? NSNumber)?.intValue ?? 0
            let n = (obj["n"] as? NSNumber)?.intValue ?? 1
            let b64 = obj["b64"] as? String ?? ""
            if idx >= 0 && !b64.isEmpty, let raw = Data(base64Encoded: b64, options: .ignoreUnknownCharacters) {
                if n <= 1 {
                    prevFrames[idx] = raw
                } else {
                    prevParts["\(idx):\(sub)"] = raw
                    var allOk = true
                    for s in 0..<n {
                        if prevParts["\(idx):\(s)"] == nil {
                            allOk = false
                            break
                        }
                    }
                    if allOk {
                        var combined = Data()
                        for s in 0..<n {
                            if let part = prevParts["\(idx):\(s)"] {
                                combined.append(part)
                            }
                        }
                        prevFrames[idx] = combined
                    }
                }
            }

        case "prev_end":
            prevSuccess = true
            prevSem?.signal()

        case "prev_err":
            prevSuccess = false
            prevSem?.signal()

        default:
            break
        }
    }

    // MARK: - Drive Commands

    func stopDriveOnly() {
        sendCommand(x: 0, y: 0, speedPct: lastSpeedPct, flags: 0x02, panDeg: lastPanDeg, tiltDeg: lastTiltDeg)
    }

    func sendCommand(x: Int, y: Int, speedPct: Int, flags: Int, panDeg: Int, tiltDeg: Int) {
        let xClamped = min(100, max(-100, x))
        let yClamped = min(100, max(-100, y))
        let spdClamped = min(100, max(30, speedPct))
        let flgClamped = flags & 0xFF
        let panClamped = min(165, max(15, panDeg))
        let tiltClamped = min(165, max(15, tiltDeg))

        lastSpeedPct = spdClamped
        lastPanDeg = panClamped
        lastTiltDeg = tiltClamped

        bleQueue.async { [weak self] in
            guard let self = self else { return }
            switch self.transport {
            case .ble:
                guard let p = self.peripheral, let ch = self.cmdChar else { return }
                let bytes: [UInt8] = [
                    UInt8(bitPattern: Int8(xClamped)),
                    UInt8(bitPattern: Int8(yClamped)),
                    UInt8(spdClamped),
                    UInt8(flgClamped),
                    UInt8(panClamped),
                    UInt8(tiltClamped)
                ]
                let packet = Data(bytes)
                if p.canSendWriteWithoutResponse {
                    p.writeValue(packet, for: ch, type: .withoutResponse)
                } else {
                    self.packetLock.lock()
                    self.pendingPacket = packet
                    self.packetLock.unlock()
                }

            case .wifi:
                self.sendWifiCommand(
                    x: xClamped,
                    y: yClamped,
                    speedPct: spdClamped,
                    flags: flgClamped,
                    panDeg: panClamped,
                    tiltDeg: tiltClamped
                )

            case .none:
                break
            }
        }
    }

    private func sendWifiCommand(x: Int, y: Int, speedPct: Int, flags: Int, panDeg: Int, tiltDeg: Int) {
        let stopAll = (flags & 0x02) != 0
        let smoke = (flags & 0x01) != 0
        let center = (flags & 0x04) != 0
        let lights = (flags >> 3) & 0x03
        let camLed = (flags & 0x20) != 0
        let now = BleCarController.nowMs()

        httpStateLock.lock()
        let skip = !stopAll && !center && (httpSending || (now - lastHttpTxMs) < 42)
        if !skip {
            httpSending = true
            lastHttpTxMs = now
        }
        httpStateLock.unlock()

        if skip { return }

        httpQueue.async { [weak self] in
            guard let self = self else { return }
            defer {
                self.httpStateLock.lock()
                self.httpSending = false
                self.httpStateLock.unlock()
            }

            let urlStr: String
            if stopAll {
                urlStr = "\(BleCarController.wifiCarBase)/stop"
            } else {
                let xF = String(format: "%.2f", Double(x) / 100.0)
                let yF = String(format: "%.2f", Double(y) / 100.0)
                urlStr = "\(BleCarController.wifiCarBase)/cmd?x=\(xF)&y=\(yF)&spd=\(speedPct)&smoke=\(smoke ? 1 : 0)&lights=\(lights)&cam_led=\(camLed ? 1 : 0)&flags=\(flags)&pan=\(panDeg)&tilt=\(tiltDeg)\(center ? "&center=1" : "")"
            }
            guard let url = URL(string: urlStr) else { return }
            var req = URLRequest(url: url, timeoutInterval: 0.7)
            req.httpMethod = "GET"

            let sem = DispatchSemaphore(value: 0)
            let task = self.wifiSession.dataTask(with: req) { [weak self] data, resp, _ in
                if let http = resp as? HTTPURLResponse, http.statusCode == 200,
                   let d = data, let body = String(data: d, encoding: .utf8) {
                    self?.parseWifiJsonTelemetry(body)
                }
                sem.signal()
            }
            task.resume()
            _ = sem.wait(timeout: .now() + 0.9)
        }
    }

    // MARK: - Wi-Fi Config & Status

    func sendWifiConfig(ssid: String, pass: String, carId: String, pin: String) {
        let dict: [String: Any] = [
            "ssid": ssid,
            "pass": pass,
            "carId": carId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "rc1-car" : carId,
            "pin": pin.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "1234" : pin
        ]
        guard let payloadData = try? JSONSerialization.data(withJSONObject: dict) else { return }

        bleQueue.async { [weak self] in
            guard let self = self else { return }
            if self.transport == .ble, let p = self.peripheral, let ch = self.cfgChar {
                p.writeValue(payloadData, for: ch, type: .withResponse)
                self.notifyToast("Sending Home Wi-Fi to ESP32 via BLE...")
                self.bleQueue.asyncAfter(deadline: .now() + 3.5) { [weak self] in
                    self?.readWifiStatus()
                }
                return
            }

            self.httpQueue.async { [weak self] in
                guard let self = self else { return }
                guard let url = URL(string: "\(BleCarController.wifiCarBase)/wifi-config") else { return }
                var req = URLRequest(url: url, timeoutInterval: 1.5)
                req.httpMethod = "POST"
                req.setValue("application/json; charset=UTF-8", forHTTPHeaderField: "Content-Type")
                req.httpBody = payloadData

                let sem = DispatchSemaphore(value: 0)
                var code = -1
                let task = self.wifiSession.dataTask(with: req) { _, resp, _ in
                    code = (resp as? HTTPURLResponse)?.statusCode ?? -1
                    sem.signal()
                }
                task.resume()
                _ = sem.wait(timeout: .now() + 2.0)

                if code == 200 {
                    self.notifyToast("Home Wi-Fi saved via 192.168.4.1 — ESP32 connecting...")
                    self.bleQueue.asyncAfter(deadline: .now() + 3.5) { [weak self] in
                        self?.readWifiStatus()
                    }
                } else if code > 0 {
                    self.notifyToast("ESP32 Wi-Fi config failed (HTTP \(code))")
                } else {
                    self.notifyToast("Connect RC-1-CAR BLE or RC-Car-ESP32 Wi-Fi first")
                }
            }
        }
    }

    func readWifiStatus() {
        bleQueue.async { [weak self] in
            guard let self = self else { return }
            if self.transport == .ble, let p = self.peripheral, let ch = self.cfgChar {
                p.readValue(for: ch)
                return
            }
            self.httpQueue.async { [weak self] in
                guard let self = self else { return }
                if let txt = self.getHttpString(path: "/wifi-status", timeoutSec: 1.2) {
                    self.notifyWifiStatus(txt)
                }
            }
        }
    }

    // MARK: - OLED Control, Upload & Preview

    private func writeBleCharacteristicSync(char: CBCharacteristic, data: Data, timeoutSec: TimeInterval = 2.5) -> Bool {
        var sent = false
        let sem = DispatchSemaphore(value: 0)

        bleQueue.sync {
            guard self.transport == .ble, let p = self.peripheral else { return }
            self.writeLock.lock()
            self.oledWriteSuccess = false
            self.oledWriteSem = sem
            self.writeLock.unlock()

            p.writeValue(data, for: char, type: .withResponse)
            sent = true
        }

        guard sent else { return false }
        let res = sem.wait(timeout: .now() + timeoutSec)

        writeLock.lock()
        let ok = (res == .success) && oledWriteSuccess
        if oledWriteSem === sem {
            oledWriteSem = nil
        }
        writeLock.unlock()
        return ok
    }

    private func postHttpJson(path: String, jsonBody: String, timeoutSec: TimeInterval = 2.5) -> String? {
        guard let url = URL(string: "\(BleCarController.wifiCarBase)\(path)") else { return nil }
        var req = URLRequest(url: url, timeoutInterval: timeoutSec)
        req.httpMethod = "POST"
        req.setValue("application/json; charset=UTF-8", forHTTPHeaderField: "Content-Type")
        req.httpBody = Data(jsonBody.utf8)

        let sem = DispatchSemaphore(value: 0)
        var result: String?
        let task = wifiSession.dataTask(with: req) { data, resp, _ in
            if let http = resp as? HTTPURLResponse, http.statusCode == 200,
               let d = data, let txt = String(data: d, encoding: .utf8) {
                result = txt
            }
            sem.signal()
        }
        task.resume()
        _ = sem.wait(timeout: .now() + timeoutSec + 0.5)
        return result
    }

    private func getHttpString(path: String, timeoutSec: TimeInterval = 2.0) -> String? {
        guard let url = URL(string: "\(BleCarController.wifiCarBase)\(path)") else { return nil }
        var req = URLRequest(url: url, timeoutInterval: timeoutSec)
        req.httpMethod = "GET"

        let sem = DispatchSemaphore(value: 0)
        var result: String?
        let task = wifiSession.dataTask(with: req) { data, resp, _ in
            if let http = resp as? HTTPURLResponse, http.statusCode == 200,
               let d = data, let txt = String(data: d, encoding: .utf8) {
                result = txt
            }
            sem.signal()
        }
        task.resume()
        _ = sem.wait(timeout: .now() + timeoutSec + 0.5)
        return result
    }

    func sendOledCommand(_ jsonStr: String) {
        uploadQueue.async { [weak self] in
            guard let self = self else { return }
            var currentCmdChar: CBCharacteristic?
            var isBle = false
            self.bleQueue.sync {
                isBle = (self.transport == .ble && self.peripheral != nil)
                currentCmdChar = self.oledCmdChar
            }

            if isBle, let ch = currentCmdChar {
                let ok = self.writeBleCharacteristicSync(char: ch, data: Data(jsonStr.utf8))
                if ok {
                    self.bleQueue.asyncAfter(deadline: .now() + 0.12) { [weak self] in
                        guard let self = self, self.transport == .ble,
                              let p = self.peripheral, let c = self.oledCmdChar else { return }
                        p.readValue(for: c)
                    }
                } else {
                    self.notifyToast("BLE OLED command failed")
                }
                return
            }

            if let resp = self.postHttpJson(path: "/oled/cmd", jsonBody: jsonStr) {
                self.notifyOledStatus(resp)
            } else {
                self.notifyToast("Connect RC-1-CAR BLE or RC-Car-ESP32 Wi-Fi first")
            }
        }
    }

    func listOledAnims() {
        uploadQueue.async { [weak self] in
            guard let self = self else { return }
            var currentCmdChar: CBCharacteristic?
            var isBle = false
            self.bleQueue.sync {
                isBle = (self.transport == .ble && self.peripheral != nil)
                currentCmdChar = self.oledCmdChar
            }

            if isBle, let ch = currentCmdChar {
                _ = self.writeBleCharacteristicSync(char: ch, data: Data("{\"op\":\"list\"}".utf8))
                self.bleQueue.asyncAfter(deadline: .now() + 0.15) { [weak self] in
                    guard let self = self, self.transport == .ble,
                          let p = self.peripheral, let c = self.oledCmdChar else { return }
                    p.readValue(for: c)
                }
                return
            }

            if let resp = self.getHttpString(path: "/oled/list") {
                self.notifyOledStatus(resp)
            }
        }
    }

    private func sanitizeSlot(_ raw: String, fallback: String) -> String {
        let filtered = raw.unicodeScalars.filter { scalar in
            (scalar >= "A" && scalar <= "Z") ||
            (scalar >= "a" && scalar <= "z") ||
            (scalar >= "0" && scalar <= "9") ||
            scalar == "_" || scalar == "-"
        }
        let s = String(String.UnicodeScalarView(filtered).prefix(15))
        return s.isEmpty ? fallback : s
    }

    func uploadOledAnimation(slotName: String, fps: Int, base64Frames: String) {
        uploadQueue.async { [weak self] in
            guard let self = self else { return }
            guard let raw = Data(base64Encoded: base64Frames, options: .ignoreUnknownCharacters) else {
                self.notifyOledProgress(pct: -1, msg: "Invalid frame data")
                return
            }
            if raw.isEmpty || (raw.count % 1024) != 0 {
                self.notifyOledProgress(pct: -1, msg: "Bad bitmap frame size")
                return
            }

            let frames = raw.count / 1024
            let cleanFps = min(15, max(1, fps))
            let cleanSlot = self.sanitizeSlot(slotName, fallback: "anim1")
            self.notifyOledProgress(pct: 1, msg: "Preparing \(frames) frames...")

            var isBle = false
            var pOpt: CBPeripheral?
            var cmdOpt: CBCharacteristic?
            var dataOpt: CBCharacteristic?
            self.bleQueue.sync {
                isBle = (self.transport == .ble && self.peripheral != nil)
                pOpt = self.peripheral
                cmdOpt = self.oledCmdChar
                dataOpt = self.oledDataChar
            }

            let beginDict: [String: Any] = [
                "op": "begin",
                "slot": cleanSlot,
                "fps": cleanFps,
                "frames": frames
            ]
            guard let beginData = try? JSONSerialization.data(withJSONObject: beginDict),
                  let beginStr = String(data: beginData, encoding: .utf8) else {
                self.notifyOledProgress(pct: -1, msg: "JSON encode error")
                return
            }

            if isBle, let p = pOpt, let cmdCh = cmdOpt, let dataCh = dataOpt {
                if !self.writeBleCharacteristicSync(char: cmdCh, data: beginData, timeoutSec: 3.0) {
                    self.notifyOledProgress(pct: -1, msg: "BLE begin failed")
                    return
                }
                Thread.sleep(forTimeInterval: 0.05)

                let maxRaw = p.maximumWriteValueLength(for: .withResponse)
                let maxChunk = min(480, max(20, maxRaw - 4))
                var offset = 0

                while offset < raw.count {
                    let take = min(maxChunk, raw.count - offset)
                    var pkt = Data(capacity: 4 + take)
                    pkt.append(UInt8(offset & 0xFF))
                    pkt.append(UInt8((offset >> 8) & 0xFF))
                    pkt.append(UInt8((offset >> 16) & 0xFF))
                    pkt.append(UInt8((offset >> 24) & 0xFF))
                    pkt.append(raw.subdata(in: offset..<(offset + take)))

                    if !self.writeBleCharacteristicSync(char: dataCh, data: pkt, timeoutSec: 2.5) {
                        _ = self.writeBleCharacteristicSync(char: cmdCh, data: Data("{\"op\":\"abort\"}".utf8), timeoutSec: 1.0)
                        self.notifyOledProgress(pct: -1, msg: "BLE chunk drop at \(offset)")
                        return
                    }
                    offset += take
                    let pct = min(95, max(2, Int((Int64(offset) * 95) / Int64(raw.count))))
                    self.notifyOledProgress(pct: pct, msg: "Uploading \((offset + 1023) / 1024)/\(frames) frames...")
                }

                if !self.writeBleCharacteristicSync(char: cmdCh, data: Data("{\"op\":\"commit\"}".utf8), timeoutSec: 3.5) {
                    self.notifyOledProgress(pct: -1, msg: "BLE commit failed")
                    return
                }
                self.notifyOledProgress(pct: 100, msg: "Saved & playing '\(cleanSlot)'")
                self.bleQueue.asyncAfter(deadline: .now() + 0.25) { [weak self] in
                    self?.listOledAnims()
                }
                return
            }

            // Wi-Fi Direct HTTP fallback (192.168.4.1)
            guard let beginResp = self.postHttpJson(path: "/oled/upload", jsonBody: beginStr, timeoutSec: 3.0),
                  beginResp.contains("\"ok\":true") else {
                self.notifyOledProgress(pct: -1, msg: "Wi-Fi car unreachable")
                return
            }

            var offset = 0
            while offset < raw.count {
                let take = min(1024, raw.count - offset)
                let slice = raw.subdata(in: offset..<(offset + take))
                let chunkDict: [String: Any] = [
                    "op": "chunk",
                    "offset": offset,
                    "b64": slice.base64EncodedString()
                ]
                guard let chunkData = try? JSONSerialization.data(withJSONObject: chunkDict),
                      let chunkStr = String(data: chunkData, encoding: .utf8),
                      let cr = self.postHttpJson(path: "/oled/upload", jsonBody: chunkStr, timeoutSec: 2.5),
                      cr.contains("\"ok\":true") else {
                    _ = self.postHttpJson(path: "/oled/upload", jsonBody: "{\"op\":\"abort\"}", timeoutSec: 1.0)
                    self.notifyOledProgress(pct: -1, msg: "Wi-Fi chunk failed")
                    return
                }
                offset += take
                let pct = min(95, max(2, Int((Int64(offset) * 95) / Int64(raw.count))))
                self.notifyOledProgress(pct: pct, msg: "Uploading \((offset + 1023) / 1024)/\(frames) frames...")
            }

            if let commitResp = self.postHttpJson(path: "/oled/upload", jsonBody: "{\"op\":\"commit\"}", timeoutSec: 4.0),
               commitResp.contains("\"ok\":true") {
                self.notifyOledStatus(commitResp)
                self.notifyOledProgress(pct: 100, msg: "Saved & playing '\(cleanSlot)'")
            } else {
                self.notifyOledProgress(pct: -1, msg: "Wi-Fi commit failed")
            }
        }
    }

    func fetchOledPreview(slotName: String) {
        let cleanSlot = sanitizeSlot(slotName, fallback: "")
        guard !cleanSlot.isEmpty else { return }

        uploadQueue.async { [weak self] in
            guard let self = self else { return }
            var isBle = false
            var cmdOpt: CBCharacteristic?
            self.bleQueue.sync {
                isBle = (self.transport == .ble && self.peripheral != nil)
                cmdOpt = self.oledCmdChar
            }

            if isBle, let cmdCh = cmdOpt {
                self.fetchOledPreviewBle(cleanSlot: cleanSlot, cmdCh: cmdCh)
            } else {
                self.fetchOledPreviewHttp(cleanSlot: cleanSlot)
            }
        }
    }

    private func fetchOledPreviewBle(cleanSlot: String, cmdCh: CBCharacteristic) {
        let sem = DispatchSemaphore(value: 0)
        prevLock.lock()
        prevActiveSlot = cleanSlot
        prevFps = 8
        prevSamples = 0
        prevParts.removeAll()
        prevFrames.removeAll()
        prevSuccess = false
        prevSem = sem
        prevLock.unlock()

        let reqObj: [String: Any] = ["op": "get_preview", "slot": cleanSlot]
        guard let reqData = try? JSONSerialization.data(withJSONObject: reqObj),
              writeBleCharacteristicSync(char: cmdCh, data: reqData, timeoutSec: 2.5) else {
            prevLock.lock()
            prevActiveSlot = ""
            prevSem = nil
            prevLock.unlock()
            return
        }

        _ = sem.wait(timeout: .now() + 9.0)

        var outB64 = ""
        var outFps = 8
        var outCount = 0

        prevLock.lock()
        prevSem = nil
        prevActiveSlot = ""
        if prevSuccess && prevSamples > 0 && prevFrames.count >= prevSamples {
            var combined = Data(capacity: prevSamples * 1024)
            var valid = true
            for i in 0..<prevSamples {
                guard let fr = prevFrames[i], fr.count == 1024 else {
                    valid = false
                    break
                }
                combined.append(fr)
            }
            if valid {
                outFps = prevFps
                outCount = prevSamples
                outB64 = combined.base64EncodedString()
            }
        }
        prevLock.unlock()

        if outCount > 0 && !outB64.isEmpty {
            notifyOledPreviewData(slotName: cleanSlot, fps: outFps, frameCount: outCount, base64Frames: outB64)
        }
    }

    private func fetchOledPreviewHttp(cleanSlot: String) {
        let encoded = cleanSlot.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? cleanSlot
        guard let url = URL(string: "\(BleCarController.wifiCarBase)/oled/file?slot=\(encoded)") else { return }
        var req = URLRequest(url: url, timeoutInterval: 5.0)
        req.httpMethod = "GET"

        let sem = DispatchSemaphore(value: 0)
        var rawAll: Data?
        let task = wifiSession.dataTask(with: req) { data, resp, _ in
            if let http = resp as? HTTPURLResponse, http.statusCode == 200 {
                rawAll = data
            }
            sem.signal()
        }
        task.resume()
        _ = sem.wait(timeout: .now() + 6.0)

        guard let all = rawAll, all.count >= 23 + 1024 else { return }
        guard all[0] == 0x52, all[1] == 0x43, all[2] == 0x41, all[3] == 0x4E else { return }

        let fps = min(15, max(1, Int(all[4])))
        let totalFrames = Int(all[5]) | (Int(all[6]) << 8)
        guard totalFrames > 0, all.count >= 23 + totalFrames * 1024 else { return }

        let samples = min(totalFrames, 16)
        var combined = Data(capacity: samples * 1024)
        for i in 0..<samples {
            let srcIdx = samples <= 1 ? 0 : (i * totalFrames) / samples
            let start = 23 + srcIdx * 1024
            combined.append(all.subdata(in: start..<(start + 1024)))
        }
        notifyOledPreviewData(
            slotName: cleanSlot,
            fps: fps,
            frameCount: samples,
            base64Frames: combined.base64EncodedString()
        )
    }

    func shutdown() {
        disconnectInternal()
    }

    // MARK: - Listener Dispatch

    private func notifyTransport(connected: Bool, mode: String, label: String) {
        listener?.onTransportChanged(connected: connected, mode: mode, label: label)
    }

    private func notifyTelemetry(leftPct: Int, rightPct: Int, smokeOn: Bool, batPct: Int, batV: Float, camLedOn: Bool? = nil) {
        listener?.onTelemetry(leftPct: leftPct, rightPct: rightPct, smokeOn: smokeOn, batPct: batPct, batV: batV, camLedOn: camLedOn)
    }

    private func notifyWifiStatus(_ json: String) {
        listener?.onWifiStatus(json: json)
    }

    private func notifyOledStatus(_ json: String) {
        listener?.onOledStatus(json: json)
    }

    private func notifyOledProgress(pct: Int, msg: String) {
        listener?.onOledUploadProgress(pct: pct, msg: msg)
    }

    private func notifyOledPreviewData(slotName: String, fps: Int, frameCount: Int, base64Frames: String) {
        listener?.onOledPreviewData(slotName: slotName, fps: fps, frameCount: frameCount, base64Frames: base64Frames)
    }

    private func notifyToast(_ msg: String) {
        listener?.onToast(message: msg)
    }
}
