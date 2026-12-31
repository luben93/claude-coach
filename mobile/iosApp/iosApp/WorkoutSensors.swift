import CoreLocation
import CoreMotion
import NaturalLanguage
import SharedUI
import UIKit
import zlib

/// Feeds a running workout with GPS, heart rate and a clock, and speaks for it.
/// The raw readings are saved in Documents/workouts/<id>/, which is what gear detection learns from.
final class WorkoutSensors: NSObject, WorkoutDevice, CLLocationManagerDelegate {
    private let location = CLLocationManager()
    private let motion = CMMotionManager()
    private let altimeter = CMAltimeter()
    private let motionQueue = OperationQueue()
    private let heartRate = HeartRateMonitor()
    private let speaker = Speaker()
    private var background: CLBackgroundActivitySession?
    private var timer: Timer?
    private var readings: FileHandle?
    private var workout: LiveWorkout?
    private var pressureOn = false
    private var onPulse: ((KotlinInt?, String) -> Void)?
    private var pulse: Int?
    private var sensorStatus = "searching"
    private var gpsProblem: String? { didSet { showProblems() } }
    private var audioProblem: String? { didSet { showProblems() } }

    override init() {
        super.init()
        motionQueue.maxConcurrentOperationCount = 1
        location.delegate = self
        speaker.onResult = { [weak self] problem in self?.audioProblem = problem }
        heartRate.onState = { [weak self] status in
            guard let self else { return }
            sensorStatus = status
            pulse = nil
            workout?.onSensor(status: status)
            onPulse?(nil, status)
        }
        heartRate.onBeat = { [weak self] bpm in
            self?.beat(bpm)
        }
    }

    private func beat(_ bpm: Int) {
        let now = Self.milliseconds(Date())
        workout?.onHeartRate(timeMs: now, bpm: Int32(bpm))
        save("hr,\(now),\(bpm)\n")
        if bpm != pulse { onPulse?(KotlinInt(int: Int32(bpm)), sensorStatus) }
        pulse = bpm
    }

    func watchHeartRate(onChange: @escaping (KotlinInt?, String) -> Void) {
        onPulse = onChange
        onChange(nil, sensorStatus)
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            self?.heartRate.start()
        }
        // Only a workout needs the sensor while the app is away.
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self, workout == nil else { return }
            heartRate.stop()
        }
        if UIApplication.shared.applicationState == .active { heartRate.start() }
        #if targetEnvironment(simulator)
        // The simulator has no Bluetooth: launch with `-heartRate 168` to pretend.
        let pretend = UserDefaults.standard.integer(forKey: "heartRate")
        if pretend > 0 {
            _ = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.beat(pretend) }
        }
        #endif
    }

    private func showProblems() {
        let all = [gpsProblem, audioProblem].compactMap { $0 }
        workout?.onProblem(text: all.isEmpty ? nil : all.joined(separator: "\n"))
    }

    func start(workout: LiveWorkout) {
        self.workout = workout
        startRecording(id: workout.id)
        location.desiredAccuracy = kCLLocationAccuracyBest
        location.activityType = .fitness
        location.pausesLocationUpdatesAutomatically = false
        location.allowsBackgroundLocationUpdates = true
        location.requestWhenInUseAuthorization()
        background = CLBackgroundActivitySession()
        location.startUpdatingLocation()
        UIDevice.current.isProximityMonitoringEnabled = true // the screen goes off in a pocket, so nothing gets pressed
        heartRate.start()
        workout.onSensor(status: sensorStatus)
        timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            self?.workout?.onTick(timeMs: Self.milliseconds(Date()))
        }
    }

    func stop() {
        workout = nil
        UIDevice.current.isProximityMonitoringEnabled = false
        timer?.invalidate()
        timer = nil
        location.stopUpdatingLocation()
        background?.invalidate()
        background = nil
        motion.stopDeviceMotionUpdates()
        if pressureOn { altimeter.stopRelativeAltitudeUpdates() }
        pressureOn = false
        if UIApplication.shared.applicationState == .background { heartRate.stop() }
        speaker.stop()
        try? readings?.close()
        readings = nil
    }

    func say(text: String, language: String) {
        speaker.say(text, language: language == "sv" ? "sv-SE" : "en-US")
    }

    func read(text: String, done: @escaping () -> Void) {
        speaker.onSilence = done
        say(text: text, language: NLLanguageRecognizer.dominantLanguage(for: text) == .swedish ? "sv" : "en")
    }

    func stopReading() {
        speaker.stop()
    }

    // MARK: GPS

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        for fix in locations {
            let time = Self.milliseconds(fix.timestamp)
            let place = fix.coordinate
            workout?.onFix(timeMs: time, latitude: place.latitude, longitude: place.longitude,
                           altitude: fix.altitude, speed: fix.speed, accuracy: fix.horizontalAccuracy)
            save("gps,\(time),\(place.latitude),\(place.longitude),\(fix.altitude),\(fix.speed),\(fix.horizontalAccuracy),"
                + "\(fix.course),\(fix.courseAccuracy),\(fix.speedAccuracy),\(fix.verticalAccuracy)\n")
        }
        if gpsProblem != nil { gpsProblem = nil }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        switch (error as? CLError)?.code {
        case .locationUnknown: gpsProblem = "Waiting for GPS" // iOS keeps trying
        case .denied: locationManagerDidChangeAuthorization(manager)
        default: gpsProblem = "No GPS: \(error.localizedDescription)"
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        if manager.authorizationStatus == .denied || manager.authorizationStatus == .restricted {
            gpsProblem = "Allow location for Coach in Settings to measure distance and pace."
        }
    }

    // MARK: recording

    private func startRecording(id: String) {
        let folder = Self.folder(id)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            readings = try newFile(folder.appending(path: "readings.csv"), header: "")
            recordMotion(try newFile(folder.appending(path: "motion.csv"), header: Self.motionColumns))
            recordPressure()
        } catch {
            gpsProblem = "Not recording raw data: \(error.localizedDescription)"
        }
    }

    private func newFile(_ url: URL, header: String) throws -> FileHandle {
        // Must stay writable while the phone is locked.
        try Data(header.utf8).write(to: url, options: .completeFileProtectionUntilFirstUserAuthentication)
        let file = try FileHandle(forWritingTo: url)
        try file.seekToEnd()
        return file
    }

    private static let motionColumns = "ms,ax,ay,az,rx,ry,rz,gx,gy,gz,mx,my,mz,maccuracy,qw,qx,qy,qz\n"

    private static func folder(_ id: String) -> URL {
        URL.documentsDirectory.appending(path: "workouts/\(id)")
    }

    func record(id: String, line: String) {
        if workout?.id == id { return save(line + "\n") }
        // The workout is over, so its file is closed.
        guard let file = try? FileHandle(forWritingTo: Self.folder(id).appending(path: "readings.csv")) else { return }
        _ = try? file.seekToEnd()
        try? file.write(contentsOf: Data((line + "\n").utf8))
        try? file.close()
    }

    func deleteRecording(id: String) {
        try? FileManager.default.removeItem(at: Self.folder(id))
    }

    /// Sends one gzipped text file: the readings, then the motion with its header line. The originals stay on the phone.
    func sendRecording(id: String, url: String, done: @escaping (String?) -> Void) {
        guard let url = URL(string: url) else { return done("bad address") }
        Task { @MainActor in
            let packed = URL.temporaryDirectory.appending(path: "\(id).gz")
            // Leaving the app doesn't cut the upload off right away. What still fails is sent the next time.
            var extraTime = UIBackgroundTaskIdentifier.invalid
            let endExtraTime = {
                UIApplication.shared.endBackgroundTask(extraTime)
                extraTime = .invalid
            }
            extraTime = UIApplication.shared.beginBackgroundTask(expirationHandler: endExtraTime)
            defer {
                if extraTime != .invalid { endExtraTime() }
                try? FileManager.default.removeItem(at: packed)
            }
            do {
                let parts = ["readings.csv", "motion.csv"].map { Self.folder(id).appending(path: $0) }
                guard FileManager.default.fileExists(atPath: parts[0].path) else { return done(nil) } // nothing to send
                try await Task.detached { try Self.pack(parts, into: packed) }.value
                var request = URLRequest(url: url, timeoutInterval: 120)
                request.httpMethod = "PUT"
                request.setValue("application/gzip", forHTTPHeaderField: "Content-Type")
                let (_, response) = try await URLSession.shared.upload(for: request, fromFile: packed)
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                done((200..<300).contains(status) ? nil : "The server answered \(status)")
            } catch {
                done(error.localizedDescription)
            }
        }
    }

    nonisolated private static func pack(_ files: [URL], into target: URL) throws {
        guard let out = gzopen(target.path, "wb") else { throw CocoaError(.fileWriteUnknown) }
        var complete = true
        for file in files where FileManager.default.fileExists(atPath: file.path) {
            let input = try FileHandle(forReadingFrom: file)
            while let chunk = try input.read(upToCount: 1 << 18), !chunk.isEmpty {
                let written = chunk.withUnsafeBytes { gzwrite(out, $0.baseAddress, UInt32($0.count)) }
                if written != chunk.count { complete = false }
            }
            try input.close()
        }
        if gzclose(out) != Z_OK || !complete { throw CocoaError(.fileWriteOutOfSpace) }
    }

    /// Air pressure shows climbing much more precisely than GPS altitude.
    private func recordPressure() {
        guard CMAltimeter.isRelativeAltitudeAvailable() else { return }
        pressureOn = true
        let boot = Self.bootTime
        altimeter.startRelativeAltitudeUpdates(to: .main) { [weak self] data, _ in
            guard let data else { return }
            self?.save("pressure,\(Int64((boot + data.timestamp) * 1000)),\(data.relativeAltitude),\(data.pressure)\n")
        }
    }

    /// Core Motion stamps readings with time since boot; everything else uses the clock.
    private static var bootTime: TimeInterval { Date().timeIntervalSince1970 - ProcessInfo.processInfo.systemUptime }

    private func save(_ line: String) {
        try? readings?.write(contentsOf: Data(line.utf8))
    }

    private func recordMotion(_ file: FileHandle) {
        guard motion.isDeviceMotionAvailable else { return }
        motion.deviceMotionUpdateInterval = 1.0 / 50
        let boot = Self.bootTime
        var buffer = ""
        var samples = 0
        // The closure owns the file, which closes when motion updates stop.
        // This frame uses the magnetometer, so turning doesn't drift. Heading follows from the field and gravity.
        let frame: CMAttitudeReferenceFrame = CMMotionManager.availableAttitudeReferenceFrames()
            .contains(.xArbitraryCorrectedZVertical) ? .xArbitraryCorrectedZVertical : .xArbitraryZVertical
        motion.startDeviceMotionUpdates(using: frame, to: motionQueue) { data, _ in
            guard let data else { return }
            let a = data.userAcceleration, r = data.rotationRate, g = data.gravity
            let m = data.magneticField, q = data.attitude.quaternion
            let numbers = [a.x, a.y, a.z, r.x, r.y, r.z, g.x, g.y, g.z].map { String(format: "%.4f", $0) }
                + [m.field.x, m.field.y, m.field.z].map { String(format: "%.1f", $0) } + ["\(m.accuracy.rawValue)"]
                + [q.w, q.x, q.y, q.z].map { String(format: "%.4f", $0) }
            buffer += "\(Int64((boot + data.timestamp) * 1000)),\(numbers.joined(separator: ","))\n"
            samples += 1
            if samples % 50 == 0 {
                try? file.write(contentsOf: Data(buffer.utf8))
                buffer = ""
            }
        }
    }

    private static func milliseconds(_ date: Date) -> Double {
        (date.timeIntervalSince1970 * 1000).rounded()
    }
}
