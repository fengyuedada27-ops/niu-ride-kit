# 仪表投屏接入

[项目首页](README.md) · [Android 构建与权限](android/README.md) · [协议来源与致谢](THIRD_PARTY_NOTICES.md) · [使用边界](DISCLAIMER.md)

先在应用里绘制一张不含敏感信息的画面。蓝牙一次传一张 JPEG，Wi-Fi 连续发送 H.264 视频。两种方式都需要用户确认目标设备，组件不会自动截屏、配对或切换网络。

## 蓝牙投屏

### Android 连接准备

[构建两个 JAR 并声明蓝牙权限](android/README.md)。接入方需要一个用户已确认、已授权的 EA52 连接。完成服务发现、MTU 协商和通知订阅后，按已有的鉴权方式选择一种接入路径。

- **由本库鉴权**　按 [BleSession 示例](android/README.md#蓝牙鉴权)传入自备密钥，或让[车主登录组件](android/README.md#车主登录与取钥)为所选车辆取钥并发起握手。收到 `AUTHENTICATED` 后调用 `session.projection(mtu, results)`，把所有 GATT 回调只转发给 `session`。保活应答与投屏会串行写入。跳过下面的直接构造示例。
- **由应用鉴权**　如果应用已完成鉴权，按下方示例直接创建 [BleJpegWriter](android/src/main/java/ridekit/android/BleJpegWriter.java)，由应用负责保活。不要在同一连接上同时创建两种写入器。

`BleNotifications` 只订阅通知。EA51 支持鉴权、保活和[只读车况](android/README.md#原车蓝牙只读车况)，无法创建投屏写入器。EA52 上请先读完车况再创建投屏写入器。已用 `startProjection()` 开启投屏时，先调用 `stopProjection()` 并等待 `PROJECTION_STOPPED`，再读取车况。

写入器固定匹配 EA52 服务及其通知、写入特征，要求支持 Notify、Write 和 Write Without Response。传入 `onMtuChanged` 成功返回的实际 MTU（26 至 517）。默认值 23 无法容纳元数据包。连接不匹配或 MTU 越界时，构造函数抛出 `IllegalArgumentException`。

把下面的转发逻辑合入接入方现有的 [BluetoothGattCallback](https://developer.android.com/reference/android/bluetooth/BluetoothGattCallback)。每次连接使用独立实例。将创建、启停、发送、结果处理和关闭放在同一个带 `Looper` 的线程上。位图在调用时同步压缩，连续投屏建议用 `HandlerThread`。系统回调可以从其他线程转发。

```java
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothProfile;
import android.graphics.Bitmap;
import android.os.Build;
import java.util.function.Consumer;
import ridekit.android.BleJpegWriter;

final class ImageTransfer extends BluetoothGattCallback implements AutoCloseable {
    private volatile BleJpegWriter writer;

    void ready(BluetoothGatt gatt, int mtu, Consumer<BleJpegWriter.Result> result) {
        writer = new BleJpegWriter(gatt, mtu, result);
    }

    boolean start() {
        return writer.startProjection();
    }

    boolean send(Bitmap image) {
        return writer.send(image);
    }

    boolean stop() {
        return writer.stopProjection();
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

    @Override public void close() {
        if (writer != null) writer.close();
    }
}
```

### 启动、发图和停止

1. **连接就绪**　调用一次示例的 `ready` 并提供 `result` 回调。确认其他 GATT 操作已完成。启停和发图期间让写入器独占该连接的操作队列，避免把别的操作的写入结果当成本次回调。
2. **进入投屏**　用户确认后调用 `start()`。启动包写入成功后，写入器留出约 320 毫秒让仪表切换模式。收到 `PROJECTION_READY` 再供图。重复启动或正在发图时调用启动方法会返回 `false`。
3. **发送图片**　用 `send` 提交一张 **345 × 255** 位图。尺寸错误会抛出 `IllegalArgumentException`。忙碌、正在切换模式或已停止时返回 `false`，本次图片不会排队，也不会产生回调。返回 `true` 后等待图片结果。
4. **退出投屏**　先停止供图，再调用 `stop()`。尚未提交的启动包会被直接取消。若有图片未完成，写入器丢弃剩余分片并回调 `CANCELLED`。已提交给 Android 的写入仍需等系统回调，随后依次发送退出和显示复位两个固定包。停止过程中无需等图片回执。
5. **释放或重启**　等 `PROJECTION_STOPPED` 再调用 `close()` 并释放 GATT，或在原连接上重新调用 `start()`。直接 `close()` 只取消本地工作，不发送退出包。不要在 `stop()` 后立即关闭连接。

`stopProjection()` 只处理当前写入器发起的投屏。重复停止或未启动时返回 `false`，不会产生新的回调。停止尚未提交的启动任务时，`PROJECTION_STOPPED` 可能在调用返回前触发。停止传图时，`CANCELLED` 只对应被取消的图片，仍需等待停止结果。

**兼容已有用法**　如果应用自己负责启停且仪表已经可以收图，创建写入器后继续直接调用 `send` 即可。这个路径不会自动切换显示模式。原有 `Result` 枚举新增两个投屏事件，使用穷举式 `switch` 的调用方请补齐对应分支。

### 写入与回执

投屏启停使用[固定报文](android/src/main/java/ridekit/android/ProjectionStep.java)和带响应的 GATT 写入。现有协议的通用写入回执无法唯一对应某次启停，组件仅报告本地写入流程，不判断屏幕当前显示的内容。

图片的准备包、元数据包和末片使用带响应写入，需同时收到系统写入成功和仪表图片回执，两者顺序不限。中间分片使用无响应写入，等系统写入回调成功后约 20 毫秒再发下一片。

Android 13 及以上通过[带字节数组的写入接口](https://developer.android.com/reference/android/bluetooth/BluetoothGatt)提交，仅在系统明确返回忙时重试。旧版接口返回 `false` 时也会重试。每次间隔 40 毫秒，最多重试两次。已提交的包不会自动重发。

| 结果 | 处理 |
| --- | --- |
| `PROJECTION_READY` | 启动包写入成功，切换等待结束，可以供图 |
| `PROJECTION_STOPPED` | 退出和显示复位写入完成，或启动包在提交前已取消 |
| `CONFIRMED` | 仪表确认收到整张图片。可发送下一张，回执无法证明画面已上屏 |
| `REJECTED` | 仪表未接受本张图片。检查仪表模式和图片大小，再决定是否提交新图 |
| `ACK_TIMEOUT` | 等待有效图片回执超过 4 秒。若由写入器启动，请停止供图并调用 `stopProjection()` 收尾。只发图片的旧用法会直接关闭写入器 |
| `WRITE_TIMEOUT` | 单包等待系统写入结果超过 3.5 秒。当前写入状态不明，停止后续写入 |
| `WRITE_FAILED` / `PERMISSION` / `DISCONNECTED` | 写入失败、缺少连接权限、连接断开或服务已失效。检查权限和连接状态 |
| `CANCELLED` | 停止投屏取消了未完成的图片，或 `close()` 取消了本地任务 |

写入失败、写入超时、缺少权限或断线会关闭写入器。此时不要等待 `PROJECTION_STOPPED`，请释放连接并核对仪表实际状态。关闭后继续启停或发图会抛出 `IllegalStateException`。恢复时使用新连接和新写入器，避免上一条连接的延迟回调影响下一次投屏。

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

在仓库根目录运行 `sh check.sh --android` 可构建两个 JAR 并检查投屏启停顺序、固定报文、蓝牙分包、写入方式、分段回执和校验。脚本不会发起蓝牙连接。

另在两台 Android 16 模拟器之间用系统 GATT 接口启动投屏、连续发送两张合成图片并停止。协商 MTU 为 517，每张 JPEG 为 7425 字节，分成 16 个图片分片。每张图片连同准备和元数据共 18 次写入，加上启动、退出和显示复位，接收端共收到 39 次写入，图片解码及逐字节比对通过。另验证了启动中停止、传图中停止、重新启动、只发图、断线、写入失败和超时。旧版 Android 写入接口尚未在设备上验证。

在 Mac 上运行 `xcrun swift test --disable-xctest` 可验证编码、回包解析，以及两种仪表模式的本机 TCP 会话。拆分后的代码尚未做实车验证。
