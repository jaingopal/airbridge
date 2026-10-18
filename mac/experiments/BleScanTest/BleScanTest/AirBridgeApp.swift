import SwiftUI
import Combine
import ServiceManagement

// IMPORTANT: delete the old `@main` App struct in your project. This file replaces it.
// Needs macOS 13 or newer (MenuBarExtra, Window, SMAppService).
// Info.plist: add  "Application is agent (UIElement)" = YES  so there is no Dock icon.

@main
struct AirBridgeApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        // The normal window. It is hidden at launch and opened from the menu bar.
        Window("AirBridge", id: "main") {
            ContentView()
        }

        // The menu bar item.
        MenuBarExtra {
            MenuBarView()
        } label: {
            MenuBarLabel()
        }
        .menuBarExtraStyle(.window)
    }
}

// MARK: - Launch at login

enum LaunchAtLogin {
    static var status: SMAppService.Status { SMAppService.mainApp.status }

    static func set(_ on: Bool) throws {
        if on {
            try SMAppService.mainApp.register()
        } else {
            try SMAppService.mainApp.unregister()
        }
    }
}

// MARK: - App delegate

final class AppDelegate: NSObject, NSApplicationDelegate {
    private var cancellables = Set<AnyCancellable>()
    private var offerPanel: OfferPanelController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Touching `shared` starts Bluetooth right away, even if no window is ever opened.
        let client = GattClient.shared

        // Incoming offers and the sender's security code appear in their own small panel,
        // so they are visible even when the main window is closed.
        offerPanel = OfferPanelController(client: client)

        // The app lives in the menu bar: close the main window that SwiftUI opens at launch.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
            NSApp.windows
                .filter { $0.canBecomeMain && $0.isVisible }
                .forEach { $0.close() }
        }

        // Start at login: switched on once, on the very first run. The user can turn it off in the menu.
        if !UserDefaults.standard.bool(forKey: "login_item_initialized") {
            UserDefaults.standard.set(true, forKey: "login_item_initialized")
            try? LaunchAtLogin.set(true)
        }

        // ---- Finder integration (no App Group needed) ----

        // Tell the Finder extension whenever a phone becomes connected and ready, or goes away,
        // so "Send via AirBridge" is only shown then.
        client.$peerHello
            .combineLatest(client.$connectedName)
            .sink { hello, name in
                FinderBridge.publish(connectedName: hello ? name : nil)
            }
            .store(in: &cancellables)

        // The extension asks for the current state when it starts or after a miss.
        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(finderQuery(_:)),
            name: FinderBridge.queryNotification, object: nil,
            suspensionBehavior: .deliverImmediately
        )
        // The extension asks us to send a file.
        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(finderSend(_:)),
            name: FinderBridge.sendNotification, object: nil,
            suspensionBehavior: .deliverImmediately
        )
    }

    @objc private func finderQuery(_ note: Notification) {
        let client = GattClient.shared
        FinderBridge.publish(connectedName: client.peerHello ? client.connectedName : nil)
    }

    @objc private func finderSend(_ note: Notification) {
        guard let path = note.object as? String, !path.isEmpty else { return }
        // offerFromFinder checks that it is a regular file, that a phone is connected and that we are not busy.
        GattClient.shared.offerFromFinder(URL(fileURLWithPath: path))
    }

    // Closing the window must not quit the app.
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func applicationWillTerminate(_ notification: Notification) {
        FinderBridge.publish(connectedName: nil)
        GattClient.shared.prepareToQuit()
    }
}
