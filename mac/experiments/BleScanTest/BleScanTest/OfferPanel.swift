import SwiftUI
import AppKit
import Combine

/// The dialogs for incoming files and security codes. They live in their own panel, so they
/// are visible even when the main window is closed (the app runs in the menu bar).
///
///  - Phone sends to the Mac:  "Incoming file" (Accept / Decline), then "Security code" (Accept / Decline).
///  - Mac sends to the phone:  "Security code" with no buttons. It closes by itself when the phone answers.
struct OfferPanelView: View {
    @ObservedObject var client: GattClient
    @State private var codeStep = false

    var body: some View {
        VStack(spacing: 14) {
            if let offer = client.incomingOffer {
                if !codeStep {
                    Text("Incoming file").font(.headline)
                    Text("\(offer.peerName) wants to send")
                        .foregroundStyle(.secondary)
                    Text(offer.fileName)
                        .font(.system(.body, design: .monospaced))
                        .lineLimit(3)
                        .multilineTextAlignment(.center)
                    Text(ByteCountFormatter.string(fromByteCount: offer.fileSize, countStyle: .file))
                        .foregroundStyle(.secondary)
                    HStack {
                        Button("Decline") { client.respond(accept: false) }
                            .keyboardShortcut(.cancelAction)
                        Button("Accept") { codeStep = true }          // only moves on to the code check
                    }
                } else {
                    Text("SECURITY CODE").font(.headline)
                    Text(offer.code)
                        .font(.system(size: 40, weight: .bold, design: .monospaced))
                    Text("Accept only if the phone shows the same code.")
                        .multilineTextAlignment(.center)
                        .foregroundStyle(.secondary)
                    HStack {
                        Button("Decline") { codeStep = false; client.respond(accept: false) }
                            .keyboardShortcut(.cancelAction)
                        Button("Accept") { codeStep = false; client.respond(accept: true) }   // the real accept
                    }
                }
            } else if let code = client.senderCode {
                Text("SECURITY CODE").font(.headline)
                Text(code)
                    .font(.system(size: 40, weight: .bold, design: .monospaced))
                Text("The phone must show the same code.\nWaiting for the phone to accept or decline...")
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.secondary)
                ProgressView().controlSize(.small)
            }
        }
        .padding(24)
        .frame(width: 360)
        .onReceive(client.$incomingOffer) { offer in
            if offer == nil { codeStep = false }       // offer cancelled, expired or answered
        }
    }
}

final class OfferPanelController {
    private let client: GattClient
    private var panel: NSPanel?
    private var cancellables = Set<AnyCancellable>()

    init(client: GattClient) {
        self.client = client
        client.$incomingOffer
            .combineLatest(client.$senderCode)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] offer, code in
                if offer != nil || code != nil {
                    self?.show(activate: offer != nil)     // an incoming file needs attention, so come to the front
                } else {
                    self?.hide()
                }
            }
            .store(in: &cancellables)
    }

    private func show(activate: Bool) {
        if panel == nil {
            let p = NSPanel(
                contentRect: NSRect(x: 0, y: 0, width: 380, height: 220),
                styleMask: [.titled, .utilityWindow],        // no close button: it closes when the offer ends
                backing: .buffered,
                defer: false
            )
            p.title = "AirBridge"
            p.isFloatingPanel = true
            p.level = .floating
            p.hidesOnDeactivate = false
            p.isReleasedWhenClosed = false

            let host = NSHostingController(rootView: OfferPanelView(client: client))
            host.sizingOptions = [.preferredContentSize]     // macOS 13+: the panel follows the content size
            p.contentViewController = host
            p.center()
            panel = p
        }
        if activate { NSApp.activate(ignoringOtherApps: true) }
        panel?.orderFrontRegardless()
    }

    private func hide() {
        panel?.orderOut(nil)
    }
}
