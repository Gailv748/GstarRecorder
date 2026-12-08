import SwiftUI

@main
struct GstarRecorderApp: App {
    @StateObject private var store = RecordingStore()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(store)
        }
    }
}
