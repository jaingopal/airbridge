import SwiftUI
import AppKit
import Combine

// MARK: - The menu bar item and its pop-up

/// The pop-up is closed by US (behavior .applicationDefined), not by macOS, so that clicking the
/// menu bar icon a second time simply closes it. It closes when:
///   - the icon is clicked again
///   - you click anywhere else (another app, the desktop, or our own windows)
///   - another app comes to the front, or you switch desktops (Spaces)
final class StatusBarController: NSObject, NSPopoverDelegate {
    private let client: GattClient
    private let statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    private let popover = NSPopover()
    private var cancellables = Set<AnyCancellable>()
    private var observers: [NSObjectProtocol] = []
    private var globalMonitor: Any?
    private var localMonitor: Any?

    init(client: GattClient, openMainWindow: @escaping () -> Void) {
        self.client = client
        super.init()

        popover.behavior = .applicationDefined          // we decide when it closes
        popover.delegate = self

        let host = NSHostingController(rootView: MenuBarView(openMainWindow: { [weak self] in
            self?.closePopover()
            openMainWindow()
        }))
        host.sizingOptions = [.preferredContentSize]
        popover.contentViewController = host

        if let button = statusItem.button {
            button.target = self
            button.action = #selector(togglePopover(_:))
        }
        updateIcon()

        client.$isScanning
            .combineLatest(client.$connectedID, client.$linkActive)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _, _, _ in self?.updateIcon() }
            .store(in: &cancellables)
        
        client.$peerHello
            .combineLatest(client.$connectingID)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _, _ in self?.updateIcon() }
            .store(in: &cancellables)

        observers.append(NotificationCenter.default.addObserver(
            forName: NSApplication.didResignActiveNotification, object: nil, queue: .main
        ) { [weak self] _ in self?.closePopover() })

        observers.append(NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.activeSpaceDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in self?.closePopover() })
    }

    deinit {
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        removeClickMonitors()
        stopSpinning()
    }

    private func updateIcon() {
        if isWaiting { startSpinning(); return }
        stopSpinning()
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

    private var previousApp: NSRunningApplication?

    @objc private func togglePopover(_ sender: Any?) {
        if popover.isShown {
            closePopover()
            // Give focus back to whatever was in front before we opened.
            previousApp?.activate(options: [])
            previousApp = nil
            return
        }
        guard let button = statusItem.button else { return }

        let front = NSWorkspace.shared.frontmostApplication
        previousApp = (front?.processIdentifier == ProcessInfo.processInfo.processIdentifier) ? nil : front

        NSApp.activate(ignoringOtherApps: true)
        popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        popover.contentViewController?.view.window?.makeKey()
    }

    /// Closes the pop-up for good and ends "the menu is being looked at".
    private func closePopover() {
        if popover.isShown { popover.close() }
        client.menuOpen = false
        removeClickMonitors()
    }

    private func removeClickMonitors() {
        if let m = globalMonitor { NSEvent.removeMonitor(m); globalMonitor = nil }
        if let m = localMonitor { NSEvent.removeMonitor(m); localMonitor = nil }
    }

    func popoverDidShow(_ notification: Notification) {
        client.menuOpen = true
        removeClickMonitors()

        // Clicks in OTHER apps or on the desktop never reach us, so listen for them globally.
        globalMonitor = NSEvent.addGlobalMonitorForEvents(
            matching: [.leftMouseDown, .rightMouseDown, .otherMouseDown]
        ) { [weak self] _ in self?.closePopover() }

        // Clicks inside OUR OWN other windows (main window, panel) close it too.
        // Clicks on the pop-up itself and on the menu bar icon are left alone.
        localMonitor = NSEvent.addLocalMonitorForEvents(
            matching: [.leftMouseDown, .rightMouseDown, .otherMouseDown]
        ) { [weak self] event in
            guard let self = self else { return event }
            let popupWindow = self.popover.contentViewController?.view.window
            let iconWindow = self.statusItem.button?.window
            if event.window != popupWindow && event.window != iconWindow {
                self.closePopover()
            }
            return event
        }
    }

    func popoverDidClose(_ notification: Notification) {
        client.menuOpen = false
        removeClickMonitors()
        // previousApp is consumed in togglePopover; drop it for other close paths
        if !popover.isShown { DispatchQueue.main.async { [weak self] in self?.previousApp = nil } }
    }
    
    private var spinTimer: Timer?
    private var spinAngle: CGFloat = 0

    /// Connecting, or connected but the phone has not accepted yet.
    private var isWaiting: Bool {
        client.connectingID != nil || (client.connectedID != nil && !client.peerHello)
    }

    private func startSpinning() {
        guard spinTimer == nil else { return }
        let t = Timer(timeInterval: 0.08, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            self.spinAngle = (self.spinAngle - 30).truncatingRemainder(dividingBy: 360)
            self.statusItem.button?.image = self.rotatedSymbol("arrow.triangle.2.circlepath", angle: self.spinAngle)
        }
        RunLoop.main.add(t, forMode: .common)
        spinTimer = t
        t.fire()
    }

    private func stopSpinning() { spinTimer?.invalidate(); spinTimer = nil }

    private func rotatedSymbol(_ name: String, angle: CGFloat) -> NSImage? {
        guard let base = NSImage(systemSymbolName: name, accessibilityDescription: "AirBridge") else { return nil }
        let image = NSImage(size: NSSize(width: 18, height: 18), flipped: false) { rect in
            let t = NSAffineTransform()
            t.translateX(by: rect.midX, yBy: rect.midY)
            t.rotate(byDegrees: angle)
            t.translateX(by: -rect.midX, yBy: -rect.midY)
            t.concat()
            base.draw(in: rect.insetBy(dx: 1, dy: 1))
            return true
        }
        image.isTemplate = true
        return image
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
            w.setContentSize(NSSize(width: 680, height: 700))
            w.titlebarAppearsTransparent = true
            w.backgroundColor = Theme.bgNS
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
    func windowDidResignKey(_ notification: Notification) {
        client.mainWindowActive = false
        window?.orderOut(nil)        // hide it; reopen from the menu bar
    }
    func windowWillClose(_ notification: Notification) { client.mainWindowActive = false }
}
