import SwiftUI
import AppKit

/// Colours, card look and button styles shared by every screen.
enum Theme {
    static let bg      = Color(hex: 0x0E1116)
    static let card    = Color(hex: 0x181C23)
    static let cardOn  = Color(hex: 0x1B2230)
    static let codeBg  = Color(hex: 0x14203A)
    static let stroke  = Color(hex: 0x2C333F)
    static let text    = Color(hex: 0xE8EAED)
    static let muted   = Color(hex: 0x9AA0A6)
    static let accent  = Color(hex: 0x4C8DFF)
    static let green   = Color(hex: 0x27AE60)
    static let red     = Color(hex: 0xEB5757)
    static let amber   = Color(hex: 0xF5A623)
    static let grey    = Color(hex: 0x888888)

    /// Same colour as `bg`, for AppKit windows.
    static let bgNS = NSColor(srgbRed: 14 / 255, green: 17 / 255, blue: 22 / 255, alpha: 1)
}

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB,
                  red: Double((hex >> 16) & 0xFF) / 255,
                  green: Double((hex >> 8) & 0xFF) / 255,
                  blue: Double(hex & 0xFF) / 255,
                  opacity: 1)
    }
}

extension View {
    /// A rounded dark card.
    func card(padding: CGFloat = 16) -> some View {
        self.padding(padding)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 16).fill(Theme.card))
            .overlay(RoundedRectangle(cornerRadius: 16).stroke(Theme.stroke, lineWidth: 1))
    }
}

/// Pill-shaped buttons. Use: .buttonStyle(.pill(.danger))
struct PillButtonStyle: ButtonStyle {
    enum Kind { case primary, success, danger, secondary, soft, light }
    var kind: Kind = .primary
    var compact = false
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        let shape = RoundedRectangle(cornerRadius: compact ? 9 : 13, style: .continuous)
        return configuration.label
            .font(.system(size: compact ? 12 : 14, weight: .semibold))
            .foregroundStyle(foreground)
            .padding(.vertical, compact ? 6 : 11)
            .padding(.horizontal, compact ? 12 : 0)
            .frame(maxWidth: compact ? nil : CGFloat.infinity)
            .background(shape.fill(fill))
            .overlay(shape.stroke(stroke, lineWidth: 1))
            .contentShape(shape)
            .opacity(isEnabled ? (configuration.isPressed ? 0.7 : 1) : 0.4)
    }

    private var foreground: Color {
        switch kind {
        case .primary, .success: return .white
        case .danger: return Theme.red
        case .secondary: return Theme.accent
        case .soft: return Theme.text
        case .light: return Color(hex: 0x0E0E10)
        }
    }
    private var fill: Color {
        switch kind {
        case .primary: return Theme.accent
        case .success: return Theme.green
        case .soft: return Color.white.opacity(0.09)
        case .light: return Color(hex: 0xF2F2F2)
        default: return .clear
        }
    }
    private var stroke: Color {
        switch kind {
        case .danger: return Theme.red
        case .secondary: return Theme.accent
        default: return .clear
        }
    }
}

extension ButtonStyle where Self == PillButtonStyle {
    static func pill(_ kind: PillButtonStyle.Kind, compact: Bool = false) -> PillButtonStyle {
        PillButtonStyle(kind: kind, compact: compact)
    }
}
