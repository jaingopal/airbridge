//
//  FinderBridge.swift
//  AirBridge
//
//  Created by Gopal Jain on 19/10/26.
//


import Foundation

/// Shared between the main app and the Finder Sync extension (add this file to BOTH targets).
/// NO App Group needed, so it works with a free Apple account.
///
/// Everything travels as system-wide notifications whose `object` is a plain string:
///   state   app -> extension   object = name of the connected phone, or "" when none
///   query   extension -> app   "please announce the current state again"
///   send    extension -> app   object = path of the file to send
///
/// The app re-checks everything before sending, and the phone's user still has to accept
/// (and compare the security code), so a stray notification cannot send anything on its own.
enum FinderBridge {

    static let stateNotification = Notification.Name("com.jaingopal.airbridge.state")
    static let queryNotification = Notification.Name("com.jaingopal.airbridge.query")
    static let sendNotification  = Notification.Name("com.jaingopal.airbridge.send")

    // MARK: Main app side

    /// nil = no phone connected and ready (the Finder item disappears).
    static func publish(connectedName: String?) {
        post(stateNotification, object: connectedName ?? "")
    }

    // MARK: Finder extension side

    static func requestState() {
        post(queryNotification, object: nil)
    }

    static func submit(path: String) {
        post(sendNotification, object: path)
    }

    private static func post(_ name: Notification.Name, object: String?) {
        DistributedNotificationCenter.default().postNotificationName(
            name, object: object, userInfo: nil, deliverImmediately: true
        )
    }
}
