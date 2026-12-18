// SPDX-License-Identifier: AGPL-3.0-only
import CoreGraphics
import Foundation
import Network
import Testing
@testable import RideKitProjection

private let accepted = Data([0x5a, 0xa5, 0, 7, 6, 7, 0, 0, 0x0b, 0xf5, 0x96])
private let refused = Data([0x5a, 0xa5, 0, 7, 6, 7, 0, 2, 0x06, 0x4b, 0x96])
private let heartbeat = Data([0x5a, 0xa5, 0, 10, 6, 9, 0, 0, 0, 0, 1, 0x33, 0x4f, 0x96])

private func image(_ model: InstrumentModel) throws -> CGImage {
    let ctx = try #require(CGContext(data: nil, width: model.width, height: model.height,
        bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
        bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
    ctx.setFillColor(CGColor(gray: 0.25, alpha: 1))
    ctx.fill(CGRect(x: 0, y: 0, width: model.width, height: model.height))
    ctx.setFillColor(CGColor(gray: 1, alpha: 1))
    ctx.fill(CGRect(x: 20, y: 20, width: 100, height: 50))
    return try #require(ctx.makeImage())
}

@Suite(.serialized)
struct ProjectionTests {
    @Test func fragmentsAndChecksums() throws {
        for i in 1..<accepted.count {
            var reader = InstrumentWire.Reader()
            #expect(try reader.accept(heartbeat + accepted.prefix(i)) == [.heartbeat])
            #expect(try reader.accept(accepted.dropFirst(i) + heartbeat) == [.started, .heartbeat])
        }
        var bad = accepted
        bad[7] ^= 1
        var reader = InstrumentWire.Reader()
        #expect(throws: InstrumentWire.Failure.self) { _ = try reader.accept(bad) }
        #expect(InstrumentWire.address("example.org") == nil)
        #expect(InstrumentWire.address(IPv4Address.loopback.debugDescription) == nil)
    }

    @Test func packetLayouts() throws {
        #expect(InstrumentWire.start == Data([0x5a, 0xa5, 0, 6, 5, 7, 0, 0x34, 0x68, 0x96]))
        #expect(InstrumentWire.stop == Data([0x5a, 0xa5, 0, 6, 5, 8, 0, 0x60, 0xb2, 0x96]))
        let data = Data([42, 0, 0, 0, 1, 0x65]).dropFirst()
        let nx = InstrumentWire.video(data, seconds: 0x12345678, model: .nx)
        #expect(nx == Data([0x5a,0xa5,0,21,3,5,0,0x12,0x34,0x56,0x78,0,0,0,5,0,0,0,0,0,1,0x65,0x38,0x52,0x96]))
        let hyper = InstrumentWire.video(data, seconds: 100, model: .hyper)
        #expect(hyper == Data([0x5a,0xa5,0,21,3,5,0,0,0,0,0,0,0,0,5,0,0,0,0,0,1,0x65,0xc6,0x51,0x96]))
        let two = try #require(InstrumentWire.video(Data(repeating: 2, count: 4097), seconds: 1, model: .nx))
        #expect(two.count == 4137 && two[16] == 1 && two[4116 + 6] == 1 && two[4116 + 16] == 0)
        #expect(InstrumentWire.video(Data(), seconds: 0, model: .nx) == nil)
        #expect(InstrumentWire.video(Data(count: InstrumentWire.maxUnit + 1), seconds: 0, model: .nx) == nil)
    }

    @Test(arguments: ProjectionQuality.allCases, InstrumentModel.allCases)
    func firstFrame(_ quality: ProjectionQuality, _ model: InstrumentModel) async throws {
        let encoder = try DashboardEncoder(quality: quality, model: model)
        defer { withExtendedLifetime(encoder) {} }
        let bitmap = try image(model)
        let data: Data = try await withCheckedThrowingContinuation { continuation in
            do { try encoder.encode(bitmap) { continuation.resume(with: $0) } }
            catch { continuation.resume(throwing: error) }
        }
        let bytes = Array(data)
        var types = [UInt8]()
        for i in 0..<max(0, bytes.count - 4) where bytes[i...i+3].elementsEqual([0, 0, 0, 1]) {
            types.append(bytes[i + 4] & 31)
        }
        #expect(types.suffix(3).elementsEqual([7, 8, 5]))
        #expect(!types.contains(9))
    }

    @MainActor @Test(arguments: [true, false])
    func waitsForFullReply(allow: Bool) async throws {
        let peer = try LocalDisplay()
        let client = WiFiProjection(model: .nx)
        defer { client.stop(); peer.close() }
        try await peer.connect(client)
        try await waitUntil { peer.bytes.count >= InstrumentWire.start.count }
        let link = try #require(peer.connection)
        let bitmap = try image(.nx)
        let response = allow ? accepted : refused
        link.send(content: heartbeat + response.prefix(8), completion: .idempotent)
        try await Task.sleep(for: .milliseconds(100))
        #expect(client.state == .starting)
        #expect(try !client.submit(bitmap))
        #expect(peer.bytes == InstrumentWire.start)
        link.send(content: response.suffix(3), completion: .idempotent)
        if !allow {
            try await waitUntil { client.state == .failed(.refused(2)) && peer.bytes.count >= 20 }
            #expect(peer.bytes == InstrumentWire.start + InstrumentWire.stop)
            return
        }
        try await waitUntil { client.state == .streaming }
        link.send(content: heartbeat, completion: .idempotent)
        try await waitUntil { client.heartbeats == 1 }
        #expect(throws: WiFiProjection.Failure.wrongDimensions) { try client.submit(image(.hyper)) }
        #expect(try client.submit(bitmap))
        #expect(try !client.submit(bitmap))
        try await waitUntil { client.sentFrames == 1 && peer.bytes.count >= 30 }
        #expect(peer.bytes.dropFirst(14).starts(with: [3, 5, 0]))
        client.stop()
        try await waitUntil { peer.bytes.suffix(10) == InstrumentWire.stop }
        #expect(client.state == .idle)
    }

    @MainActor @Test func legacyStartupAndStop() async throws {
        let peer = try LocalDisplay()
        let client = WiFiProjection(model: .hyper)
        defer { client.stop(); peer.close() }
        try await peer.connect(client)
        try await waitUntil { client.state == .streaming && peer.bytes.count >= 24 }
        #expect(peer.bytes == InstrumentWire.heartbeat + InstrumentWire.start)
        #expect(try client.submit(image(.hyper)))
        try await waitUntil { peer.bytes.count >= 44 }
        #expect(peer.bytes.dropFirst(28).starts(with: [3, 5, 0, 0, 0, 0, 0]))
        client.stop()
        try await waitUntil { peer.bytes.suffix(10) == InstrumentWire.stop }
    }
}

@MainActor private func waitUntil(_ condition: () -> Bool) async throws {
    for _ in 0..<250 {
        if condition() { return }
        try await Task.sleep(for: .milliseconds(20))
    }
    try #require(condition(), "Timed out waiting for the loopback display")
}

/// The listener is restricted to loopback. No Wi-Fi network or physical display is contacted.
@MainActor private final class LocalDisplay {
    let listener: NWListener
    var connection: NWConnection?
    var bytes = Data()
    var port: NWEndpoint.Port?

    init() throws {
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        listener = try NWListener(using: params)
        listener.newConnectionHandler = { [weak self] link in
            MainActor.assumeIsolated {
                guard let self else { link.cancel(); return }
                self.connection = link
                link.start(queue: .main)
                self.read(link)
            }
        }
        listener.stateUpdateHandler = { [weak self] state in
            MainActor.assumeIsolated {
                if case .ready = state { self?.port = self?.listener.port }
            }
        }
        listener.start(queue: .main)
    }

    func connect(_ client: WiFiProjection) async throws {
        try await waitUntil { self.port != nil }
        let target = try #require(port)
        try client.begin(NWConnection(host: .ipv4(.loopback), port: target, using: .tcp))
    }

    private func read(_ link: NWConnection) {
        link.receive(minimumIncompleteLength: 1, maximumLength: 32768) { [weak self] data, _, done, error in
            MainActor.assumeIsolated {
                guard let self else { return }
                if let data { self.bytes.append(data) }
                if !done && error == nil { self.read(link) }
            }
        }
    }

    func close() { connection?.cancel(); listener.cancel() }
}
