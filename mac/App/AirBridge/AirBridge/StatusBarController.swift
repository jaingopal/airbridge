import SwiftUI
import AppKit
import Combine

// MARK: - The menu bar item and its pop-up

/// An NSPopover with `.transient` behaviour closes when you click inside our own app. Clicks in other
/// apps, switching desktops (Spaces) and Cmd-Tab never reach us as clicks, so they are watched
/// separately. Whenever the user leaves, the pop-up is CLOSED (not just hidden), so it cannot
/// reappear later, and scanning stops.
final class StatusBarController: NSObject, NSPopoverDelegate {
    private let client: GattClient
    private let statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    private let popover = NSPopover()
    private var cancellables = Set<AnyCancellable>()
    private var observers: [NSObjectProtocol] = []
    private var clickMonitor: Any?

    init(client: GattClient, openMainWindow: @escaping () -> Void) {
        self.client = client
        super.init()

        popover.behavior = .transient
        popover.delegate = self

        let host = NSHostingController(rootView: MenuBarView(openMainWindow: { [weak self] in
            self?.closePopover()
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

        // Leaving the app (another app comes to the front, Cmd-Tab) closes the pop-up.
        observers.append(NotificationCenter.default.addObserver(
            forName: NSApplication.didResignActiveNotification, object: nil, queue: .main
        ) { [weak self] _ in self?.closePopover() })

        // Switching to another desktop (Space) closes it too.
        observers.append(NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.activeSpaceDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in self?.closePopover() })
    }

    deinit {
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        removeClickMonitor()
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
            closePopover()
        } else if let button = statusItem.button {
            NSApp.activate(ignoringOtherApps: true)
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
            popover.contentViewController?.view.window?.makeKey()
        }
    }

    /// Closes the pop-up for good and ends "the menu is being looked at".
    private func closePopover() {
        if popover.isShown { popover.close() }
        client.menuOpen = false
        removeClickMonitor()
    }

    private func removeClickMonitor() {
        if let monitor = clickMonitor {
            NSEvent.removeMonitor(monitor)
            clickMonitor = nil
        }
    }

    func popoverDidShow(_ notification: Notification) {
        client.menuOpen = true
        // Clicks in OTHER apps or on the desktop never reach us, so listen for them globally.
        removeClickMonitor()
        clickMonitor = NSEvent.addGlobalMonitorForEvents(
            matching: [.leftMouseDown, .rightMouseDown, .otherMouseDown]
        ) { [weak self] _ in self?.closePopover() }
    }

    func popoverDidClose(_ notification: Notification) {
        client.menuOpen = false
        removeClickMonitor()
    }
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
