import SwiftUI
import AppKit
import Combine

/// The dialogs for incoming files and security codes. They live in their own panel, so they
/// are visible even when the main window is closed (the app runs in the menu bar).
///
///  - Phone sends to the Mac:  "Incoming file" (Decline / Accept), then "Security code" (Decline / Accept).
///  - Mac sends to the phone:  "Security code" with a Cancel button. Closes by itself when the phone answers.
struct OfferPanelView: View {
    @ObservedObject var client: GattClient
    @State private var codeStep = false

    var body: some View {
        VStack(spacing: 18) {
            if let offer = client.incomingOffer {
                if !codeStep { incomingStep(offer) } else { codeStepView(offer) }
            } else if let code = client.senderCode {
                senderStep(code)
            }
        }
        .padding(28)
        .frame(width: 400)
        .background(Theme.bg)
        .onReceive(client.$incomingOffer) { offer in
            if offer == nil { codeStep = false }       // offer cancelled, expired or answered
        }
    }

    // ---------------------------------------------------------------- steps

    private func incomingStep(_ offer: IncomingOffer) -> some View {
        VStack(spacing: 18) {
            header(offer.files.count > 1 ? "INCOMING FILES" : "INCOMING FILE", offer.peerName)

            VStack(spacing: 8) {
                ForEach(Array(offer.files.enumerated()), id: \.offset) { _, f in
                    fileRow(f.name, ByteCountFormatter.string(fromByteCount: f.size, countStyle: .file), bold: false)
                }
                if offer.files.count > 1 {
                    Divider().overlay(Theme.stroke)
                    fileRow("Total", ByteCountFormatter.string(fromByteCount: offer.totalSize, countStyle: .file), bold: true)
                }
            }
            .card()

            HStack(spacing: 12) {
                Button("Decline") { client.respond(accept: false) }
                    .buttonStyle(.pill(.danger))
                    .keyboardShortcut(.cancelAction)
                Button("Accept") { codeStep = true }          // only moves on to the code check
                    .buttonStyle(.pill(.primary))
            }
        }
    }

    private func fileRow(_ name: String, _ size: String, bold: Bool) -> some View {
        HStack(spacing: 12) {
            Text(name)
                .font(.system(size: 14, weight: bold ? .bold : .medium))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .truncationMode(.middle)
            Spacer(minLength: 8)
            Text(size)
                .font(.system(size: 13))
                .foregroundStyle(Theme.muted)
        }
    }

    private func codeStepView(_ offer: IncomingOffer) -> some View {
        VStack(spacing: 18) {
            header("SECURITY CODE", nil)
            codeBox(offer.code)
            Text("Accept only if \(offer.peerName) shows exactly the same code.")
                .font(.system(size: 13))
                .foregroundStyle(Theme.muted)
                .multilineTextAlignment(.center)

            HStack(spacing: 12) {
                Button("Decline") { codeStep = false; client.respond(accept: false) }
                    .buttonStyle(.pill(.danger))
                    .keyboardShortcut(.cancelAction)
                Button("Accept") { codeStep = false; client.respond(accept: true) }   // the real accept
                    .buttonStyle(.pill(.success))
            }
        }
    }

    private func senderStep(_ code: String) -> some View {
        VStack(spacing: 18) {
            header("SECURITY CODE", nil)
            codeBox(code)
            Text("\(client.connectedName ?? "The phone") must show the same code.\nWaiting for it to accept...")
                .font(.system(size: 13))
                .foregroundStyle(Theme.muted)
                .multilineTextAlignment(.center)
            ProgressView().controlSize(.small)
            Button("Cancel") { client.cancelOffer() }
                .buttonStyle(.pill(.danger))
        }
    }

    // ---------------------------------------------------------------- pieces

    private func header(_ title: String, _ subtitle: String?) -> some View {
        VStack(spacing: 4) {
            Text(title)
                .font(.system(size: 12, weight: .bold))
                .tracking(2)
                .foregroundColor(Theme.accent)
            if let subtitle = subtitle {
                Text(subtitle)
                    .font(.system(size: 20, weight: .bold))
                    .foregroundStyle(Theme.text)
            }
        }
    }

    private func codeBox(_ code: String) -> some View {
        Text(code)
            .font(.system(size: 44, weight: .bold, design: .monospaced))
            .tracking(4)
            .foregroundColor(Theme.text)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 18)
            .background(RoundedRectangle(cornerRadius: 16).fill(Theme.codeBg))
            .overlay(RoundedRectangle(cornerRadius: 16).stroke(Theme.accent, lineWidth: 1.5))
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
                if offer != nil || code != nil { self?.show() } else { self?.hide() }
            }
            .store(in: &cancellables)
    }

    private func show() {
        if panel == nil {
            let p = NSPanel(
                contentRect: NSRect(x: 0, y: 0, width: 400, height: 260),
                styleMask: [.titled, .utilityWindow, .nonactivatingPanel],   // clicking it does not activate the app
                backing: .buffered,
                defer: false
            )
            p.title = "AirBridge"
            p.titleVisibility = .hidden
            p.titlebarAppearsTransparent = true
            p.backgroundColor = Theme.bgNS
            p.isFloatingPanel = true
            p.level = .floating
            p.hidesOnDeactivate = false
            p.becomesKeyOnlyIfNeeded = true
            p.isReleasedWhenClosed = false

            let host = NSHostingController(rootView: OfferPanelView(client: client))
            host.sizingOptions = [.preferredContentSize]     // macOS 13+: the panel follows the content size
            p.contentViewController = host
            p.center()
            panel = p
        }
        panel?.orderFrontRegardless()
    }

    private func hide() {
        panel?.orderOut(nil)
    }
}
