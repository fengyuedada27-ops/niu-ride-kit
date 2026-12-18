# 第三方许可与来源

[返回项目首页](README.md) · [项目许可](LICENSE)

本项目的自有实现采用 GNU Affero General Public License 第 3 版（`AGPL-3.0-only`）。下列来源的版权与许可声明随源码和本地构建的 JAR 一并保留。

| 来源 | 用途与改动 | 许可 |
| --- | --- | --- |
| [lswlc33/maibms](https://github.com/lswlc33/maibms/tree/bc555842883182606e613777ae7481c8c0cea7cf) | `AntProtocol.java` 的新版实时帧结构、校验和字段布局参考该实现，适配为独立 Java 解析器 | [MIT](LICENSES/maibms-MIT.txt) · Copyright (c) 2026 lswlc33 |
| [syssi/esphome-ant-bms](https://github.com/syssi/esphome-ant-bms/tree/main/components/ant_bms_old_ble) | `AntProtocol.java` 参考经典版帧布局和校验方式，改为 Java 字节流解析，省略 ESPHome 集成与通信逻辑 | [Apache License 2.0](LICENSES/esphome-ant-bms-Apache-2.0.txt) |
| [BaesTheorem/niu-kqi](https://github.com/BaesTheorem/niu-kqi/blob/2c6e9b12b1f66279c1932ee67c349ec331ae9928/data/fields.json) | `BleTelemetry.java` 和 `NiuStatus.java` 参考 `data/fields.json` 的 `generic` 表，选取档位、速度、仪表与 BMS 电量、前后轮胎压与胎温的地址、宽度和类型 | [MIT](LICENSES/niu-kqi-MIT.txt) · Copyright (c) 2026 Alex Hedtke |

## 投屏与协议参考

Wi-Fi 投屏参考了 [LuoJuly/Carwithin_NIU 的 iOS 1.5.32 niu.6](https://github.com/LuoJuly/Carwithin_NIU/releases/tag/ios-v1.5.32-niu.6)（[AGPL-3.0](https://github.com/LuoJuly/Carwithin_NIU/blob/ios-v1.5.32-niu.6/LICENSE)）。本项目实现投屏会话、H.264 编码和仪表分包，由接入方提供目标地址与画面。

根据 [Carwithin_NIU 的致谢](https://github.com/LuoJuly/Carwithin_NIU#致谢)，NX 仪表 Wi-Fi TCP 方案源自 [DestroyerNo18/Carwithin-NX2026pro5inch](https://github.com/DestroyerNo18/Carwithin-NX2026pro5inch)，原始框架来自 [xmz28/CarWithin](https://github.com/xmz28/CarWithin)。该项目还感谢 SakanaToT 分享时间戳与分片的实现思路，以及 [Xing08](https://github.com/loyekozej483-design/shoujiyibiao) 分享蓝牙图片投屏经验。这里列出这些相关工作，供读者追溯来源。

## 账号、云端车况与蓝牙通信

账号登录、绑定车辆列表和本人绑定车辆的蓝牙凭据获取参考了 [BaesTheorem/niu-kqi 的 niu_cloud.py](https://github.com/BaesTheorem/niu-kqi/blob/main/niu_cloud.py)（[MIT](https://github.com/BaesTheorem/niu-kqi/blob/main/LICENSE)，Copyright (c) 2026 Alex Hedtke）。蓝牙车况采用上表列出的通用字段。分组读取、拒读拆分和连接管理由本项目实现。

[云端车况](android/src/main/java/ridekit/android/CloudTelemetry.java) 的整车、电池、前后轮查询及字段映射参考 [gablau/node-red-contrib-niu-cloud](https://github.com/gablau/node-red-contrib-niu-cloud/blob/16499fd55807f5d07a9f6981252d8d7e51d4a1b3/lib/niu-cloud-connector/index.js) 的公开接口推导，整车和电池字段另参考 [kylin7226/niu_cn 的接口说明](https://github.com/kylin7226/niu_cn/blob/27c8d8725e61985e1140c32fcc53d0ab6f5f6483/docs/api-reference.md)。感谢 [BlueAndi/niu-cloud-connector](https://github.com/BlueAndi/niu-cloud-connector) 的早期接口研究。

[NiuAccount](android/src/main/java/ridekit/android/NiuAccount.java) 在本项目中实现会话隔离、车主绑定复核和蓝牙连接匹配。以上参考项目未作为依赖打包。示例和测试均使用为本项目构造的数据。
