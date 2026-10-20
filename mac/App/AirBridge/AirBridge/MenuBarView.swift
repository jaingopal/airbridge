import SwiftUI
import AppKit
import ServiceManagement
import FinderSync

// The pop-up shown when the menu bar icon is clicked (hosted in an NSPopover by StatusBarController).

struct MenuBarView: View {
    @ObservedObject private var client = GattClient.shared
    @State private var loginStatus = LaunchAtLogin.status
    @State private var finderEnabled = FIFinderSyncController.isExtensionEnabled

    let openMainWindow: () -> Void

    init(openMainWindow: @escaping () -> Void) {
        self.openMainWindow = openMainWindow
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            // The switch: off = stop scanning AND leave the phone, on = start scanning
            // (after checking Bluetooth, Location, Wi-Fi and Downloads access).
            Toggle(isOn: Binding(get: { client.isScanning }, set: { client.setScanning($0) })) {
                Text("Scan for phones").font(.headline)
            }
            .toggleStyle(.switch)
            .disabled(client.linkActive)           // not while a transfer is running

            Text(statusLine)
                .font(.caption)
                .foregroundStyle(.secondary)

            Divider()

            // Names of the phones.
            //  - click a name to connect
            //  - click another name to switch to it
            //  - click the connected (blue) name to disconnect
            if client.menuDevices.isEmpty {
                Text(client.isScanning ? "No phones found yet" : "Turn scanning on to find phones")
                    .font(.callout)
                    .foregroundStyle(.secondary)
            } else {
                VStack(spacing: 2) {
                    ForEach(client.menuDevices) { device in
                        DeviceRow(device: device, client: client)
                    }
                }
            }

            if client.linkActive {
                Divider()
                transferSection
            }

            Divider()
            actions
        }
        .padding(12)
        .frame(width: 290)
        .onAppear {
            client.scanNow()
            loginStatus = LaunchAtLogin.status
            finderEnabled = FIFinderSyncController.isExtensionEnabled
        }
    }

    private var statusLine: String {
        if let name = client.connectedName {
            if !client.peerHello { return "Waiting for \(name) to accept..." }
            return client.linkActive ? "Transferring with \(name)" : "Connected to \(name). Click its name to disconnect."
        }
        if client.connectingID != nil { return "Connecting..." }
        if !client.isScanning { return "Scanning is off" }
        if client.stateText != "Bluetooth: on" { return client.stateText }
        return "Looking for phones..."
    }
    
    private var transferSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            if client.progressText.isEmpty {
                HStack {
                    ProgressView().controlSize(.small)
                    Text("Setting up the link...").font(.callout)
                }
            } else {
                ProgressView(value: client.progress)
                Text(client.progressText).font(.system(.caption, design: .monospaced))
            }
            Button("Cancel transfer") { client.cancelTransfer() }
                .buttonStyle(.pill(.danger))
        }
    }

    @ViewBuilder private var actions: some View {
        if client.connectedID != nil {
            Button("Send files...") { pickAndSend() }
                .disabled(!client.canOffer)
        }
        
        if client.peerHello {
            Button("Send clipboard text to phone") {
                if let text = NSPasteboard.general.string(forType: .string) {
                    if let problem = client.sendClipboardText(text) {
                        NSSound.beep()
                        client.addLog(problem)
                    }
                } else {
                    NSSound.beep()
                }
            }
        }

        Button("Open AirBridge window") { openMainWindow() }

        // macOS does not let an app switch its own Finder extension on. This opens the right
        // page of System Settings, where the user ticks it. It disappears once it is enabled.
        if !finderEnabled {
            Button("Enable Finder extension...") {
                FIFinderSyncController.showExtensionManagementInterface()
            }
            Text("Adds \"Send via AirBridge\" to the right-click menu.")
                .font(.caption)
                .foregroundStyle(.secondary)
        }

        Toggle("Launch at login", isOn: loginBinding)

        if loginStatus == .requiresApproval {
            Button("Approve in System Settings...") { SMAppService.openSystemSettingsLoginItems() }
        }

        Button("Quit AirBridge") { NSApp.terminate(nil) }
    }

    private var loginBinding: Binding<Bool> {
        Binding(
            get: { loginStatus == .enabled || loginStatus == .requiresApproval },
            set: { on in
                do { try LaunchAtLogin.set(on) }
                catch { client.addLog("Launch at login: \(error.localizedDescription)") }
                loginStatus = LaunchAtLogin.status
            }
        )
    }

    private func pickAndSend() {
        NSApp.activate(ignoringOtherApps: true)
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        if panel.runModal() == .OK, !panel.urls.isEmpty {
            client.offerFiles(panel.urls)
        }
    }
}

// MARK: - One phone in the list

struct DeviceRow: View {
    let device: Phone
    @ObservedObject var client: GattClient
    @State private var hovering = false

    private var isConnected: Bool { device.id == client.connectedID }
    private var isConnecting: Bool { device.id == client.connectingID }

    var body: some View {
        Button {
            if isConnected {
                client.disconnect()                // clicking the connected phone disconnects it
            } else {
                client.connect(device.id)          // disconnects from the current phone first, if there is one
            }
        } label: {
            HStack {
                Image(systemName: "iphone")
                Text(device.name).lineLimit(1)
                Spacer()
                if isConnected {
                    if hovering {
                        Text("Disconnect").font(.caption)
                    } else if !client.peerHello {
                        ProgressView().controlSize(.small)       // waiting for the phone to accept
                    } else {
                        Image(systemName: "checkmark")
                    }
                } else if isConnecting {
                    ProgressView().controlSize(.small)
                }
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .foregroundStyle(isConnected ? Color.white : Color.primary)
            .background(
                RoundedRectangle(cornerRadius: 6)
                    .fill(isConnected ? Color.accentColor
                                      : (hovering ? Color.primary.opacity(0.08) : Color.clear))
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(client.linkActive)               // no switching or disconnecting while a transfer is running
        .help(isConnected ? "Click to disconnect" : "Click to connect")
        .onHover { hovering = $0 }
    }
}
