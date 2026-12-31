import CoreBluetooth

/// Reads any Bluetooth heart rate sensor: a chest strap or a watch that broadcasts.
final class HeartRateMonitor: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    var onBeat: ((Int) -> Void)?
    var onState: ((String) -> Void)?

    private let service = CBUUID(string: "180D")
    private let measurement = CBUUID(string: "2A37")
    private var central: CBCentralManager?
    private var sensor: CBPeripheral?
    private var watchdog: Timer?
    /// Since when the current attempt has been waiting for a first heart rate; nil once one came in.
    private var tryingSince: Date?
    /// Connected but not sending: skipped for a while, so it doesn't keep us from finding another sensor.
    private var silent: (id: UUID, until: Date)?

    /// Does nothing when it's already running.
    func start() {
        guard central == nil else { return }
        // A sensor can be found and still never answer, for example when another app holds it. Then start over.
        watchdog = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in self?.startOverIfSilent() }
        central = CBCentralManager(delegate: self, queue: .main)
    }

    func stop() {
        watchdog?.invalidate()
        watchdog = nil
        tryingSince = nil
        onState?("searching")
        if let sensor { central?.cancelPeripheralConnection(sensor) }
        central?.delegate = nil
        central = nil
        sensor = nil
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        sensor = nil // connections don't survive Bluetooth being turned off
        tryingSince = nil
        guard central.state == .poweredOn else {
            switch central.state {
            case .poweredOff: onState?("Bluetooth is off")
            case .unauthorized: onState?("allow Bluetooth for Coach in Settings")
            case .unsupported: onState?("no Bluetooth on this device")
            default: onState?("waiting for Bluetooth")
            }
            return
        }
        search(central)
    }

    private func search(_ central: CBCentralManager) {
        onState?("searching")
        if let known = alreadyConnected(central) {
            connect(known, central)
        } else {
            central.scanForPeripherals(withServices: [service])
        }
    }

    /// A watch that is already connected to this phone, by its own app for example, doesn't show up in a scan.
    private func alreadyConnected(_ central: CBCentralManager) -> CBPeripheral? {
        central.retrieveConnectedPeripherals(withServices: [service]).first { found in
            silent.map { found.identifier != $0.id || Date() > $0.until } ?? true
        }
    }

    private func connect(_ peripheral: CBPeripheral, _ central: CBCentralManager) {
        central.stopScan()
        sensor = peripheral
        peripheral.delegate = self
        tryingSince = Date()
        onState?("connecting to \(peripheral.name ?? "sensor")")
        central.connect(peripheral)
    }

    private func startOverIfSilent() {
        guard let central, central.state == .poweredOn else { return }
        if let sensor {
            guard let since = tryingSince, Date().timeIntervalSince(since) > 15 else { return }
            tryingSince = nil
            self.sensor = nil
            silent = (sensor.identifier, Date().addingTimeInterval(20))
            central.cancelPeripheralConnection(sensor)
            search(central)
        } else if let known = alreadyConnected(central) {
            connect(known, central)
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi: NSNumber) {
        if sensor == nil { connect(peripheral, central) }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        onState?("connected, waiting for heart rate")
        peripheral.discoverServices([service])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard peripheral === sensor else { return }
        sensor = nil
        tryingSince = nil
        onState?("connection failed")
        central.scanForPeripherals(withServices: [service])
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard peripheral === sensor else { return } // given up on
        onState?("lost, reconnecting")
        central.connect(peripheral) // stays pending until the sensor is back
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        for found in peripheral.services ?? [] {
            peripheral.discoverCharacteristics([measurement], for: found)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        for found in service.characteristics ?? [] where found.uuid == measurement {
            peripheral.setNotifyValue(true, for: found)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let data = characteristic.value, data.count >= 2 else { return }
        let bytes = [UInt8](data)
        let wide = bytes[0] & 1 == 1 // flag bit 0: the value is 16 bits
        if wide && bytes.count < 3 { return }
        tryingSince = nil
        onBeat?(wide ? Int(bytes[1]) | Int(bytes[2]) << 8 : Int(bytes[1]))
    }
}
