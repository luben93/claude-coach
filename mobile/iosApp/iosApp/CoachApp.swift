import SharedUI
import SwiftUI

@main
struct CoachApp: App {
    @State private var sensors = WorkoutSensors()

    var body: some Scene {
        WindowGroup {
            ComposeView(sensors: sensors).ignoresSafeArea()
        }
    }
}

struct ComposeView: UIViewControllerRepresentable {
    let sensors: WorkoutSensors

    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.mainViewController(device: sensors)
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}
