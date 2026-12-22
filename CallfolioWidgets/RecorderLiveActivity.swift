import ActivityKit
import SwiftUI
import WidgetKit

@main
struct CallfolioWidgetsBundle: WidgetBundle {
    var body: some Widget {
        RecorderLiveActivity()
    }
}

/// The recorder on the Lock Screen and in the Dynamic Island: connected, recording (with a running
/// timer), saving a call, or not connected.
struct RecorderLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: RecorderActivityAttributes.self) { context in
            LockScreenView(context: context)
                .activityBackgroundTint(Color(red: 0.055, green: 0.063, blue: 0.078).opacity(0.92))
                .activitySystemActionForegroundColor(.white)
                .widgetURL(URL(string: "callfolio://recorder"))
        } dynamicIsland: { context in
            let look = Look(context.state, stale: context.isStale)
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    Label {
                        Text(look.title).font(.system(size: 15, weight: .semibold)).lineLimit(1)
                    } icon: {
                        Image(systemName: look.symbol).foregroundStyle(look.color)
                    }
                    .padding(.leading, 4)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    if let since = look.timerStart {
                        ElapsedText(since: since)
                            .font(.system(size: 22, weight: .semibold).monospacedDigit())
                            .foregroundStyle(look.color)
                            .multilineTextAlignment(.trailing)
                            .frame(maxWidth: 90, alignment: .trailing)
                            .padding(.trailing, 4)
                    } else if let b = context.state.battery {
                        BatteryText(percent: b).padding(.trailing, 4)
                    }
                }
                DynamicIslandExpandedRegion(.bottom) {
                    HStack {
                        Text(look.detail ?? context.attributes.recorderName)
                            .font(.system(size: 13))
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                        Spacer()
                        if look.timerStart != nil, let b = context.state.battery {
                            BatteryText(percent: b)
                        }
                    }
                    .padding(.horizontal, 4)
                }
            } compactLeading: {
                Image(systemName: look.symbol)
                    .foregroundStyle(look.color)
            } compactTrailing: {
                if let since = look.timerStart {
                    ElapsedText(since: since)
                        .font(.system(size: 14, weight: .semibold).monospacedDigit())
                        .foregroundStyle(look.color)
                        .multilineTextAlignment(.trailing)
                        .frame(maxWidth: 48)
                } else {
                    Text(look.short)
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(look.color)
                }
            } minimal: {
                Image(systemName: look.symbol)
                    .foregroundStyle(look.color)
            }
            .keylineTint(look.color)
            .widgetURL(URL(string: "callfolio://recorder"))
        }
    }
}

private struct LockScreenView: View {
    let context: ActivityViewContext<RecorderActivityAttributes>

    var body: some View {
        let look = Look(context.state, stale: context.isStale)
        HStack(spacing: 14) {
            ZStack {
                Circle().fill(look.color.opacity(0.18))
                Image(systemName: look.symbol)
                    .font(.system(size: 20, weight: .semibold))
                    .foregroundStyle(look.color)
            }
            .frame(width: 44, height: 44)

            VStack(alignment: .leading, spacing: 3) {
                Text(look.title)
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(.white)
                    .lineLimit(1)
                Text(look.detail ?? context.attributes.recorderName)
                    .font(.system(size: 13))
                    .foregroundStyle(.white.opacity(0.65))
                    .lineLimit(1)
            }

            Spacer(minLength: 8)

            VStack(alignment: .trailing, spacing: 3) {
                if let since = look.timerStart {
                    ElapsedText(since: since)
                        .font(.system(size: 28, weight: .semibold).monospacedDigit())
                        .foregroundStyle(look.color)
                        .multilineTextAlignment(.trailing)
                        .frame(maxWidth: 120, alignment: .trailing)
                }
                if let b = context.state.battery, look.showsBattery {
                    BatteryText(percent: b)
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
    }
}

/// A running "3:12" timer from `since`. `Text(timerInterval:)` keeps ticking by the second on the Lock Screen,
/// where the `.timer` date style falls back to "<1 minute".
private struct ElapsedText: View {
    let since: Date

    var body: some View {
        Text(timerInterval: since...since.addingTimeInterval(24 * 3600), countsDown: false)
            .lineLimit(1)
            .minimumScaleFactor(0.6)
    }
}

private struct BatteryText: View {
    let percent: Int

    var body: some View {
        Label("\(percent)%", systemImage: symbol)
            .font(.system(size: 12, weight: .medium).monospacedDigit())
            .foregroundStyle(percent <= 15 ? Color.orange : Color.white.opacity(0.65))
            .labelStyle(.titleAndIcon)
    }

    private var symbol: String {
        switch percent {
        case ..<13: return "battery.0percent"
        case ..<38: return "battery.25percent"
        case ..<63: return "battery.50percent"
        case ..<88: return "battery.75percent"
        default: return "battery.100percent"
        }
    }
}

/// What each state looks like.
private struct Look {
    var title: String
    var short: String
    var detail: String?
    var symbol: String
    var color: Color
    var timerStart: Date?
    var showsBattery = true

    static let red = Color(red: 1.0, green: 0.27, blue: 0.23)
    static let green = Color(red: 0.30, green: 0.76, blue: 0.54)
    static let amber = Color(red: 0.96, green: 0.65, blue: 0.14)
    static let grey = Color(red: 0.61, green: 0.63, blue: 0.67)

    init(_ s: RecorderActivityAttributes.ContentState, stale: Bool) {
        detail = s.detail
        if stale {
            // "Recording" for hours with no word from the recorder: it may be switched off instead.
            title = "Recorder offline for hours"
            short = "Off?"
            detail = "Still recording, or switched off? Open Callfolio"
            symbol = "questionmark.circle"
            color = Self.grey
            showsBattery = false
            return
        }
        switch s.mode {
        case .recording:
            title = "Recording"
            short = "Rec"
            symbol = "record.circle"
            color = Self.red
            timerStart = s.since ?? .now
        case .ready:
            title = "Recorder connected"
            short = "Ready"
            detail = s.detail ?? "Not recording"
            symbol = "dot.radiowaves.left.and.right"
            color = Self.green
        case .saving:
            title = "Saving the call"
            short = "Saving"
            symbol = "arrow.down.circle"
            color = Self.amber
        case .processing:
            title = "Writing the note"
            short = "Note"
            detail = s.detail ?? "Transcribing and summarizing"
            symbol = "text.bubble"
            color = Self.amber
        case .away:
            title = "Recorder not connected"
            short = "Away"
            detail = s.detail ?? "Callfolio reconnects when it's on and nearby"
            symbol = "antenna.radiowaves.left.and.right.slash"
            color = Self.grey
            showsBattery = false
        }
    }
}
