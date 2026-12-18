# 仪表投屏接入

[项目首页](README.md) · [Android 构建与权限](android/README.md) · [协议来源与致谢](THIRD_PARTY_NOTICES.md) · [使用边界](DISCLAIMER.md)

先在应用里绘制一张不含敏感信息的画面。蓝牙一次传一张 JPEG，Wi-Fi 连续发送 H.264 视频。两种方式都需要用户确认目标设备，组件不会自动截屏、配对或切换网络。

## 蓝牙图片

[InstrumentJpeg](android/src/main/java/ridekit/android/InstrumentJpeg.java) 把 **345 × 255** 的 Android 位图压缩为 JPEG。按 78、64、52、42、34 依次尝试质量档位，结果不超过 6000 字节时提前停止。高细节图片在最低档仍可能超过目标。若仪表限制图片大小，请减少细节并再次检查字节数。

[BleJpegTransfer](src/main/java/ridekit/BleJpegTransfer.java) 每个实例处理一张图片。已有 JPEG 时可直接使用 Java 核心库，调用方自行核对尺寸。构造函数仅检查图片首尾标记和分包边界。传入实际协商的 ATT MTU（26 至 517），不要用请求值代替。默认 MTU 23 无法容纳元数据包。

下面用 `offer` 表示已有的明文图片写入通道。只有通道接受当前包时才返回 `true`。这里的 `BleNotifications` 组件只接收通知，不能用作写入通道。

```java
import android.graphics.Bitmap;
import java.util.function.Predicate;
import ridekit.BleJpegTransfer;
import ridekit.android.InstrumentJpeg;

final class ImageTransfer {
    final BleJpegTransfer tx;

    ImageTransfer(Bitmap bitmap, int negotiatedMtu) {
        tx = new BleJpegTransfer(InstrumentJpeg.encode(bitmap), negotiatedMtu);
    }

    boolean sendNext(Predicate<byte[]> offer) {
        if (tx.awaitingAck() || tx.stage() == BleJpegTransfer.Stage.COMPLETE
                || tx.stage() == BleJpegTransfer.Stage.REJECTED) return false;
        if (!offer.test(tx.packet())) return false;
        tx.submitted();
        return true;
    }

    BleJpegTransfer.Ack onReply(byte[] completeFrame) {
        return tx.acknowledge(completeFrame);
    }
}
```

1. 在同一队列处理发送和回执。通道可写时调用一次 `sendNext`。写入未被接受时保留原包，等待下一次可写通知。
2. 准备包和元数据包各等一次回执。进入图片阶段后依次提交 `tx.chunkCount()` 个分包，仅在最后一包提交后等待图片回执。
3. 回执分段或合并到达时，先由接入方还原成完整单帧，再逐帧调用 `onReply`。`NEXT` 表示可继续发送，`COMPLETE` 表示本张已确认，`REJECTED` 表示本张失败。`IGNORED` 表示无关、过期或校验失败，保留原超时期限。
4. 接入方负责节流和超时。原应用采用约 20 毫秒的图片分包间隔，等待回执 4 秒，发送停滞 6 秒后结束。断开、超时或异步写入失败时丢弃该实例和未完成的回执，避免不同图片的回执混用。

## Wi-Fi 视频

用 Xcode 添加本仓库的 Swift 包，选择 `RideKitProjection` 产品。需要 Swift 6 工具链，目标为 iOS 16 或 macOS 13 及以上。iOS 应用在 `Info.plist` 中用 [NSLocalNetworkUsageDescription](https://developer.apple.com/documentation/bundleresources/information-property-list/nslocalnetworkusagedescription) 说明访问局域网的用途。用户先连接仪表所在的 Wi-Fi，再将确认过的私网 IPv4 地址传给 `start`。组件只使用 Wi-Fi 接口连接 TCP 端口 11119。

| `InstrumentModel` | 画面像素 | 会话行为 |
| --- | --- | --- |
| `.nx` · NX 风速 Pro 2026 | 800 × 480 | 等待启动成功回执，10 秒内未收到则结束。推流后连续 15 秒收不到仪表心跳时断开 |
| `.hyper` · NXT Hyper 2024 | 800 × 260 | 先发送一次心跳，约 350 毫秒后请求启动，发送成功后即可推流，不要求定期心跳 |

```swift
import CoreGraphics
import RideKitProjection

@MainActor
final class PreviewOutput {
    let display = WiFiProjection(model: .nx, quality: .standard)

    func start(address: String) throws {
        try display.start(address: address)
    }

    func render(_ image: CGImage) throws -> Bool {
        try display.submit(image)
    }

    func stop() {
        display.stop()
    }
}
```

保留同一个 `PreviewOutput` 实例。按 `display.model.width` 和 `height` 绘制方向正确的图片。由接入方按 `display.quality.framesPerSecond` 调度 `render`。`.standard` 的目标为 60 帧/秒、6 Mbps，`.lowPower` 为 10 帧/秒、1.5 Mbps。实际帧率受编码和链路速度影响。

- **状态**　从 `display.state` 读取连接进度。处于 `.streaming` 且上一帧发送完毕时才能接收新图。`render` 返回 `false` 时跳过这帧，避免积压。尺寸不符会抛出 `.wrongDimensions`。
- **传输**　组件通过 VideoToolbox 编码 H.264，转换为 Annex B 格式，按最多 4096 字节分片并添加 CRC。`sentFrames` 统计完成本地发送的帧，无法确认仪表是否显示。`heartbeats` 统计收到的有效心跳。
- **失败与退出**　连接超时为 10 秒，单帧处理与发送限时 5 秒。遇到 `.failed` 时停止供图，检查权限、网络、仪表模式和失败原因。用户退出、切换来源或应用离开前台时先停止供图，再调用 `stop()`。

## 验证范围

在仓库根目录运行 `sh check.sh --android` 可构建两个 JAR 并检查蓝牙分包、回执、校验和边界。位图压缩另在 Android 模拟器上用合成图验证。在 Mac 上运行 `xcrun swift test --disable-xctest` 可验证编码、回包解析，以及两种仪表模式的本机 TCP 会话。测试无需连接车辆。拆分后的代码尚未做实车验证。
