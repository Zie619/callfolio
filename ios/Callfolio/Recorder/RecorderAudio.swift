import Foundation
import AVFoundation
import OpenCoreAMRNB

/// Turns a recording downloaded from the recorder into an .m4a the rest of Callfolio can play and upload.
enum RecorderAudio {
    enum Format: String, Codable {
        /// sz / sz2: back-to-back raw Opus packets, 40 bytes each, 20 ms, 16 kHz mono.
        case opus40
        /// esp32: an AMR file.
        case amr
        /// ats: Actions' ASC codec, 82-byte frames starting 5B 50. No decoder outside the vendor's Android library.
        case asc
        /// Raw 16-bit PCM, 16 kHz mono (a guess for Voice_Recorder units: 32,000 bytes per second).
        case pcm16
        case unknown

        var label: String {
            switch self {
            case .opus40: return "Opus"
            case .amr: return "AMR"
            case .asc: return "ASC (Actions codec)"
            case .pcm16: return "PCM"
            case .unknown: return "unknown"
            }
        }
    }

    enum Failure: LocalizedError {
        case unsupported(Format)
        case decode(String)

        var errorDescription: String? {
            switch self {
            case .unsupported(.asc):
                return "This recorder stores audio in ASC, a format only the vendor's Android app can decode. Callfolio kept the file."
            case .unsupported(let f):
                return "Callfolio can't read this recorder's audio format (\(f.label)). Callfolio kept the file."
            case .decode(let why):
                return "Could not decode the recording: \(why)"
            }
        }
    }

    /// Looks at the bytes, not the family: the family table comes from the official app and is unverified.
    static func sniff(_ data: Data, family: RecorderFamily?, bytesPerSec: Double = 0) -> Format {
        let b = [UInt8](data.prefix(82 * 64))
        if b.starts(with: Array("#!AMR".utf8)) { return .amr }
        if looksLikeASC(b) { return .asc }
        if looksLikeOpus40(b) { return .opus40 }
        if family == .esp32 { return .amr }
        if bytesPerSec >= 32_000 { return .pcm16 }
        return .unknown
    }

    /// ASC frames: `5B 50` then 80 bytes, repeating every 82 bytes.
    static func looksLikeASC(_ b: [UInt8]) -> Bool {
        let frames = min(b.count / 82, 40)
        guard frames >= 2 else { return b.count >= 2 && b[0] == 0x5B && b[1] == 0x50 }
        var hits = 0
        for i in 0..<frames where b[i * 82] == 0x5B && b[i * 82 + 1] == 0x50 { hits += 1 }
        return Double(hits) >= Double(frames) * 0.8
    }

    /// Fixed 40-byte Opus packets from one encoder share the same TOC config (top 5 bits of the first byte),
    /// mono. CBR pads with code-3 packets, so the low bits vary.
    static func looksLikeOpus40(_ b: [UInt8]) -> Bool {
        let packets = min(b.count / 40, 60)
        guard packets >= 2 else { return false }
        var configs: [UInt8: Int] = [:]
        var mono = 0
        for i in 0..<packets {
            configs[b[i * 40] >> 3, default: 0] += 1
            if b[i * 40] & 0x04 == 0 { mono += 1 }
        }
        let top = configs.values.max() ?? 0
        return Double(top) >= Double(packets) * 0.9 && Double(mono) >= Double(packets) * 0.9
    }

    /// Decodes `raw` into an AAC .m4a at `dest`. Returns the length in seconds.
    @discardableResult
    static func convert(raw: URL, format: Format, to dest: URL) throws -> Double {
        try? FileManager.default.removeItem(at: dest)
        switch format {
        case .opus40:
            let data = try Data(contentsOf: raw, options: .mappedIfSafe)
            return try decodeOpus40(data, to: dest)
        case .amr:
            let data = try Data(contentsOf: raw, options: .mappedIfSafe)
            return try decodeAMR(data, to: dest)
        case .pcm16:
            let data = try Data(contentsOf: raw, options: .mappedIfSafe)
            return try writePCM16(data, sampleRate: 16_000, to: dest)
        case .asc, .unknown:
            throw Failure.unsupported(format)
        }
    }

    // MARK: Opus

    static func decodeOpus40(_ data: Data, to dest: URL) throws -> Double {
        var desc = AudioStreamBasicDescription(mSampleRate: 16_000, mFormatID: kAudioFormatOpus, mFormatFlags: 0,
                                               mBytesPerPacket: 0, mFramesPerPacket: 320, mBytesPerFrame: 0,
                                               mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0)
        guard let inFormat = AVAudioFormat(streamDescription: &desc),
              let pcmFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 16_000, channels: 1, interleaved: false),
              let converter = AVAudioConverter(from: inFormat, to: pcmFormat)
        else { throw Failure.decode("this iPhone has no Opus decoder") }

        let size = 40
        let packets = data.count / size
        guard packets > 0 else { throw Failure.decode("the file is empty") }
        let batch = 50
        let input = AVAudioCompressedBuffer(format: inFormat, packetCapacity: AVAudioPacketCount(batch), maximumPacketSize: size)
        guard let output = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: AVAudioFrameCount(batch * 320)) else {
            throw Failure.decode("out of memory")
        }
        let writer = try M4AWriter(url: dest, sampleRate: 16_000)
        var next = 0
        while true {
            output.frameLength = 0
            var error: NSError?
            let status = converter.convert(to: output, error: &error) { _, outStatus in
                if next >= packets {
                    outStatus.pointee = .endOfStream
                    return nil
                }
                let n = min(batch, packets - next)
                data.withUnsafeBytes { src in
                    input.data.copyMemory(from: src.baseAddress!.advanced(by: next * size), byteCount: n * size)
                }
                for i in 0..<n {
                    input.packetDescriptions![i] = AudioStreamPacketDescription(
                        mStartOffset: Int64(i * size), mVariableFramesInPacket: 0, mDataByteSize: UInt32(size))
                }
                input.packetCount = AVAudioPacketCount(n)
                input.byteLength = UInt32(n * size)
                next += n
                outStatus.pointee = .haveData
                return input
            }
            if status == .error { throw Failure.decode(error?.localizedDescription ?? "Opus decoder error") }
            if output.frameLength > 0 { try writer.write(output) }
            if status == .endOfStream || (status == .inputRanDry && next >= packets) { break }
        }
        return writer.finish()
    }

    // MARK: AMR (iOS has no decoder; opencore-amr, Apache 2.0, in Vendor/)

    /// Bytes after the 1-byte frame header, by frame type, as in opencore-amr's example decoders.
    private static let amrNBSizes = [12, 13, 15, 17, 19, 20, 26, 31, 5, 6, 5, 5, 0, 0, 0, 0]
    private static let amrWBSizes = [17, 23, 32, 36, 40, 46, 50, 58, 60, 5, -1, -1, -1, -1, -1, 0]

    /// An AMR file ("#!AMR\n" narrowband 8 kHz, or "#!AMR-WB\n" wideband 16 kHz), or bare narrowband frames.
    static func decodeAMR(_ data: Data, to dest: URL) throws -> Double {
        let b = [UInt8](data)
        let wide = b.starts(with: Array("#!AMR-WB\n".utf8))
        var i = wide ? 9 : (b.starts(with: Array("#!AMR\n".utf8)) ? 6 : 0)
        let rate: Double = wide ? 16_000 : 8_000
        let samples = wide ? 320 : 160
        let sizes = wide ? amrWBSizes : amrNBSizes
        guard let state = wide ? D_IF_init() : Decoder_Interface_init() else { throw Failure.decode("AMR decoder did not start") }
        defer { wide ? D_IF_exit(state) : Decoder_Interface_exit(state) }

        guard let format = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: rate, channels: 1, interleaved: false),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(samples * 50))
        else { throw Failure.decode("out of memory") }
        let writer = try M4AWriter(url: dest, sampleRate: rate)
        var pcm = [Int16](repeating: 0, count: samples)
        var filled = 0
        var frames = 0
        while i < b.count {
            let size = sizes[Int((b[i] >> 3) & 0x0F)]
            guard size >= 0, i + 1 + size <= b.count else { break }
            b.withUnsafeBufferPointer { src in
                pcm.withUnsafeMutableBufferPointer { out in
                    if wide {
                        D_IF_decode(state, src.baseAddress! + i, out.baseAddress!, 0)
                    } else {
                        Decoder_Interface_Decode(state, src.baseAddress! + i, out.baseAddress!, 0)
                    }
                }
            }
            let out = buffer.floatChannelData![0] + filled
            for k in 0..<samples { out[k] = Float(pcm[k]) / 32_768 }
            filled += samples
            frames += 1
            i += 1 + size
            if filled == Int(buffer.frameCapacity) {
                buffer.frameLength = AVAudioFrameCount(filled)
                try writer.write(buffer)
                filled = 0
            }
        }
        if filled > 0 {
            buffer.frameLength = AVAudioFrameCount(filled)
            try writer.write(buffer)
        }
        guard frames > 0 else { throw Failure.decode("no AMR frames found") }
        return writer.finish()
    }

    // MARK: PCM

    static func writePCM16(_ data: Data, sampleRate: Double, to dest: URL) throws -> Double {
        guard let format = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: sampleRate, channels: 1, interleaved: false) else {
            throw Failure.decode("bad format")
        }
        let writer = try M4AWriter(url: dest, sampleRate: sampleRate)
        let chunk = 16_000
        let total = data.count / 2
        var at = 0
        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(chunk)) else { throw Failure.decode("out of memory") }
        try data.withUnsafeBytes { raw in
            let samples = raw.bindMemory(to: Int16.self)
            while at < total {
                let n = min(chunk, total - at)
                let out = buffer.floatChannelData![0]
                for i in 0..<n { out[i] = Float(Int16(littleEndian: samples[at + i])) / 32_768 }
                buffer.frameLength = AVAudioFrameCount(n)
                try writer.write(buffer)
                at += n
            }
        }
        return writer.finish()
    }

    /// Writes PCM buffers into an AAC .m4a, mono.
    final class M4AWriter {
        private var file: AVAudioFile?
        private(set) var frames: AVAudioFramePosition = 0
        let sampleRate: Double

        init(url: URL, sampleRate: Double, channels: AVAudioChannelCount = 1) throws {
            self.sampleRate = sampleRate
            let settings: [String: Any] = [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: sampleRate,
                AVNumberOfChannelsKey: channels,
                AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue,
            ]
            do {
                file = try AVAudioFile(forWriting: url, settings: settings, commonFormat: .pcmFormatFloat32, interleaved: false)
            } catch {
                throw Failure.decode("could not create the audio file (\(error.localizedDescription))")
            }
        }

        func write(_ buffer: AVAudioPCMBuffer) throws {
            try file?.write(from: buffer)
            frames += AVAudioFramePosition(buffer.frameLength)
        }

        /// Closes the file. Returns seconds written.
        func finish() -> Double {
            file = nil
            return Double(frames) / sampleRate
        }
    }
}
