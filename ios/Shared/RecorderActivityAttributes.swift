import ActivityKit
import Foundation

/// The call recorder's status on the Lock Screen and in the Dynamic Island (a Live Activity).
/// Shared by Callfolio, which starts and updates it, and the CallfolioWidgets extension, which draws it.
struct RecorderActivityAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        enum Mode: String, Codable, Hashable {
            /// Connected and not recording.
            case ready
            /// The recorder is writing a recording. `since` is when it started.
            case recording
            /// Callfolio is downloading a recording from the recorder.
            case saving
            /// Callfolio is transcribing and summarizing a call.
            case processing
            /// Paired, but not connected: out of range, switched off, or Bluetooth is off.
            case away
        }

        var mode: Mode
        var since: Date?
        var battery: Int?
        /// One short line under the title, such as "Downloading 40%".
        var detail: String?
    }

    var recorderName: String
}
