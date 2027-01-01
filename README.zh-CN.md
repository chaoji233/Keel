<div align="center">

<img src="docs/keel-banner-zh-CN.webp" width="100%" alt="Keel（龙骨）— MC 联机更省流量，弱网也能玩">

[**下载 Keel**](https://github.com/chaoji233/Keel/releases) · [安装](#安装) · [支持版本](#版本与协议支持) · [性能实测](#性能实测) · [常见问题](#常见问题) · [English](README.md)

</div>

## 核心功能

- **节省流量**。Keel 把机器和实体的重复更新放在一起压缩，重访同一区域时复用已缓存的地形。
- **优先加载附近区块**。服务器先发送玩家身边的地形，视距和游戏规则保持不变。
- **短时断线恢复**。QUIC 和 Minecraft 1.17 及以上的 Keel TCP 都能在短暂断网后尝试恢复原会话，成功后无需重新进服。

## 性能实测

### 流量与加载时间

在 [ATM10 工业基地](docs/benchmarks/README.md#all-the-mods-10)，原版 TCP 和 Keel QUIC 各测一次。机器稳定运转的 90 秒内，两次测试都收到了 84,604 次方块实体更新。使用 Keel QUIC 后，**双向应用层数据流减少 96.45%**，其中下行减少 96.45%，上行减少 86.14%。这些数字包含数据帧头，不含传输协议和 IP 开销。

![ATM10 基地双向数据流速率从 296.37 降至 10.53 KiB/s。2 Mbps 下再次进服，加载 249 个区块从 5.31 秒缩短到 1.82 秒，加载期间 P95 延迟从 1,917 降到 184 毫秒。](docs/benchmarks/highlights.zh-CN.svg)

图中加载和延迟数据来自[另一组 Fabric 测试](docs/benchmarks/README.md#fabric-1211-simulated-links)。在 2 Mbps、往返延迟 80 毫秒的模拟链路上，Keel QUIC 首次加载 249 个区块用时 **3.00 秒**，再次进服复用缓存后用时 **1.82 秒**。

### 丢包实测

在下图的测试中，0% 和 1% 丢包时 Keel TCP 加载最快，3%、5% 和 10% 时 Keel QUIC 加载最快。五档测试里，**QUIC 在加载期间的游戏内 P95 延迟都最低**。

![模拟 3% 丢包时，QUIC 相比原版 TCP 加载耗时减少 66.2%，P95 延迟降低 93.6%。10% 丢包时原版五轮都超时，两种 Keel 连接均完成五轮。](docs/benchmarks/netem.zh-CN.svg)

每档各测五轮，不复用磁盘缓存。图中取完成轮次的中位数。原版在 10% 丢包时全部超时。[查看 75 轮测试记录和方法](docs/benchmarks/README.md#packet-loss-on-linux)

### 多人服务器实测

[32 人同时进服](docs/benchmarks/multiplayer.md#transport-comparison)时，Keel QUIC 将加载阶段的双向数据流总量从 47.52 MiB 降至 **26.19 MiB**，服务端累计 CPU 时间减少 **55.7%**。全员完成加载比原版晚 17 毫秒，服务器内存占用有所增加。

## 安装

1. 在[发布页](https://github.com/chaoji233/Keel/releases)选择与游戏版本和加载器匹配的 JAR，例如文件名以 `+1.21.1-fabric.jar` 结尾的版本。要启用优化，请在**客户端和服务端**的 `mods/` 目录安装相同版本的 Keel。局域网联机时，房主和需要优化的访客都要安装。
2. 保留游戏的 TCP 端口。使用 QUIC 时，默认还需放行同端口的 UDP。独立服务器通常使用 `25565`，局域网联机使用房主开放世界时显示的端口。若使用端口转发，请一并转发 UDP。
3. 重启两端，照常进服。按 **F3 + K** 查看连接方式。显示 **Keel (QUIC)** 或 **Keel TCP** 就表示优化已生效。

玩家可以在 `/keel gui` 的「网络连接」中点击「客户端连接协议」，按 **自动 → TCP → QUIC** 循环选择。点击「保存并应用」后，下次进服生效，无需管理员权限。自动模式优先使用 QUIC。双方支持时，若 QUIC 持续表现不佳，Keel 会先测试 TCP，再决定是否在游戏内切换。详见[切换条件和限制](docs/configuration.md#connection-settings)。

## 版本与协议支持

下表列出当前开发分支支持的游戏版本、加载器和 Java 版本。下载前请核对完整的游戏版本号。

| Minecraft Java 版 | 加载器 | 64 位 Java |
|---|---|---:|
| 1.7.10、1.12.2 | Forge | 8 |
| 1.16.5 | Fabric、Forge | 8 |
| 1.17 | Fabric | 16 |
| 1.17.1 | Fabric、Forge | 16 |
| 1.18～1.20 | Fabric、Forge | 17 |
| 1.20.1～1.20.4 | Fabric、Forge、NeoForge | 17 |
| 1.20.5、1.21.2 | Fabric、NeoForge | 21 |
| 1.20.6、1.21～1.21.1、1.21.3～1.21.11 | Fabric、Forge、NeoForge | 21 |
| 26.1～26.4.1 | Fabric、Forge、NeoForge | 25 |

Keel 不支持跨版本联机。已发布版本请以发布说明为准。[验证范围](docs/support.md#build-validation) · [加载器版本要求](docs/support.md#loader-versions) · [各协议支持的功能](docs/support.md#transport-features)

## 游戏内查看流量

按一次 **F3 + K** 打开简约模式，再按一次查看详细对比，第三次关闭面板。速率按最近五秒取平均值，切换模式不会重置本次连接的累计流量。打开 F3 调试页时，面板会暂时隐藏。

- **数据流**显示压缩和封装后的收发量，可与上面的 ATM10 测试按同一口径比较。
- **含开销流量**估算双向 IP 流量。个人面板的「预计总节省」等于原版 TCP 与当前连接的含开销流量之差。UDP 载荷已包含 QUIC 数据流，不能重复相加。[查看估算方法与误差来源](docs/measurement.md#personal-network-estimates)
- **全服统计**供局域网房主和有权限的管理员查看，汇总远程玩家的数据流，不含传输协议开销。[查看权限与统计范围](docs/measurement.md#operator-traffic)

<p align="center">
  <img src="docs/benchmarks/atm10-hud.jpg" width="540" alt="ATM10 流量面板，实测下行 8.26 KiB/s，原版预估 298 KiB/s"><br>
  <sub>这张早期面板截图来自另一次 ATM10 联机，展示的是数据流对比。当前开发版还会显示含开销流量。</sub>
</p>

管理员用 `/keel stats` 查看每位玩家的连接和流量。遇到卡顿时，先用 `/keel diagnose` 检查服务器和区块加载情况。

## 常见问题

**只映射 TCP 端口能用 Keel 吗？** 可以，映射服务需要原样转发数据。所有支持版本的 Keel TCP 均可使用 Zstd 流式压缩。[仅用 TCP 的设置](docs/configuration.md#common-setups)

**为什么流量面板显示 Vanilla TCP？** 当前连接使用原版网络。确认两端都装了 Keel，再请管理员用 `/keel status` 检查原生库和端口。[排查连接问题](docs/configuration.md#troubleshooting)

**断线后角色安全吗？** 角色仍可能受伤。双方都支持[断线恢复](docs/architecture.md#session-recovery)时，Keel 检测到超时或连接重置后，默认最多尝试恢复 15 秒。主动退出、被踢或服务器重启会结束会话。

**能在游戏里改配置吗？** 所有支持的版本都能用 `/keel gui` 打开客户端设置。双端安装 Keel 后，独立服务器的管理员还能切换到服务器设置。可以搜索配置名称或配置键，悬停查看说明和默认值。[权限与生效时间](docs/configuration.md#in-game-settings)

**TCP 也能用 BBR 吗？** QUIC 和 Keel TCP 共用[拥塞控制算法](docs/configuration.md#connection-settings)，默认选择 BBR。在 `/keel gui` 里搜索 `BBR` 即可切换。TCP 需要支持该算法的 Linux 原生网络环境，否则沿用系统设置。

**配置文件在哪？** 首次启动后编辑 `config/keel.properties`，重启对应端生效。公网服务器请保持 [`online-mode=true`](docs/protocol.md#security)。地形缓存默认开启，客户端可能向服务器发送缓存标识。[缓存与隐私](docs/configuration.md#storage-and-privacy)

## 更多文档

- [配置与故障排查](docs/configuration.md) · [命令与测量](docs/measurement.md) · [全部实测与原始数据](docs/benchmarks/README.md)
- [更新日志](CHANGELOG.md) · [已知问题](CHANGELOG.md#known-issues) · [反馈问题](https://github.com/chaoji233/Keel/issues/new/choose) · [私下报告安全问题](SECURITY.md)
- [构建与贡献](CONTRIBUTING.md) · [架构](docs/architecture.md) · [传输协议](docs/protocol.md) · [原生库支持](docs/native-bundles.md#runtime-requirements) · [MIT 许可证](LICENSE)
