# 电池仪表 · NIU Ride Kit

**用 Java 离线解析蚂蚁保护板和 LDJN 控制器数据，计算一趟骑行的放电、回充与净耗电。**

[运行示例](#运行示例) · [支持范围](#支持范围) · [接入数据](#接入数据) · [常见问题](#常见问题) · [免责声明](DISCLAIMER.md) · [致谢](#致谢)

这是「电池仪表」Android App 的部分开源代码。三个模块仅依赖 Java 标准库，可接入已有的数据源，也可直接运行合成样本。仓库提供源码、示例和测试，不提供手机安装包、设备连接或车辆控制功能。

## 运行示例

准备好 JDK 17 或更高版本，在仓库根目录使用 POSIX shell 执行以下命令。Windows 用户可使用 WSL。

```sh
sh check.sh
```

脚本在本机编译、测试并运行[示例](examples/ReadRide.java)，生成 `build/niu-ride-kit.jar`。不需要 Android SDK、车辆或网络。

```text
7 checks passed
BMS   76%  52.0 V  10.0 A  520 W  spread 10 mV
LDJN  300 rpm  25.55 km/h (reference)
Ride  3.6 s covered  0.52 Wh net
```

示例用两次相隔 3.6 秒的 520 W 采样。全程功率不变，所以净耗电是 `520 × 3.6 ÷ 3600 = 0.52 Wh`。示例中的帧由程序构造，车速使用样车系数换算。

## 支持范围

| 数据源 | 输入 | 可以得到什么 | 验证边界 |
| --- | --- | --- | --- |
| [蚂蚁保护板](src/main/java/ridekit/AntProtocol.java) | 新版实时帧或经典版 140 字节帧，可分包 | SOC、总压、电流、功率、单体电压、压差、温度等 | 两种布局均有合成测试。字段可用性取决于板型和固件 |
| [LDJN 控制器](src/main/java/ridekit/LdjnProtocol.java) | 完整的 19 字节遥测回包 | 7 个原始字、转速、参考车速、母线与相线电流、电压、温度原值、刹车位 | 只识别对应帧头及 CRC。没有推断档位 |
| [骑行统计](src/main/java/ridekit/RideSession.java) | 同一数据源按时间排列的功率、电流和 SOC | 放电量、回充量、净耗电、安时、峰值和采样覆盖时间 | 只积分有连续采样的区间，不补算中断期间的能耗 |

这三部分取自 Android 1.0.28 的正式版代码，独立整理了包名、可见性和依赖。测试覆盖数据解析与计算，不能据此推定其他车型或固件兼容。使用前请阅读[适用范围与免责声明](DISCLAIMER.md)。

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
| 编译提示不支持版本 17 | 用 `javac -version` 和 `java -version` 确认两者都指向 JDK 17 或更高版本 |

## 反馈与贡献

欢迎提交能稳定复现问题的最小测试。请写明设备系列、固件版本范围、预期值和实际值，附上人工构造的示例。**请勿上传真实抓包、设备地址、序列号、账号、密钥或行程轨迹。** 修改后运行 `sh check.sh`，确认示例与测试通过。

## 致谢

- 感谢 [lswlc33/maibms](https://github.com/lswlc33/maibms) 对蚂蚁保护板新版实时帧的整理。
- 感谢 [syssi/esphome-ant-bms](https://github.com/syssi/esphome-ant-bms/tree/main/components/ant_bms_old_ble) 提供经典版协议的实现参考。

以下两项致谢涉及「电池仪表」App 的研究与适配。当前开源库不含账号登录、原车蓝牙连接或仪表投屏代码。

- 感谢 [BaesTheorem/niu-kqi](https://github.com/BaesTheorem/niu-kqi) 对小牛云端账号接口、蓝牙通信协议及寄存器字段的公开研究，为「电池仪表」的协议分析与功能适配提供了参考。
- 感谢 [LuoJuly/Carwithin_NIU](https://github.com/LuoJuly/Carwithin_NIU) 在小牛仪表投屏、车型适配及 Wi-Fi 直连方面的开源探索与经验分享。本页也借鉴了该项目区分设备支持范围与实测结果的写法。

## 许可

本仓库的自有代码使用 [GNU AGPL 3.0](LICENSE)（`AGPL-3.0-only`）。上游内容保留各自的许可与版权声明，详见[第三方说明](THIRD_PARTY_NOTICES.md)。许可范围仅限本仓库提供的内容。
