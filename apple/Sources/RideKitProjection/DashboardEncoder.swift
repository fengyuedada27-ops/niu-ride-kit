// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreGraphics
import VideoToolbox

public enum ProjectionQuality: CaseIterable {
    case standard, lowPower
    public var framesPerSecond: Int { self == .standard ? 60 : 10 }
    var bitrate: Int { self == .standard ? 6_000_000 : 1_500_000 }
}

final class DashboardEncoder {
    enum Failure: Error { case setup, buffer, malformedVideo, encode }
    private let session: VTCompressionSession
    private var index: Int64 = 0

    private let scale: CMTimeScale
    let model: InstrumentModel

    init(quality: ProjectionQuality, model: InstrumentModel) throws {
        self.model = model
        let frequency = quality.framesPerSecond
        scale = CMTimeScale(frequency)
        var output: VTCompressionSession?
        let config: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]
        ]
        guard VTCompressionSessionCreate(allocator: nil, width: Int32(model.width), height: Int32(model.height),
                    codecType: kCMVideoCodecType_H264, encoderSpecification: nil,
                    imageBufferAttributes: config as CFDictionary, compressedDataAllocator: nil,
                    outputCallback: nil, refcon: nil, compressionSessionOut: &output) == noErr,
              let output else { throw Failure.setup }
        session = output
        // Use a regular IDR interval and avoid frame reordering.
        let properties: [CFString: Any] = [
            kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_High_AutoLevel,
            kVTCompressionPropertyKey_RealTime: true,
            kVTCompressionPropertyKey_AllowFrameReordering: false,
            kVTCompressionPropertyKey_MaxKeyFrameInterval: frequency,
            kVTCompressionPropertyKey_ExpectedFrameRate: frequency,
            kVTCompressionPropertyKey_AverageBitRate: quality.bitrate
        ]
        guard VTSessionSetProperties(session, propertyDictionary: properties as CFDictionary) == noErr,
              VTCompressionSessionPrepareToEncodeFrames(session) == noErr else { throw Failure.setup }
    }

    deinit { VTCompressionSessionInvalidate(session) }

    func encode(_ image: CGImage, completion: @escaping (Result<Data, Error>) -> Void) throws {
        guard image.width == model.width, image.height == model.height else { throw Failure.buffer }
        var buffer: CVPixelBuffer?
        guard let pool = VTCompressionSessionGetPixelBufferPool(session),
              CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer) == kCVReturnSuccess,
              let buffer, CVPixelBufferLockBaseAddress(buffer, []) == kCVReturnSuccess else { throw Failure.buffer }
        do {
            defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
            let bitmap = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.noneSkipFirst.rawValue
            guard let ctx = CGContext(data: CVPixelBufferGetBaseAddress(buffer), width: model.width, height: model.height,
                                      bitsPerComponent: 8, bytesPerRow: CVPixelBufferGetBytesPerRow(buffer),
                                      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: bitmap) else { throw Failure.buffer }
            let bounds = CGRect(x: 0, y: 0, width: model.width, height: model.height)
            // A recycled pixel buffer must not show a previous image through transparency.
            ctx.setFillColor(CGColor(gray: 0, alpha: 1))
            ctx.fill(bounds)
            ctx.draw(image, in: bounds)
        }
        let result = VTCompressionSessionEncodeFrame(session, imageBuffer: buffer,
                presentationTimeStamp: CMTime(value: index, timescale: scale), duration: CMTime(value: 1, timescale: scale),
                frameProperties: nil, infoFlagsOut: nil) { status, flags, sample in
            guard status == noErr, !flags.contains(.frameDropped), let sample else {
                completion(.failure(Failure.encode))
                return
            }
            completion(Result { try Self.annexB(sample) })
        }
        guard result == noErr else { throw Failure.encode }
        index += 1
    }

    private static func annexB(_ sample: CMSampleBuffer) throws -> Data {
        guard let format = sample.formatDescription, let block = sample.dataBuffer else { throw Failure.malformedVideo }
        var sets = 0
        var length: Int32 = 0
        guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: 0,
            parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &sets,
            nalUnitHeaderLengthOut: &length) == noErr, (1...4).contains(length), sets >= 2 else {
            throw Failure.malformedVideo
        }
        let size = CMBlockBufferGetDataLength(block)
        guard size > 0, size <= InstrumentWire.maxUnit else { throw Failure.malformedVideo }
        var bytes = [UInt8](repeating: 0, count: size)
        guard CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: size, destination: &bytes) == noErr
        else { throw Failure.malformedVideo }
        var data = Data()
        let prefix: [UInt8] = [0, 0, 0, 1]
        var offset = 0
        var sentParameters = false
        while offset < size {
            guard offset + Int(length) <= size else { throw Failure.malformedVideo }
            var n = 0
            for _ in 0..<length { n = n * 256 + Int(bytes[offset]); offset += 1 }
            guard n > 0, offset + n <= size else { throw Failure.malformedVideo }
            let kind = bytes[offset] & 31
            if kind == 5 && !sentParameters {
                for k in 0..<sets {
                    var p: UnsafePointer<UInt8>?
                    var count = 0
                    guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: k,
                        parameterSetPointerOut: &p, parameterSetSizeOut: &count, parameterSetCountOut: nil,
                        nalUnitHeaderLengthOut: nil) == noErr, let p else { throw Failure.malformedVideo }
                    data.append(contentsOf: prefix)
                    data.append(p, count: count)
                }
                sentParameters = true
            }
            if kind != 9 {
                data.append(contentsOf: prefix)
                data.append(contentsOf: bytes[offset..<(offset+n)])
            }
            offset += n
        }
        return data
    }
}
