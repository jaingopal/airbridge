import Cocoa
import FinderSync

/// Goes in the Finder Sync Extension target (NOT the main app target).
/// The target also needs FinderBridge.swift (add it to both targets).
///
/// The menu item is built every time the user right-clicks, so it is only there while a phone is
/// connected, only for exactly one selected file (one file per session in the protocol), and only
/// while the main app is running.
class FinderSync: FIFinderSync {

    /// Name of the connected phone, as last announced by the app. nil = none.
    private var connectedName: String?

    override init() {
        super.init()
        // Watch everything, so the item can appear for any file.
        FIFinderSyncController.default().directoryURLs = [URL(fileURLWithPath: "/")]

        // The app announces its state whenever it changes. Ask once so we know it from the start.
        DistributedNotificationCenter.default().addObserver(
            self,
            selector: #selector(stateChanged(_:)),
            name: FinderBridge.stateNotification,
            object: nil,
            suspensionBehavior: .deliverImmediately
        )
        FinderBridge.requestState()
    }

    @objc private func stateChanged(_ note: Notification) {
        let name = note.object as? String ?? ""
        connectedName = name.isEmpty ? nil : name
    }

    /// The extension's bundle id is "<app id>.<extension name>", so the app's id is that without the last part.
    private var mainAppBundleID: String? {
        guard let id = Bundle.main.bundleIdentifier else { return nil }
        let parts = id.split(separator: ".")
        return parts.count > 1 ? parts.dropLast().joined(separator: ".") : nil
    }

    private var mainAppRunning: Bool {
        guard let id = mainAppBundleID else { return false }
        return !NSRunningApplication.runningApplications(withBundleIdentifier: id).isEmpty
    }

    override func menu(for menuKind: FIMenuKind) -> NSMenu? {
        guard menuKind == .contextualMenuForItems else { return nil }

        // The app is not running: whatever we remembered is out of date.
        guard mainAppRunning else { connectedName = nil; return nil }

        // No phone connected: no menu item at all. Ask again, so the next right-click is right.
        guard let name = connectedName else {
            FinderBridge.requestState()
            return nil
        }

        // Exactly one item, and not a folder.
        guard let selected = FIFinderSyncController.default().selectedItemURLs(),
              !selected.isEmpty, selected.count <= 10 else { return nil }
        for url in selected {
            var isDirectory: ObjCBool = false
            if FileManager.default.fileExists(atPath: url.path, isDirectory: &isDirectory), isDirectory.boolValue {
                return nil
            }
        }

        let title = selected.count == 1
            ? "Send via AirBridge to \(name)"
            : "Send \(selected.count) files via AirBridge to \(name)"
        let menu = NSMenu(title: "")
        let item = NSMenuItem(title: title, action: #selector(sendViaAirBridge(_:)), keyEquivalent: "")
        item.target = self
        menu.addItem(item)
        return menu
    }

    @objc func sendViaAirBridge(_ sender: AnyObject?) {
        guard let urls = FIFinderSyncController.default().selectedItemURLs(), !urls.isEmpty else { return }
        FinderBridge.submit(paths: urls.map { $0.path })
    }
}
