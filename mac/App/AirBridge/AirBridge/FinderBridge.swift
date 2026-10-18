import Foundation

/// Shared between the main app and the Finder Sync extension.
/// Add this file to BOTH targets (File inspector > Target Membership).
///
/// The app publishes the name of the connected phone. The extension reads it every time the
/// user right-clicks, and only shows "Send via AirBridge" when there is one.
/// A send request travels as: extension writes the path + time here, then pings the app.
/// The path never travels in a URL, so a web page or another app cannot ask AirBridge to send a file.
enum FinderBridge {

    /// CHANGE THIS to your own App Group id (enable "App Groups" for BOTH targets in Signing & Capabilities).
    /// On macOS the id should start with your Team ID, e.g. "ABCDE12345.group.com.jaingopal.airbridge".
    static let groupID = "TEAMID.group.com.jaingopal.airbridge"

    static let requestNotification = Notification.Name("com.jaingopal.airbridge.finder-send-request")

    private static let nameKey = "finder.connectedName"
    private static let pathKey = "finder.requestPath"
    private static let timeKey = "finder.requestTime"

    private static var defaults: UserDefaults? { UserDefaults(suiteName: groupID) }

    // MARK: Main app side

    /// nil = no phone connected and ready (the Finder item disappears).
    static func publish(connectedName: String?) {
        if let name = connectedName {
            defaults?.set(name, forKey: nameKey)
        } else {
            defaults?.removeObject(forKey: nameKey)
        }
    }

    /// Returns the requested file, once, and only if the request is fresh.
    static func takeRequest(maxAge: TimeInterval = 15) -> URL? {
        guard let d = defaults, let path = d.string(forKey: pathKey) else { return nil }
        let time = d.double(forKey: timeKey)
        d.removeObject(forKey: pathKey)
        d.removeObject(forKey: timeKey)
        guard Date().timeIntervalSince1970 - time <= maxAge else { return nil }
        return URL(fileURLWithPath: path)
    }

    // MARK: Finder extension side

    static func connectedName() -> String? {
        defaults?.string(forKey: nameKey)
    }

    static func submit(path: String) {
        defaults?.set(path, forKey: pathKey)
        defaults?.set(Date().timeIntervalSince1970, forKey: timeKey)
        DistributedNotificationCenter.default().post(
            name: requestNotification, object: nil, userInfo: nil, deliverImmediately: true
        )
    }
}
