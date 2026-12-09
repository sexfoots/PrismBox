import SwiftUI

@main
struct PrismBoxApp: App {
    @StateObject private var viewModel = TunnelViewModel()

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(viewModel)
                .onOpenURL { incomingURL in
                    viewModel.handleIncomingURL(incomingURL)
                }
        }
    }
}
