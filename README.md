# 电池仪表 · NIU Ride Kit

**解析电池、控制器和车辆状态，计算骑行能耗，向兼容仪表投送画面。**

[运行示例](#运行示例) · [支持范围](#支持范围) · [蓝牙鉴权](#蓝牙鉴权) · [仪表投屏](#仪表投屏) · [Android 接入](android/README.md) · [接入数据](#接入数据) · [常见问题](#常见问题) · [免责声明](DISCLAIMER.md) · [致谢](#致谢)

这里收录「电池仪表」Android 和 iOS 应用中可独立使用的组件。Java 核心库只依赖标准库，提供数据解析、骑行统计和蓝牙图片分包。Android 模块提供登录弹窗、BLE 通知、蓝牙鉴权、投屏启停和图片写入。Swift 包提供 Wi-Fi 视频投屏。三个模块可按需选用。

**使用边界**　登录结果和目标车辆的蓝牙密钥由接入方分别提供。本库不访问小牛账号服务，不获取或持久化密钥，不提供密钥导出、通用写入或控车功能。投屏只处理接入方提供的画面，不抓取手机屏幕。请在停车后确认目标仪表和画面内容，阅读[适用范围与免责声明](DISCLAIMER.md)。

## 运行示例

准备好 JDK 17 或更高版本，在仓库根目录使用 POSIX shell 执行以下命令。Windows 用户可使用 WSL。

```sh
sh check.sh
```

脚本在本机编译、测试并运行[示例](examples/ReadRide.java)，生成 `build/niu-ride-kit.jar`。不需要 Android SDK、车辆或网络。

```text
7 checks passed
3 session and notification checks passed
4 BLE JPEG checks passed
BMS   76%  52.0 V  10.0 A  520 W  spread 10 mV
LDJN  300 rpm  25.55 km/h (reference)
Ride  3.6 s covered  0.52 Wh net
```

示例用两次相隔 3.6 秒的 520 W 采样。全程功率不变，所以净耗电是 `520 × 3.6 ÷ 3600 = 0.52 Wh`。示例中的帧由程序构造，车速使用样车系数换算。

要在 Android 项目中使用，先安装 Android SDK Platform 35 并设置 `ANDROID_HOME`，再执行以下命令。脚本会同时构建核心库和 `build/niu-ride-kit-android.jar`。权限声明、接入示例和生命周期管理见 [Android 接入说明](android/README.md)。

```sh
sh check.sh --android
```

## 支持范围

| 数据源 | 输入 | 可以得到什么 | 验证边界 |
| --- | --- | --- | --- |
| [蚂蚁保护板](src/main/java/ridekit/AntProtocol.java) | 新版实时帧或经典版 140 字节帧，可分包 | SOC、总压、电流、功率、单体电压、压差、温度等 | 两种布局均有合成测试。字段可用性取决于板型和固件 |
| [LDJN 控制器](src/main/java/ridekit/LdjnProtocol.java) | 完整的 19 字节遥测回包 | 7 个原始字、转速、参考车速、母线与相线电流、电压、温度原值、刹车位 | 只识别对应帧头及 CRC。没有推断档位 |
| [骑行统计](src/main/java/ridekit/RideSession.java) | 同一数据源按时间排列的功率、电流和 SOC | 放电量、回充量、净耗电、安时、峰值和采样覆盖时间 | 只积分有连续采样的区间，不补算中断期间的能耗 |
| [原车状态](src/main/java/ridekit/NiuStatus.java) | 已知的 25 字节明文状态回包，可分包、合包 | 电门状态、报警声音开关 | 仅适用于指定的 18 字节状态载荷。相同长度的其他响应无法自动区分 |
| [会话状态](src/main/java/ridekit/LoginSession.java) · [登录弹窗](android/src/main/java/ridekit/android/LoginDialog.java) | 接入方返回的登录结果 | 防重复提交、失败重试、退出、过期和旧回调隔离 | 只保存内存状态，进程重启后从未登录开始 |
| [Android BLE](android/src/main/java/ridekit/android/BleNotifications.java) | 用户选定的设备及服务、特征 UUID | 扫描、连接、订阅通知和可选重连 | 仅接收 Notify 通知，连接成功不代表已通过设备认证 |
| [蓝牙鉴权](android/src/main/java/ridekit/android/BleSession.java) | 接入方持有的已授权连接、已订阅的 EA52 或 EA51 通道和 16 字节密钥 | 三轮握手、校验应答、响应仪表保活 | 仅当前连接有效。EA52 可继续投屏，EA51 仅提供鉴权和保活 |

上表组件取自「电池仪表」Android 1.0.28 正式版。自动化测试使用合成数据。另在两台 Android 16 模拟器间验证了扫描、连接、订阅、分包接收和断线重连。

## 蓝牙鉴权

**密钥须由接入方提供。** 登录弹窗不会获取蓝牙密钥。只需接收通知时，继续使用 `BleNotifications` 即可，它只写入通知配置描述符（CCCD），不会主动鉴权。

1. 在自己有权使用的设备上完成服务发现和通知订阅，按实际通道创建 `BleSession`。每条连接只用一个实例。
2. 用 `session.authenticate(key)` 提交目标车辆的 16 字节蓝牙密钥。调用返回后即可清空传入的临时数组。请勿把密钥、鉴权数据包或设备标识放入代码、日志和问题反馈。
3. 等待 `AUTHENTICATED`。EA52 可通过 `session.projection(mtu, results)` 创建投屏写入器，保活与投屏共用串行写入队列。失败或断线后关闭会话和连接，重新连接时重新鉴权。

见 [Android 鉴权示例](android/README.md#蓝牙鉴权)。`sh check.sh --android` 用临时生成的测试数据验证两种通道，无需提供真实密钥或连接车辆。拆出的鉴权组件已在模拟器间验证，尚未实车验证。

## 仪表投屏

| 方式 | 接入方提供 | 组件负责 |
| --- | --- | --- |
| [蓝牙投屏](android/src/main/java/ridekit/android/BleJpegWriter.java) · Android | 345 × 255 位图、已获授权且已订阅通知的 EA52 连接、实际协商的 MTU | 启动投屏、压缩、[分包](src/main/java/ridekit/BleJpegTransfer.java)、串行 GATT 写入、回执校验、超时处理、停止投屏和显示复位 |
| [Wi-Fi 视频](apple/Sources/RideKitProjection/WiFiProjection.swift) · iOS / macOS | 已连接的 Wi-Fi、仪表地址和连续的 `CGImage` | 建立 TCP 连接、启动投屏、编码 H.264、分片发送和处理心跳。支持 NX 风速 Pro 2026（800 × 480）和 NXT Hyper 2024（800 × 260）两种画面格式 |

**蓝牙投屏的调用顺序**

1. 连接准备好后转发系统回调，调用 `writer.startProjection()`。启动包写入成功后等待约 320 毫秒，收到 `PROJECTION_READY` 再供图。
2. 调用 `writer.send(bitmap)`。返回 `true` 表示已接收发送任务，收到 `CONFIRMED` 才表示仪表已确认收图。
3. 先停止供图，再调用 `writer.stopProjection()`。写入器取消待发分片，依次写入退出和显示复位报文。收到 `PROJECTION_STOPPED` 后可重新启动，或调用 `close()` 并释放连接。

启停事件表示本地流程完成，无法确认仪表实际显示的画面。**`close()` 只取消本地任务**，不能代替正常停止。已有投屏会话的应用可以继续直接调用 `send`，由应用自行启停。纯 Java 的 `BleJpegTransfer` 不访问蓝牙。

蓝牙投屏逻辑取自 Android 1.0.28，Wi-Fi 投屏逻辑取自 iOS 1.0.3。**拆出的组件尚未做实车验证。** 已在两台 Android 16 模拟器之间通过 GATT 验证投屏启停、连续发图和传输中停止，接收端重组、解码并逐字节核对 JPEG。两种视频格式已在本机回环连接中验证，并用独立解码器检查输出。车型名称用于区分协议和尺寸，具体兼容性取决于仪表和固件。

见[投屏接入指南](PROJECTION.md)，内含 Java 和 Swift 示例、回执处理及故障排查。`sh check.sh` 测试分包和回执，`sh check.sh --android` 另行编译写入器并测试启停顺序和固定报文。两个命令都不会连接设备。在装有 Xcode 和 Swift 6 工具链的 Mac 上，从仓库根目录运行 Wi-Fi 投屏测试。

```sh
xcrun swift test --disable-xctest
```

## 接入数据

每条保护板数据流使用一个 `AntProtocol` 实例。下面的 `bytes` 是调用方已经取得的一段通知数据，`elapsedMs` 来自单调时钟。每次收到数据时重复调用 `append`，保留同一个解析器和行程实例。

```java
import ridekit.AntProtocol;
import ridekit.RideSession;

class Trip {
    final AntProtocol decoder = new AntProtocol();
    final RideSession ride;

    Trip(long wallMs, long elapsedMs) {
        ride = new RideSession(wallMs, elapsedMs);
    }

    void onBytes(long elapsedMs, byte[] bytes) {
        var reading = decoder.append(bytes);
        if (reading == null) return;
        ride.sample("pack-A", elapsedMs, reading.signedWatts(),
                reading.signedAmps(), reading.soc);
    }
}
```

- **电流方向**　`signedWatts()` 和 `signedAmps()` 约定放电为正、回充为负。设备明确报告方向时优先采用该方向。`snapshot(elapsedMs).netWh()` 等于放电 Wh 减去回充 Wh，可为负数。
- **分包与合包**　`append` 每次接收一段通知，内部缓冲为 1024 字节。一次收到多帧时返回最后一条有效读数。需要逐帧处理时使用 `AntProtocol.Diagnostics.decoded`，并由调用方提供对应的采样时间。不要重复计入最后一帧。
- **采样时间**　创建 `RideSession` 时依次传入行程开始时的系统时间戳和单调时钟读数，单位均为毫秒。`sample` 使用同一单调时钟和本地数据源代号。相邻采样相隔 5 秒及以上时跳过该区间。断流时调用 `decoder.reset()` 和 `ride.markGap()`，更换电池时新建行程。
- **参考车速**　`LdjnProtocol.decode(frame)` 需要完整回包。`rpm()` 返回原始转速，`speedKmh()` 使用样车系数 `rpm × 0.08517`，超过 198 km/h 返回 `null`。其他轮径或传动比请用 `rpm()` 和自己的标定值换算。

## 常见问题

| 现象 | 先检查 |
| --- | --- |
| `append` 返回 `null` | 分包可能尚未收齐，也可能报文损坏或格式不符。保留实例继续接收，用 `Diagnostics.parsed` 查看校验结果 |
| 读数是零或空值 | 真实零转速、零电量会保留。缺少有效探头或不足两个有效单体时，相应温度或压差可以是 `null` |
| 记录了 10 分钟，能耗只覆盖 8 分钟 | 比较 `durationMillis()` 与 `coveredMillis()`，检查断流、暂停、数据源变化和重复时间戳 |
| 已经进入 `LISTENING`，但没有读数 | 确认目标特征会主动通知，且数据与解析器匹配。外设重启后重连连续超时，可重新扫描并选择设备 |
| 没有收到 `AUTHENTICATED` | 检查所选通道、通知订阅、写入回调和系统时间。超时无法单独证明密钥有误。组件不会自动换通道或重试密钥 |
| 登录后没有车辆列表 | 本库只处理表单和会话状态，不访问账号或车辆接口 |
| 编译提示不支持版本 17 | 用 `javac -version` 和 `java -version` 确认两者都指向 JDK 17 或更高版本 |

## 反馈与贡献

欢迎提交能稳定复现问题的最小测试。请写明设备系列、固件版本范围、预期值和实际值，附上人工构造的示例。**请勿上传真实抓包、设备地址、序列号、账号、密钥或行程轨迹。** 修改后运行 `sh check.sh`，确认示例与测试通过。

## 致谢

- 感谢 [lswlc33/maibms](https://github.com/lswlc33/maibms) 对蚂蚁保护板新版实时帧的整理。
- 感谢 [syssi/esphome-ant-bms](https://github.com/syssi/esphome-ant-bms/tree/main/components/ant_bms_old_ble) 提供经典版协议的实现参考。
- 感谢 [BaesTheorem/niu-kqi](https://github.com/BaesTheorem/niu-kqi) 对小牛云端账号接口、蓝牙通信协议及寄存器字段的公开研究，为「电池仪表」的协议分析与功能适配提供了参考。
- 感谢 [LuoJuly/Carwithin_NIU](https://github.com/LuoJuly/Carwithin_NIU) 分享小牛仪表投屏和车型适配经验。「电池仪表」的 Wi-Fi 投屏参考了其 [iOS 1.5.32 niu.6](https://github.com/LuoJuly/Carwithin_NIU/releases/tag/ios-v1.5.32-niu.6)。本页也借鉴了该项目区分支持范围与实测结果的写法。
- 感谢 [DestroyerNo18/Carwithin-NX2026pro5inch](https://github.com/DestroyerNo18/Carwithin-NX2026pro5inch) 分享 NX 仪表 Wi-Fi TCP 投屏方案，感谢 [xmz28/CarWithin](https://github.com/xmz28/CarWithin) 提供原始投屏框架。
- 感谢 [Xing08](https://github.com/loyekozej483-design/shoujiyibiao) 分享小牛 NXT 仪表蓝牙图片投屏的实现。各项目与本仓库的关系见[第三方说明](THIRD_PARTY_NOTICES.md)。

## 许可

本仓库的自有代码使用 [GNU AGPL 3.0](LICENSE)（`AGPL-3.0-only`）。上游内容保留各自的许可与版权声明，详见[第三方说明](THIRD_PARTY_NOTICES.md)。许可范围仅限本仓库提供的内容。
