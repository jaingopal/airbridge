import SwiftUI
import AppKit
import Combine

/// Incoming file and security code dialogs. They live in their own floating panel, so they are
/// visible even when the main window is closed (the app runs in the menu bar).
struct OfferPanelView: View {
    @ObservedObject var client: GattClient
    @State private var codeStep = false

    var body: some View {
        VStack(spacing: 0) {
            if let offer = client.incomingOffer {
                if !codeStep { incomingStep(offer) } else { codeStepView(offer) }
            } else if let code = client.senderCode {
                senderStep(code)
            }
        }
        .padding(.horizontal, 28)
        .padding(.vertical, 28)
        .frame(width: 340)
        .background(
            ZStack {
                RoundedRectangle(cornerRadius: 24, style: .continuous).fill(.regularMaterial)
                RoundedRectangle(cornerRadius: 24, style: .continuous).fill(Theme.bg.opacity(0.55))
            }
        )
        .overlay(
            RoundedRectangle(cornerRadius: 24, style: .continuous)
                .stroke(Color.white.opacity(0.08), lineWidth: 1)
        )
        .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
        .onReceive(client.$incomingOffer) { offer in
            if offer == nil { codeStep = false }
        }
    }

    // ---------------------------------------------------------------- steps

    private func incomingStep(_ offer: IncomingOffer) -> some View {
        VStack(spacing: 0) {
            caption("\(offer.peerName) wants to send you")
            fileSummary(offer.files)
                .padding(.top, 10)
            vpnNote
            HStack(spacing: 10) {
                Button("Decline") { client.respond(accept: false) }
                    .buttonStyle(.pill(.soft))
                    .keyboardShortcut(.cancelAction)
                Button("Continue") { codeStep = true }          // only moves on to the code check
                    .buttonStyle(.pill(.light))
            }
            .padding(.top, 28)
        }
    }

    private func codeStepView(_ offer: IncomingOffer) -> some View {
        VStack(spacing: 0) {
            caption("Security code")
            codeBox(offer.code).padding(.top, 14)
            hint("Only accept if \(offer.peerName) shows the same code.")
                .padding(.top, 16)
            vpnNote
            HStack(spacing: 10) {
                Button("Decline") { codeStep = false; client.respond(accept: false) }
                    .buttonStyle(.pill(.soft))
                    .keyboardShortcut(.cancelAction)
                Button("Accept") { codeStep = false; client.respond(accept: true) }   // the real accept
                    .buttonStyle(.pill(.light))
            }
            .padding(.top, 24)
        }
    }

    private func senderStep(_ code: String) -> some View {
        VStack(spacing: 0) {
            caption("Security code")
            codeBox(code).padding(.top, 14)
            hint("Waiting for \(client.connectedName ?? "the phone") to accept...")
                .padding(.top, 16)
            vpnNote
            ProgressView().controlSize(.small).padding(.top, 14)
            Button("Cancel") { client.cancelOffer() }
                .buttonStyle(.pill(.soft))
                .keyboardShortcut(.cancelAction)
                .padding(.top, 22)
        }
    }

    // ---------------------------------------------------------------- pieces

    private func caption(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13))
            .foregroundStyle(Theme.muted)
            .multilineTextAlignment(.center)
    }

    private func hint(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 12))
            .foregroundStyle(Theme.muted)
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
    }
    
    @ViewBuilder private var vpnNote: some View {
        if let warning = client.vpnWarning {
            Text(warning)
                .font(.system(size: 12))
                .foregroundStyle(Theme.amber)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.top, 14)
        }
    }

    private func fileSummary(_ files: [OfferFile]) -> some View {
        let total = files.reduce(Int64(0)) { $0 + $1.size }
        let headline = files.count == 1 ? files[0].name : "\(files.count) files"
        return VStack(spacing: 4) {
            Text(headline)
                .font(.system(size: 20, weight: .medium))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .truncationMode(.middle)
            Text(ByteCountFormatter.string(fromByteCount: total, countStyle: .file))
                .font(.system(size: 13))
                .foregroundStyle(Theme.muted)
            if files.count > 1 {
                VStack(spacing: 3) {
                    ForEach(Array(files.prefix(4).enumerated()), id: \.offset) { _, f in
                        Text(f.name)
                            .font(.system(size: 12))
                            .foregroundStyle(Theme.muted)
                            .lineLimit(1)
                            .truncationMode(.middle)
                    }
                    if files.count > 4 {
                        Text("+ \(files.count - 4) more")
                            .font(.system(size: 12))
                            .foregroundStyle(Theme.muted)
                    }
                }
                .padding(.top, 8)
            }
        }
    }

    private func codeBox(_ code: String) -> some View {
        Text(code)
            .font(.system(size: 40, weight: .light, design: .monospaced))
            .tracking(3)
            .foregroundStyle(Theme.text)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 20)
            .background(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .fill(Color.white.opacity(0.06))
            )
    }
}

/// Borderless panels cannot become key by default, which would break the Esc shortcut.
private final class FloatingOfferPanel: NSPanel {
    override var canBecomeKey: Bool { true }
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
            let p = FloatingOfferPanel(
                contentRect: NSRect(x: 0, y: 0, width: 340, height: 240),
                styleMask: [.borderless, .nonactivatingPanel],       // no title bar, clicking does not activate the app
                backing: .buffered,
                defer: false
            )
            p.isOpaque = false
            p.backgroundColor = .clear
            p.hasShadow = true
            p.isFloatingPanel = true
            p.level = .floating
            p.hidesOnDeactivate = false
            p.becomesKeyOnlyIfNeeded = true
            p.isMovableByWindowBackground = true
            p.isReleasedWhenClosed = false

            let host = NSHostingController(rootView: OfferPanelView(client: client))
            host.sizingOptions = [.preferredContentSize]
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
