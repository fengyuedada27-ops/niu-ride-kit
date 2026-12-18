# 第三方许可与来源

[返回项目首页](README.md) · [项目许可](LICENSE)

本项目的自有实现采用 GNU Affero General Public License 第 3 版（`AGPL-3.0-only`）。下列来源的版权与许可声明随源码和本地构建的 JAR 一并保留。

| 来源 | 用途与改动 | 许可 |
| --- | --- | --- |
| [lswlc33/maibms](https://github.com/lswlc33/maibms/tree/bc555842883182606e613777ae7481c8c0cea7cf) | `AntProtocol.java` 的新版实时帧结构、校验和字段布局参考该实现，适配为独立 Java 解析器 | [MIT](LICENSES/maibms-MIT.txt) · Copyright (c) 2026 lswlc33 |
| [syssi/esphome-ant-bms](https://github.com/syssi/esphome-ant-bms/tree/main/components/ant_bms_old_ble) | `AntProtocol.java` 参考经典版帧布局和校验方式，改为 Java 字节流解析，省略 ESPHome 集成与通信逻辑 | [Apache License 2.0](LICENSES/esphome-ant-bms-Apache-2.0.txt) |

示例和测试均使用为本项目构造的数据。README 中列出的文档参考项目没有作为代码依赖打包。
