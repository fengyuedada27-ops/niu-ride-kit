// SPDX-License-Identifier: AGPL-3.0-only
import CoreGraphics
import Foundation
import Network

/// A single display connection. The host supplies rendered images and owns the render clock.
@MainActor
public final class WiFiProjection {
    public enum Failure: Error, Equatable {
        case invalidAddress, alreadyActive, wrongDimensions
        case disconnected, connectionTimeout, startTimeout, refused(UInt8)
        case malformedReply, heartbeatTimeout, encoding, sendTimeout
    }

    public enum State: Equatable {
        case idle, connecting, starting, streaming, failed(Failure)
    }

    public let model: InstrumentModel
    public let quality: ProjectionQuality
    public private(set) var state = State.idle
    public private(set) var sentFrames = 0
    public private(set) var heartbeats = 0

    private var link: NWConnection?
    private var reader = InstrumentWire.Reader()
    private var encoder: DashboardEncoder?
    private var watchdog: Timer?
    private var deadline: TimeInterval = 0
    private var sendingSince: TimeInterval?
    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    public init(model: InstrumentModel, quality: ProjectionQuality = .standard) {
        self.model = model
        self.quality = quality
    }

    deinit {
        watchdog?.invalidate()
        link?.cancel()
    }

    /// Use a numeric address on the Wi-Fi network already selected by the user.
    public func start(address: String) throws {
        guard let ip = InstrumentWire.address(address) else { throw Failure.invalidAddress }
        let options = NWParameters.tcp
        options.requiredInterfaceType = .wifi
        try begin(NWConnection(host: .ipv4(ip), port: InstrumentWire.port, using: options))
    }

    func begin(_ socket: NWConnection) throws {
        guard link == nil else { throw Failure.alreadyActive }
        link = socket
        reader = InstrumentWire.Reader()
        sentFrames = 0
        heartbeats = 0
        state = .connecting
        deadline = now + 10
        let timer = Timer(timeInterval: 0.25, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.checkTimeout() }
        }
        watchdog = timer
        RunLoop.main.add(timer, forMode: .common)
        // Network.framework delivers state, receive and send callbacks on this queue.
        socket.stateUpdateHandler = { [weak self, weak socket] status in
            MainActor.assumeIsolated {
                guard let self, let socket, self.link === socket else { return }
                switch status {
                case .ready where self.state == .connecting: self.ready(socket)
                case .failed, .cancelled: self.end(.disconnected)
                default: break
                }
            }
        }
        socket.start(queue: .main)
    }

    private func send(_ data: Data, over socket: NWConnection,
                      then: @escaping @MainActor (WiFiProjection, NWConnection) -> Void) {
        socket.send(content: data, completion: .contentProcessed { [weak self, weak socket] error in
            MainActor.assumeIsolated {
                guard let self, let socket, self.link === socket else { return }
                guard error == nil else { self.end(.disconnected); return }
                then(self, socket)
            }
        })
    }

    private func ready(_ socket: NWConnection) {
        if model.strict {
            requestStart(socket)
        } else {
            send(InstrumentWire.heartbeat, over: socket) { client, link in
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak client, weak link] in
                    guard let client, let link, client.link === link else { return }
                    client.requestStart(link)
                }
            }
        }
    }

    private func requestStart(_ socket: NWConnection) {
        guard state == .connecting else { return }
        guard now < deadline else { end(.connectionTimeout); return }
        state = .starting
        deadline = now + 10
        send(InstrumentWire.start, over: socket) { client, link in
            if !client.model.strict { client.startVideo() }
            if client.link === link { client.receive(link) }
        }
    }

    private func startVideo() {
        guard now < deadline else { end(.startTimeout); return }
        do {
            encoder = try DashboardEncoder(quality: quality, model: model)
            deadline = now + model.timeout
            state = .streaming
        } catch {
            end(.encoding)
        }
    }

    private func receive(_ socket: NWConnection) {
        socket.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self, weak socket] data, _, done, error in
            MainActor.assumeIsolated {
                guard let self, let socket, self.link === socket else { return }
                guard error == nil, !done, let data, !data.isEmpty else { self.end(.disconnected); return }
                self.checkTimeout()
                guard self.link === socket else { return }
                do {
                    for reply in try self.reader.accept(data) {
                        switch reply {
                        case .started where self.state == .starting:
                            self.startVideo()
                            guard self.link === socket else { return }
                        case .refused(let code): self.end(.refused(code)); return
                        case .heartbeat where self.state == .streaming:
                            self.heartbeats += 1
                            self.deadline = self.now + self.model.timeout
                        default: break
                        }
                    }
                } catch {
                    self.end(.malformedReply)
                    return
                }
                self.receive(socket)
            }
        }
    }

    private func checkTimeout() {
        guard link != nil else { return }
        if now >= deadline {
            switch state {
            case .connecting: end(.connectionTimeout)
            case .starting: end(.startTimeout)
            case .streaming: end(.heartbeatTimeout)
            default: break
            }
        } else if let sendingSince, now - sendingSince >= 5 {
            end(.sendTimeout)
        }
    }

    /// Submit at the selected frame rate. Returns false when busy or waiting for the display.
    /// No queue of old images is retained. A successful submission does not imply display delivery.
    @discardableResult
    public func submit(_ image: CGImage) throws -> Bool {
        checkTimeout()
        guard let socket = link, let encoder, state == .streaming, sendingSince == nil else { return false }
        guard image.width == model.width, image.height == model.height else { throw Failure.wrongDimensions }
        sendingSince = now
        do {
            try encoder.encode(image) { [weak self, weak socket] result in
                DispatchQueue.main.async {
                    guard let self, let socket, self.link === socket else { return }
                    self.checkTimeout()
                    guard self.link === socket else { return }
                    let seconds = UInt32(truncatingIfNeeded: Int(Date().timeIntervalSince1970))
                    guard case let .success(unit) = result,
                          let data = InstrumentWire.video(unit, seconds: seconds, model: self.model)
                    else { self.end(.encoding); return }
                    self.send(data, over: socket) { client, _ in
                        client.sentFrames += 1
                        client.sendingSince = nil
                    }
                }
            }
        } catch {
            end(.encoding)
            throw Failure.encoding
        }
        return true
    }

    /// Stop submitting images before switching the screen source or leaving the foreground.
    public func stop() { end(nil) }

    private func end(_ failure: Failure?) {
        let started = state == .starting || state == .streaming
        state = failure.map(State.failed) ?? .idle
        guard let socket = link else { return }
        link = nil
        socket.stateUpdateHandler = nil
        watchdog?.invalidate()
        watchdog = nil
        sendingSince = nil
        encoder = nil
        if started, case .ready = socket.state {
            socket.send(content: InstrumentWire.stop, completion: .contentProcessed { _ in socket.cancel() })
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { socket.cancel() }
        } else {
            socket.cancel()
        }
    }
}
