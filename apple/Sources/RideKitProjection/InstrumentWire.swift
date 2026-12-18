// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Network

/// The supported wire layouts. Compatibility depends on the installed display.
public enum InstrumentModel: CaseIterable {
    /// NX Speed Pro 2026. Waits for the start response and periodic heartbeats.
    case nx
    /// NXT Hyper 2024. Sends one heartbeat before starting the legacy stream.
    case hyper

    public var width: Int { 800 }
    public var height: Int { self == .nx ? 480 : 260 }
    var strict: Bool { self == .nx }
    var timeout: TimeInterval { strict ? 15 : .infinity }
}

// Wi-Fi protocol reference and upstream credits: THIRD_PARTY_NOTICES.md.
enum InstrumentWire {
    static let port: NWEndpoint.Port = 11119
    static let start = frame([5, 7, 0])
    static let heartbeat = frame([5, 9, 0, 0, 0, 0, 1])
    static let stop = frame([5, 8, 0])
    static let maxUnit = 2 * 1024 * 1024

    static func address(_ text: String) -> IPv4Address? {
        guard let ip = IPv4Address(text.trimmingCharacters(in: .whitespacesAndNewlines)) else { return nil }
        let b = Array(ip.rawValue)
        guard b[3] != 0, b[3] != 255,
              b[0] == 10 || (b[0] == 172 && (16...31).contains(b[1])) || (b[0] == 192 && b[1] == 168)
        else { return nil }
        return ip
    }

    private static func crc(_ bytes: ArraySlice<UInt8>) -> UInt16 {
        var check: UInt16 = 0xffff
        for byte in bytes {
            check ^= UInt16(byte)
            for _ in 0..<8 { check = (check >> 1) ^ (check & 1 == 0 ? 0 : 0xe32a) }
        }
        return check
    }

    private static func big<T: FixedWidthInteger>(_ n: T) -> [UInt8] {
        withUnsafeBytes(of: n.bigEndian) { Array($0) }
    }

    private static func frame(_ body: [UInt8]) -> Data {
        var bytes: [UInt8] = [0x5a, 0xa5]
        bytes += big(UInt16(body.count + 3))
        bytes += body
        bytes += big(crc(bytes[...]))
        bytes.append(0x96)
        return Data(bytes)
    }

    static func video(_ unit: Data, seconds: UInt32, model: InstrumentModel) -> Data? {
        guard !unit.isEmpty, unit.count <= maxUnit else { return nil }
        let chunks = (unit.count + 4095) / 4096
        var result = Data(capacity: unit.count + 20 * chunks)
        for i in 0..<chunks {
            let offset = unit.startIndex + 4096 * i
            var body: [UInt8] = [3, 5]
            if model == .hyper {
                body += [0, 0, 0, 0, 0]
            } else {
                body.append(UInt8(i % 255))
                body += big(seconds)
            }
            body += big(UInt32(unit.count))
            body += big(UInt16(chunks - i - 1))
            body += unit[offset..<min(unit.endIndex, offset + 4096)]
            result += frame(body)
        }
        return result
    }

    enum Reply: Equatable { case started, refused(UInt8), heartbeat }
    enum Failure: Error { case invalidResponse }

    struct Reader {
        private var buffer: [UInt8] = []

        mutating func accept(_ data: Data) throws -> [Reply] {
            // Network.framework is configured to return at most 4 KiB at a time.
            guard data.count <= 4096 else { throw Failure.invalidResponse }
            buffer += data
            var result: [Reply] = []
            var i = 0
            while buffer.count - i >= 4 {
                let length = Int(buffer[i+2]) * 256 + Int(buffer[i+3])
                guard buffer[i] == 0x5a, buffer[i+1] == 0xa5, (6...4096).contains(length)
                else { throw Failure.invalidResponse }
                let end = i + 4 + length
                if buffer.count < end { break }
                let expected = UInt16(buffer[end-3]) * 256 + UInt16(buffer[end-2])
                guard buffer[end-1] == 0x96, crc(buffer[i..<(end-3)]) == expected
                else { throw Failure.invalidResponse }
                if buffer[i+4] == 6, buffer[i+6] == 0 {
                    switch (buffer[i+5], length) {
                    case (7, 7):
                        let status = buffer[i+7]
                        result.append(status == 0 ? .started : .refused(status))
                    case (9, 10): result.append(.heartbeat)
                    default: break
                    }
                }
                i = end
            }
            buffer.removeFirst(i)
            return result
        }
    }
}
