import CoreLocation
import XCTest

/// Uses the app like an impatient person would. Needs `python3 ui_test_server.py` running.
final class CoachUITests: XCTestCase {
    /// Set TEST_RUNNER_COACH_PORT to run parts of the tests side by side, each with its own server.
    private let server = "http://localhost:\(ProcessInfo.processInfo.environment["COACH_PORT"] ?? "18091")"
    private var app: XCUIApplication!

    override func setUp() async throws {
        continueAfterFailure = false
        _ = try await call("/test/reset", ["fail": false])
        await MainActor.run {
            XCUIDevice.shared.orientation = .portrait
            addUIInterruptionMonitor(withDescription: "permissions") { alert in
                for title in ["Allow While Using App", "Tillåt när appen används", "Allow", "Tillåt", "OK"] where alert.buttons[title].exists {
                    alert.buttons[title].tap()
                    return true
                }
                return false
            }
        }
    }

    @MainActor private func launch(_ screen: String, server: String? = nil, _ more: [String] = []) {
        app = XCUIApplication()
        app.launchArguments = ["-server", server ?? self.server, "-startAt", screen, "-mute", "YES"] + more
        app.launch()
    }

    private func call(_ path: String, _ body: [String: Any]? = nil) async throws -> [String: Any] {
        var request = URLRequest(url: URL(string: server + path)!)
        if let body {
            request.httpMethod = "POST"
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
        }
        let (data, _) = try await URLSession.shared.data(for: request)
        return try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
    }

    /// Counted after a pause, because workouts left by an earlier test are sent at the start.
    private func uploads() async throws -> Int {
        try await Task.sleep(for: .seconds(2))
        return try await call("/test/state")["uploads"] as? Int ?? -1
    }

    /// Compose puts labels on different element types, so match any of them.
    @MainActor private func text(_ part: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@ OR value CONTAINS %@", part, part)).firstMatch
    }

    @MainActor private func button(_ label: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", label)).firstMatch
    }

    @MainActor private func see(_ part: String, _ seconds: Double = 8, line: UInt = #line) {
        XCTAssert(text(part).waitForExistence(timeout: seconds), "can't see “\(part)”\n\(app.debugDescription)", line: line)
    }

    /// Scrolls down to it when it's below the visible part.
    @MainActor private func tap(_ label: String, line: UInt = #line) {
        for _ in 0..<8 where !button(label).isHittable {
            // Holding still at the end leaves no momentum: a tap on a page that still scrolls only stops it.
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.97, dy: 0.7))
                .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.97, dy: 0.3)),
                       withVelocity: .default, thenHoldForDuration: 0.4)
        }
        XCTAssert(button(label).isHittable, "can't reach “\(label)”\n\(app.debugDescription)", line: line)
        button(label).tap()
    }

    @MainActor private func gone(_ element: XCUIElement, _ seconds: Double = 5, line: UInt = #line) {
        XCTAssert(element.waitForNonExistence(timeout: seconds), "still there: \(element)", line: line)
    }

    @MainActor private func picture(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    @MainActor private var field: XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "elementType IN %@", [
            XCUIElement.ElementType.textField.rawValue, XCUIElement.ElementType.textView.rawValue,
        ])).firstMatch
    }

    @MainActor private func type(_ words: String) {
        XCTAssert(field.waitForExistence(timeout: 8), app.debugDescription)
        field.tap()
        XCTAssert(app.keyboards.firstMatch.waitForExistence(timeout: 5), "no keyboard")
        app.typeText(words)
    }

    // MARK: chat

    @MainActor func testKeyboardCanBeClosedAndTheDraftSurvivesSwitchingTabs() {
        launch("Coach")
        see("Ask about a session")
        type("half a thought")
        picture("typing")
        button("Done").tap()
        gone(app.keyboards.firstMatch)
        button("Home").tap()
        see("Training")
        button("Coach").tap()
        see("half a thought")
        // Tapping the conversation closes it as well.
        field.tap()
        XCTAssert(app.keyboards.firstMatch.waitForExistence(timeout: 5))
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.3)).tap()
        gone(app.keyboards.firstMatch)
        button("More").tap()
        see("Speak Swedish")
    }

    @MainActor func testAMessageGetsAReplyWhileSwitchingTabs() {
        launch("Coach")
        see("Ask about a session")
        type("How was Monday? 🎿")
        button("Send").tap()
        gone(app.keyboards.firstMatch)
        see("How was Monday?")
        for tab in ["Home", "More", "Coach", "Home", "Coach"] { button(tab).tap() }
        see("Easy day", 15)
        gone(text("Thinking"))
        picture("reply")
        app.swipeDown(); app.swipeUp()
        button("Clear").tap()
        see("Clear the conversation?")
        button("Cancel").tap()
        see("Easy day")
    }

    @MainActor func testAFailedMessageComesBack() async throws {
        launch("Coach")
        see("Ask about a session")
        _ = try await call("/test/fail", ["on": true])
        type("Do not lose me")
        button("Send").tap()
        see("Do not lose me", 20)
        picture("failed message")
        button("Home").tap()
        button("Coach").tap()
        see("Do not lose me")
    }

    // MARK: workout

    /// Walks north at 10 m/s until the returned task is cancelled.
    @MainActor private func move() -> Task<Void, Error> {
        Task { @MainActor in
            for second in 0... {
                try Task.checkCancellation()
                XCUIDevice.shared.location = XCUILocation(location: CLLocation(
                    coordinate: CLLocationCoordinate2D(latitude: 59 + Double(second) * 10 / 111_195, longitude: 18),
                    altitude: 20, horizontalAccuracy: 5, verticalAccuracy: 5, course: 0, speed: 10, timestamp: .now))
                try await Task.sleep(for: .seconds(1))
            }
        }
    }

    /// Unlike `see`, this lets `move` run while waiting.
    @MainActor private func seeWhileMoving(_ part: String, _ seconds: Int, line: UInt = #line) async throws {
        for _ in 0..<seconds {
            if text(part).exists { return }
            try await Task.sleep(for: .seconds(1))
        }
        XCTFail("can't see “\(part)”\n\(app.debugDescription)", line: line)
    }

    @MainActor func testAPlannedWorkoutFromStartToUpload() async throws {
        launch("Home", ["-heartRate", "172"])
        see("Today")
        picture("home")
        let before = try await uploads()
        see("Heart rate: 172 bpm")
        tap("START")
        app.tap() // answers a permission question, if there is one
        see("Warm up")
        see("172")
        see("PAUSE")
        XCTAssertFalse(button("Home").exists, "tabs must be hidden during a workout")
        see("1 of 3")
        let movement = move()
        defer { movement.cancel() }
        try await seeWhileMoving("EASE OFF", 120) // 172 is above the target
        try await seeWhileMoving("2 of 3", 120)
        picture("live")
        button("PAUSE").tap()
        see("PAUSED")
        XCTAssertFalse(button("LAP").isEnabled)
        button("RESUME").tap()
        button("LAP").tap()
        XCUIDevice.shared.press(.home)
        try await Task.sleep(for: .seconds(3))
        app.activate()
        see("172")
        button("FINISH").tap()
        see("Finish the workout?")
        picture("finish")
        button("Keep going").tap()
        gone(text("Finish the workout?"))
        button("FINISH").tap()
        button("Save").tap()
        see("Uploaded to your coach")
        see("bpm")
        picture("summary")
        let after = try await uploads()
        XCTAssertEqual(after, before + 1)
        button("7").tap()
        type("Heavy snow\n")
        gone(app.keyboards.firstMatch)
        picture("felt")
        button("Close").tap()
        see("No session planned yet") // it's done, so it isn't offered again
        try await Task.sleep(for: .seconds(3))
        let state = try await call("/test/state")
        XCTAssertEqual(state["effort"] as? [Int], [7])
        let events = Set(state["events"] as? [String] ?? [])
        for event in ["start", "step", "say", "pause", "resume", "lap", "finish", "felt", "hr", "gps"] {
            XCTAssert(events.contains(event), "\(event) isn't in the recording: \(events)")
        }
        // It stays in More, and can be opened and sent again.
        button("More").tap()
        see("Recorded workouts")
        see("· uploaded")
        picture("recorded")
        text("Classic ski ·").tap()
        see("Heavy snow")
        button("Upload again").tap()
        see("Uploaded to your coach")
        button("Close").tap()
        see("Recorded workouts")
    }

    @MainActor func testTheCoachPlansToday() async throws {
        _ = try await call("/test/reset", ["planned": false])
        launch("Home")
        see("No session planned yet")
        picture("unplanned")
        tap("Plan my next session")
        see("Plan my next session. Look at")
        see("Easy day", 15)
        try await Task.sleep(for: .seconds(6)) // the reply finishes
        button("Home").tap()
        see("Tomorrow", 15)
        gone(text("No session planned yet"))
    }

    @MainActor func testAnExtraSessionIsPlannedByTheCoach() {
        launch("Home")
        tap("Plan: Run")
        see("Plan a run. I want to train now")
        see("Easy day", 15)
    }

    @MainActor func testSkiCalibration() {
        launch("Home")
        see("Synced ")
        tap("Teach it my ski technique")
        app.tap()
        see("Get ready for double poling")
        see("1 of 20")
        see("Find a flat stretch")
        picture("calibration")
        see("2 of 20", 70)
        button("FINISH").tap()
        button("Discard").tap()
        see("Synced ")
    }

    @MainActor func testAWorkoutSurvivesTheAppBeingClosed() async throws {
        launch("Home")
        see("Synced ")
        let before = try await uploads()
        tap("Run")
        app.tap()
        see("LAP")
        try await Task.sleep(for: .seconds(33)) // saved every 30 s
        app.terminate()
        launch("Home")
        see("Synced ")
        let after = try await uploads()
        XCTAssertEqual(after, before + 1)
    }

    @MainActor func testADiscardedWorkoutIsNotUploaded() async throws {
        launch("Home")
        see("Synced ")
        let before = try await uploads()
        tap("Run")
        app.tap()
        see("LAP")
        button("FINISH").tap()
        button("Discard").tap()
        see("Training")
        let after = try await uploads()
        XCTAssertEqual(after, before)
    }

    @MainActor func testAWorkoutWithoutAServerIsKept() {
        launch("Home", server: "")
        see("Add your server")
        tap("Classic ski")
        app.tap()
        see("LAP")
        button("LAP").tap()
        button("FINISH").tap()
        button("Save").tap()
        see("Saved on the phone")
        button("Close").tap()
        see("Add your server")
        button("More").tap()
        see("not uploaded")
        // Connecting later sends it.
        launch("More")
        see("· uploaded", 15)
        gone(text("not uploaded"), 15) // the full recording goes last
    }

    @MainActor func testAnAnalysisIsReadAloud() {
        launch("Home")
        see("How it went")
        text("Steady, but the climbs got too hard").tap()
        see("Partly to plan")
        see("Same pace at a lower heart rate")
        picture("analysis")
        button("Read it to me").tap()
        see("Stop reading")
        button("Stop reading").tap()
        see("Read it to me")
        button("Read it to me").tap()
        see("Stop reading")
        see("Read it to me", 40) // by itself when it's done
        tap("Analyse it again")
        see("Your coach is looking at it")
        see("Partly to plan", 20)
        button("Back").tap()
        see("How it went")
    }

    @MainActor func testTheButtonsAreReachableWithTheLargestText() {
        launch("Home", ["-heartRate", "172", "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        see("Today")
        picture("large home")
        tap("START")
        app.tap()
        see("LAP")
        picture("large live")
        for name in ["LAP", "PAUSE", "FINISH"] {
            XCTAssert(button(name).isHittable, name)
            XCTAssert(app.frame.contains(button(name).frame), "\(name) is outside the screen")
        }
        button("FINISH").tap()
        picture("large finish")
        XCTAssert(button("Discard").isHittable)
        button("Discard").tap()
    }

    // MARK: connection

    @MainActor func testAnUnreachableServerIsExplained() {
        launch("Home", server: "http://localhost:1")
        see("Can't reach your coach")
        XCTAssertFalse(text("No plan yet").exists, "must not claim there is no plan")
        picture("offline")
        button("Coach").tap()
        see("Couldn't load the conversation")
        button("Try again").tap()
        see("Couldn't load the conversation")
    }

    @MainActor func testStrangeAddressesDoNotCrash() {
        launch("More", server: "")
        for address in ["http://", "å ä ö", "::::", "http://[", "ftp://x"] {
            type(address + "\n")
            gone(app.keyboards.firstMatch)
            XCTAssertEqual(app.state, .runningForeground, address)
            see("Can't reach your coach", 20)
            field.tap()
            field.press(forDuration: 1.2)
            let all = app.menuItems.matching(NSPredicate(format: "label IN %@", ["Select All", "Markera allt"])).firstMatch
            if all.waitForExistence(timeout: 2) { all.tap() }
            app.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 30))
        }
        picture("addresses")
    }

    @MainActor func testMoreScreen() {
        launch("More")
        see("Recorded workouts")
        for _ in 0..<4 where !button("Sync now").exists || !button("Sync now").isHittable { app.swipeUp(velocity: .slow) }
        sleep(1) // a tap on a moving page only stops it
        button("Use Strava MCP").tap()
        see("Use Strava API")
        button("Sync now").tap()
        see("Synced 12 activities")
        picture("more")
    }
}
