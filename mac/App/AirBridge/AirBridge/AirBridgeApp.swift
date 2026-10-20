import SwiftUI
import Combine
import ServiceManagement

// IMPORTANT: delete the old `@main` App struct in your project. This file replaces it.
// Needs macOS 13 or newer.
// Info.plist: "Application is agent (UIElement)" = YES  (no Dock icon).

@main
struct AirBridgeApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        // No SwiftUI windows: the menu bar item and the window are created by the app delegate,
        // which gives exact control over when they open and close.
        Settings { EmptyView() }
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
    private var statusBar: StatusBarController?
    private var mainWindow: MainWindowController?
    
    /// Called by the macOS Services menu (see NSServices in Info.plist).
    @objc func sendSelectedText(_ pboard: NSPasteboard, userData: String,
                                error: AutoreleasingUnsafeMutablePointer<NSString>) {
        guard let text = pboard.string(forType: .string) else {
            error.pointee = "No text selected." as NSString
            return
        }
        if let problem = GattClient.shared.sendClipboardText(text) {
            error.pointee = problem as NSString        // macOS shows this as an alert
        }
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.appearance = NSAppearance(named: .darkAqua)
        NSApp.setActivationPolicy(.accessory)          // menu bar only, no Dock icon

        // Touching `shared` starts Bluetooth right away, even if no window is ever opened.
        let client = GattClient.shared

        // Incoming offers and the sender's security code appear in their own small panel.
        offerPanel = OfferPanelController(client: client)

        let window = MainWindowController(client: client)
        mainWindow = window
        statusBar = StatusBarController(client: client, openMainWindow: { window.show() })

        // Start at login: switched on once, on the very first run. The user can turn it off in the menu.
        if !UserDefaults.standard.bool(forKey: "login_item_initialized") {
            UserDefaults.standard.set(true, forKey: "login_item_initialized")
            try? LaunchAtLogin.set(true)
        }

        // ---- Finder integration (no App Group needed) ----

        client.$peerHello
            .combineLatest(client.$connectedName)
            .sink { hello, name in
                FinderBridge.publish(connectedName: hello ? name : nil)
            }
            .store(in: &cancellables)

        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(finderQuery(_:)),
            name: FinderBridge.queryNotification, object: nil,
            suspensionBehavior: .deliverImmediately
        )
        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(finderSend(_:)),
            name: FinderBridge.sendNotification, object: nil,
            suspensionBehavior: .deliverImmediately
        )
        NSApp.servicesProvider = self
    }

    @objc private func finderQuery(_ note: Notification) {
        let client = GattClient.shared
        FinderBridge.publish(connectedName: client.peerHello ? client.connectedName : nil)
    }

    @objc private func finderSend(_ note: Notification) {
        guard let json = note.object as? String else { return }
        let urls = FinderBridge.decode(json).filter { !$0.isEmpty }.map { URL(fileURLWithPath: $0) }
        guard !urls.isEmpty else { return }
        GattClient.shared.offerFromFinder(urls)
    }

    // Closing the window must not quit the app.
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func applicationWillTerminate(_ notification: Notification) {
        FinderBridge.publish(connectedName: nil)
        GattClient.shared.prepareToQuit()
    }
}
