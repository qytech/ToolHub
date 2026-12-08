# Changelog

本项目的所有重要变更都会记录在此文件中。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循语义化版本规范。

## [0.0.9] - 2026-12-08

### Added
- **开发者选项与系统设置快捷入口**：在 `HomeScreen` 顶栏与 `ToolsScreen` 工具卡片中新增一键入口，通过 `DevControlsRepository.openDeveloperOptions` 自动启用并直达 Android 开发者选项，同步补齐 6 种语言文案。
- **`user` 固件 SELinux 严格权限兜底**：
  - `OtgRepository` 新增已知平台 `otg_mode` 相对路径直探，并增强全启动后的 UDC 重绑校验（`shouldVerifyUdcRebind`）。
  - `HardwareRepository` 新增温区（`thermal_zone0..15`）、GPU `devfreq` 节点与板级 sysfs 属性直探，ALSA 不可读时自动回退解析 `dumpsys media.audio_flinger`。
  - `TelemetryRepository` 支持 `/proc/loadavg` 不可读时回退解析 `dumpsys cpuinfo`（带 5s 节流缓存），并对被拦截的 `/proc/diskstats` 与 GPU 节点进行阻塞态缓存。
  - `CrashDiagnosticsRepository` 新增 `logcat -b crash` 崩溃解析与 `dumpsys dropbox --print` 回退采集。
- **单元测试**：新增 `UserBuildFallbackUnitTest`，覆盖目录不可枚举、多源日志解析与部分可写频点场景。

### Changed
- `RemoteFleetRepository` 优先通过 `NetworkInterface` 获取设备 MAC 地址，避免直接读取 `/sys/class/net` 触发 SELinux 拒绝。
- `HardwareRepository` 支持仅部分 CPU 频点节点可写时的频率上限调整。

### Fixed
- 修复 `HardwareRepository.readSingleGpuDevfreq` 误检测 `scaling_max_freq` / `scaling_min_freq` 而非 GPU `max_freq` / `min_freq` 的可写性判断问题。

## [0.0.8] - 2026-11-18

### Added
- **MonoRepo 统一架构**：合并 Android 客户端（`apps/android`）、Web 车队工作台（`apps/web`）与 Rust Axum 服务端（`apps/server`），新增 Apache-2.0 开源协议与架构文档。
- **车队服务端增强**：支持 WebSocket 分片流式响应、自动 SSH 公钥/主机配置、历史遥测与审计日志自动留存裁剪、高温/异常 Webhook 告警以及 CI 校验流程。

### Fixed
- 修复多设备远程 ADB 中继冲突与 ECDSA SSH 隧道兼容性问题。

## [0.0.7] - 2026-11-18

### Added
- 新增远程车队管理（Remote Fleet）SSH 反向隧道、设备心跳注册与适配反向代理的本地 Web 控制台。

## [0.0.6] - 2026-11-18

### Fixed
- 修复 CI 自动发布脚本中 Gitee Release JSON 载荷语法错误。

## [0.0.5] - 2026-11-18

### Changed
- 将应用内 Gitee 更新源切换至 `jaxlifu/ToolHub`。

## [0.0.4] - 2026-11-18

### Added
- 支持 Gitee Release 镜像与 GitHub / Gitee 双源应用自更新。

## [0.0.3] - 2026-11-18

### Added
- CI 发布流程支持自动从 Tag 与提交记录生成 Release 说明。

## [0.0.2] - 2026-11-18

### Added
- 首个公开构建版本，集成硬件调试、遥测监控、老化压测及 GitHub Release 自更新检查与静默安装。
- 配置 GitHub Actions 自动构建与签名密钥注入流程。
