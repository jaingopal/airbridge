import SwiftUI
import AppKit
import Combine

// MARK: - The menu bar item and its pop-up

/// Replaces SwiftUI's MenuBarExtra. An NSPopover with `.transient` behaviour closes by itself the
/// moment the user clicks anywhere else (another app, the desktop, the menu bar), and it tells us
/// exactly when it opened and closed. That is what decides when scanning runs.
final class StatusBarController: NSObject, NSPopoverDelegate {
    private let client: GattClient
    private let statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    private let popover = NSPopover()
    private var cancellables = Set<AnyCancellable>()

    init(client: GattClient, openMainWindow: @escaping () -> Void) {
        self.client = client
        super.init()

        popover.behavior = .transient
        popover.delegate = self

        let host = NSHostingController(rootView: MenuBarView(openMainWindow: { [weak self] in
            self?.popover.performClose(nil)
            openMainWindow()
        }))
        host.sizingOptions = [.preferredContentSize]       // the pop-up follows the size of its content
        popover.contentViewController = host

        if let button = statusItem.button {
            button.target = self
            button.action = #selector(togglePopover(_:))
        }
        updateIcon()

        // Keep the icon in step with the state.
        client.$isScanning
            .combineLatest(client.$connectedID, client.$linkActive)
            .receive(on: DispatchQueue.main)               // read the values after they have changed
            .sink { [weak self] _, _, _ in self?.updateIcon() }
            .store(in: &cancellables)
    }

    private func updateIcon() {
        let name: String
        if client.linkActive {
            name = "arrow.left.arrow.right.circle.fill"
        } else if client.connectedID != nil {
            name = "antenna.radiowaves.left.and.right.circle.fill"
        } else {
            name = client.isScanning ? "antenna.radiowaves.left.and.right"
                                     : "antenna.radiowaves.left.and.right.slash"
        }
        let image = NSImage(systemSymbolName: name, accessibilityDescription: "AirBridge")
        image?.isTemplate = true
        statusItem.button?.image = image
    }

    @objc private func togglePopover(_ sender: Any?) {
        if popover.isShown {
            popover.performClose(sender)
        } else if let button = statusItem.button {
            NSApp.activate(ignoringOtherApps: true)
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
            popover.contentViewController?.view.window?.makeKey()
        }
    }

    // The exact signals for "the menu is being looked at".
    func popoverDidShow(_ notification: Notification) { client.menuOpen = true }
    func popoverDidClose(_ notification: Notification) { client.menuOpen = false }
}

// MARK: - The normal window

/// Creates the window on demand. Closing it keeps the app running in the menu bar.
final class MainWindowController: NSObject, NSWindowDelegate {
    private let client: GattClient
    private var window: NSWindow?

    init(client: GattClient) {
        self.client = client
        super.init()
    }

    func show() {
        if window == nil {
            let host = NSHostingController(rootView: ContentView())
            let w = NSWindow(contentViewController: host)
            w.title = "AirBridge"
            w.styleMask = [.titled, .closable, .miniaturizable, .resizable]
            w.setContentSize(NSSize(width: 680, height: 640))
            w.isReleasedWhenClosed = false
            w.delegate = self
            w.center()
            window = w
        }
        if let w = window, w.isMiniaturized { w.deminiaturize(nil) }
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
    }

    // "In use" = this window is the key window. Switching to another app or the desktop ends it.
    func windowDidBecomeKey(_ notification: Notification) { client.mainWindowActive = true }
    func windowDidResignKey(_ notification: Notification) { client.mainWindowActive = false }
    func windowWillClose(_ notification: Notification) { client.mainWindowActive = false }
}
