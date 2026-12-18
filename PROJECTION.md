# 仪表投屏接入

[项目首页](README.md) · [Android 构建与权限](android/README.md) · [协议来源与致谢](THIRD_PARTY_NOTICES.md) · [使用边界](DISCLAIMER.md)

先在应用里绘制一张不含敏感信息的画面。蓝牙一次传一张 JPEG，Wi-Fi 连续发送 H.264 视频。两种方式都需要用户确认目标设备，组件不会自动截屏、配对或切换网络。

## 蓝牙图片

### Android 直接写入

[构建两个 JAR 并声明蓝牙权限](android/README.md)。接入方需要一个用户已确认、已授权且处于收图状态的 EA52 连接。完成服务发现、MTU 协商和通知订阅后再创建 [BleJpegWriter](android/src/main/java/ridekit/android/BleJpegWriter.java)。它不建立连接，不启动导航，也不执行鉴权。仅用 `BleNotifications` 订阅车况无法满足这些条件。

写入器固定匹配 EA52 服务及其通知、写入特征，要求支持 Notify、Write 和 Write Without Response。传入 `onMtuChanged` 成功返回的实际 MTU（26 至 517）。默认值 23 无法容纳元数据包。连接不匹配或 MTU 越界时，构造函数抛出 `IllegalArgumentException`。

把下面的转发逻辑合入接入方现有的 [BluetoothGattCallback](https://developer.android.com/reference/android/bluetooth/BluetoothGattCallback)。每次连接使用独立实例。将创建、发送、结果处理和关闭放在同一个带 `Looper` 的线程上。位图在调用时同步压缩，连续投屏建议用 `HandlerThread`。系统回调可以从其他线程转发。

```java
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothProfile;
import android.graphics.Bitmap;
import android.os.Build;
import java.util.function.Consumer;
import ridekit.android.BleJpegWriter;

final class ImageTransfer extends BluetoothGattCallback {
    private volatile BleJpegWriter writer;

    void ready(BluetoothGatt gatt, int mtu, Consumer<BleJpegWriter.Result> result) {
        writer = new BleJpegWriter(gatt, mtu, result);
    }

    boolean send(Bitmap image) {
        return writer.send(image);
    }

    @Override public void onCharacteristicWrite(BluetoothGatt gatt,
            BluetoothGattCharacteristic channel, int status) {
        if (writer != null) writer.onCharacteristicWrite(gatt, channel, status);
    }

    @Override public void onCharacteristicChanged(BluetoothGatt gatt,
            BluetoothGattCharacteristic channel, byte[] value) {
        if (writer != null) writer.onCharacteristicChanged(gatt, channel, value);
    }

    @SuppressWarnings("deprecation")
    @Override public void onCharacteristicChanged(BluetoothGatt gatt,
            BluetoothGattCharacteristic channel) {
        if (Build.VERSION.SDK_INT < 33) onCharacteristicChanged(gatt, channel, channel.getValue());
    }

    @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
        if (writer != null && (status != BluetoothGatt.GATT_SUCCESS
                || state == BluetoothProfile.STATE_DISCONNECTED)) writer.onDisconnected(gatt);
    }

    @Override public void onServiceChanged(BluetoothGatt gatt) {
        if (writer != null) writer.onDisconnected(gatt);
    }

    void stop() {
        if (writer != null) writer.close();
    }
}
```

1. 连接就绪后调用一次 `ready`。此时不应有其他待完成的 GATT 操作。发送期间由写入器独占该连接的操作队列，避免错误归属其他操作的回调。
2. 用 `send` 提交一张 **345 × 255** 位图。尺寸错误会抛出 `IllegalArgumentException`。返回 `false` 表示忙，本次画面不会排队，也不会产生结果回调。返回 `true` 后等待 `result`，不要循环重试。
3. 写入器只发送准备包、元数据包和 JPEG 分片。准备包、元数据包和末片使用带响应写入，需同时收到系统写入成功和仪表回执，两者顺序不限。中间分片使用无响应写入，等系统写入回调成功后约 20 毫秒再发下一片。
4. Android 13 及以上通过[带字节数组的写入接口](https://developer.android.com/reference/android/bluetooth/BluetoothGatt)提交，仅在系统明确返回忙时重试。旧版接口返回 `false` 时也会重试。每次间隔 40 毫秒，最多重试两次。已提交的包不会自动重发。

| 结果 | 处理 |
| --- | --- |
| `CONFIRMED` | 仪表确认收到整张图片。可发送下一张，回执无法证明画面已上屏 |
| `REJECTED` | 仪表未接受本张图片。检查仪表模式和图片大小，再决定是否提交新图 |
| `WRITE_TIMEOUT` / `ACK_TIMEOUT` | 单包等待系统写入结果超过 3.5 秒，或本阶段等待有效仪表回执超过 4 秒。无关或损坏的回执不会延长等待 |
| `WRITE_FAILED` / `PERMISSION` / `DISCONNECTED` | 写入失败、缺少连接权限、连接断开或服务已失效。检查权限和连接状态 |
| `CANCELLED` | 主动调用 `stop()` 取消了未完成的图片 |

除确认和拒绝外，其他结果均会关闭写入器。关闭后继续 `send` 会抛出 `IllegalStateException`。先停止供图并调用 `stop()`，再由接入方释放 GATT 连接。超时、写入失败或掉线后使用新连接和新写入器，避免上一条连接的延迟回调影响下一张图。

### 只处理图片数据

- [InstrumentJpeg](android/src/main/java/ridekit/android/InstrumentJpeg.java) 按 78、64、52、42、34 依次尝试 JPEG 质量档位，结果不超过 6000 字节时提前停止。高细节图片在最低档仍可能超过目标。
- 已有 JPEG 时可以单独使用 Java 类 [BleJpegTransfer](src/main/java/ridekit/BleJpegTransfer.java)，每张图片创建一个实例并自行核对尺寸。`packet()` 获取下一包，`needsWriteResponse()` 指示写入方式。只有传输层接受当前包后才调用一次 `submitted()`。
- `awaitingAck()` 为真时等待回执。用 `appendAck` 输入分段或合并到达的通知，或用 `acknowledge` 输入完整单帧。`NEXT` 允许进入下一阶段，`COMPLETE` 和 `REJECTED` 结束本张，`IGNORED` 保留原超时期限。单用 Java 类时，节流、超时和传输均由调用方负责。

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

在仓库根目录运行 `sh check.sh --android` 可构建两个 JAR 并检查蓝牙分包、写入方式、分段回执、校验和边界。脚本不会发起蓝牙连接。

另在两台 Android 16 模拟器之间用系统 GATT 接口连续发送两张合成图片。协商 MTU 为 517，每张 JPEG 为 7425 字节，分成 16 个图片分片，连同准备和元数据共 18 次写入。接收端解码并逐字节比对通过。另用模拟断线和回调注入检查拒绝、取消、写入失败、写入超时和回执超时。旧版 Android 写入接口尚未在设备上验证。

在 Mac 上运行 `xcrun swift test --disable-xctest` 可验证编码、回包解析，以及两种仪表模式的本机 TCP 会话。拆分后的代码尚未做实车验证。
