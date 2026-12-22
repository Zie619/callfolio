import SwiftUI

enum Theme {
    static let ground = Color(light: 0xF5F4F0, dark: 0x0D1412)
    static let surface = Color(light: 0xFFFFFF, dark: 0x17201D)
    static let ink = Color(light: 0x15171C, dark: 0xECEDEF)
    static let secondary = Color(light: 0x5A5F69, dark: 0x9BA1AB)
    static let line = Color(light: 0xE4E2DC, dark: 0x26312D)
    static let chipBorder = Color(light: 0xDEDBD3, dark: 0x3A4742)
    static let accent = Color(light: 0x945800, dark: 0xF5A623)
    static let accentTint = Color(light: 0xFBEFD9, dark: 0x33260F)
    /// Text and icons on top of the accent color.
    static let onAccent = Color(light: 0xFFFFFF, dark: 0x16120A)
    static let warn = Color(light: 0xB3261E, dark: 0xFF7466)
    static let warnText = Color(light: 0x8C1D18, dark: 0xFF9A8F)
    static let warnTint = Color(light: 0xFBE9E7, dark: 0x361A17)
    static let ok = Color(light: 0x1E6B47, dark: 0x4CC38A)
    static let okTint = Color(light: 0xE3F1E8, dark: 0x12291D)
    static let chipFill = Color(light: 0xF5F4F0, dark: 0x222D29)

    static let speakerColors: [Color] = [
        accent, warn, ok,
        Color(light: 0x6B4FB8, dark: 0xA48BFF),
        Color(light: 0x1F5FA8, dark: 0x6EB1FF),
    ]

    static func colorScheme(for pref: String) -> ColorScheme? {
        switch pref {
        case "light": return .light
        case "system": return nil
        default: return .dark
        }
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(red: Double((hex >> 16) & 0xff) / 255,
                  green: Double((hex >> 8) & 0xff) / 255,
                  blue: Double(hex & 0xff) / 255)
    }

    /// A color that switches with light and dark mode.
    init(light: UInt32, dark: UInt32) {
        self.init(UIColor { traits in
            let hex = traits.userInterfaceStyle == .dark ? dark : light
            return UIColor(red: CGFloat((hex >> 16) & 0xff) / 255,
                           green: CGFloat((hex >> 8) & 0xff) / 255,
                           blue: CGFloat(hex & 0xff) / 255, alpha: 1)
        })
    }
}

extension View {
    /// The main button of a screen.
    func prominent() -> some View { buttonStyle(.borderedProminent).tint(Theme.accent).foregroundStyle(Theme.onAccent) }
}

/// Closes the keyboard wherever it is open.
@MainActor func hideKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}

/// Card background used across screens.
struct Card<Content: View>: View {
    var padding: CGFloat = 16
    @ViewBuilder var content: Content
    var body: some View {
        content
            .padding(padding)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }
}

struct Chip: View {
    let text: String
    var systemImage: String? = nil
    var fg: Color = Theme.ink
    var bg: Color = Theme.chipFill
    var body: some View {
        HStack(spacing: 4) {
            if let systemImage { Image(systemName: systemImage).font(.system(size: 10, weight: .bold)) }
            Text(text)
        }
        .font(.system(size: 12, weight: .semibold))
        .foregroundStyle(fg)
        .padding(.horizontal, 10)
        .frame(height: 26)
        .background(bg, in: Capsule())
    }
}

// MARK: - Right-to-left helpers

enum TextDirection {
    /// True when the first letter in the string is Hebrew or Arabic.
    static func isRTL(_ s: String) -> Bool {
        for scalar in s.unicodeScalars {
            switch scalar.value {
            case 0x0590...0x05FF, 0x0600...0x06FF, 0xFB1D...0xFB4F: return true
            case 0x41...0x5A, 0x61...0x7A, 0xC0...0x024F: return false
            default: continue
            }
        }
        return false
    }
}

extension View {
    /// Lays the view out right-to-left when the content language is right-to-left.
    func contentDirection(rtl: Bool) -> some View {
        environment(\.layoutDirection, rtl ? .rightToLeft : .leftToRight)
    }
}

func formatClock(_ seconds: Double) -> String {
    guard seconds.isFinite, seconds >= 0 else { return "0:00" }
    let s = Int(seconds.rounded())
    if s >= 3600 { return String(format: "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60) }
    return String(format: "%d:%02d", s / 60, s % 60)
}

func formatMinutes(_ seconds: Double) -> String {
    if seconds < 60 { return "\(max(1, Int(seconds.rounded()))) sec" }
    return "\(Int((seconds / 60).rounded())) min"
}
