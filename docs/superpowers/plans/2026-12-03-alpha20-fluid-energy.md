# Wave 6 Media Transport Implementation Plan

**Goal:** 分阶段交付可独立验证的 FE 与流体传输，Phase B 接入 Alpha.19 的多产线。

**Architecture:** 纯 Java 引擎负责预算、匹配和守恒结算，NeoForge 桥接严格按侧面验证权限和能力。独立媒体服务、数据段和客户端检查器负责接入产线，不把媒体流程塞进物品调度。

**Tech Stack:** Java 21、NeoForge 21.1.268、JUnit 5、Gradle Wrapper。

**Spec:** [真实流体与 FE 能量传输](../../MEDIA-TRANSPORT.md)。

## 全局约束

- Phase A 基于 `4cd0949`，只新增文件，一个本地提交，不合并、不触碰主 worktree。
- 每条链路每周期上限为 4096 FE 或 1000 mB；每步各读最多 64 个源储罐和目标储罐。不得加载区块、越过权限或使用无向句柄绕开禁用面。
- 传输必须用目标实际交付、源实际退款及未追回量核算；Minecraft 和 Mekanism 都不是核心 JUnit 的运行依赖。

## Phase A：独立核心

- [x] **模型先测。** 在 `src/test/java/dev/autoui/logistics/media/MediaLinkSpecTest.java` 测试同方块异面、128 格正好允许、三轴越距、整型极端坐标、预算裁剪和过滤语义。新增 `src/main/java/dev/autoui/logistics/media/MediaKind.java`、`MediaTransferStatus.java`、`MediaLinkSpec.java`；以 `validate()` 返回结构化校验结果，提供 `MediaTransferStatus.merge(first, second)` 统一候选优先级。
- [x] **传输先测。** 在同一测试包新增 `EnergyTransferTest.java` 和 `FluidTransferTest.java`，用有真实余额的纯 Java 夹具验证模拟不修改、只精确提交模拟目标容量、空源/满目标、阻塞/拒收的区分、窗口续扫、错类型回退、实际短写退款及余量暴露。确认红灯后新增 `EnergyTransfer.java` 和 `FluidTransfer.java`，结果返回 `status`、`moved`、`returned`、`lost`；流体另返回 `nextSourceTank`。
- [x] **吞吐与桥接。** 先新增 `MediaThroughputTrackerTest.java`，验证窗口过期、时钟回退、长时间静默和累计量超过 `int`。新增 `MediaThroughputTracker.java` 复用 `ThroughputTracker`。新增 `MediaCapabilityAdapter.java`，提供 `probeEnergy`、`probeFluid`、`transferEnergy`、`transferFluid`；流体重载接收 `sourceStart`，下一周期使用 `nextSourceTank()`。
- [x] **门禁和提交。** 运行 `.\gradlew.bat --offline test --rerun-tasks compileJava compileTestJava compileGameTestJava -x downloadAssets`，核对 JUnit XML 的测试与失败计数、检查 `git diff --check` 及 `git status`。本机若缺离线 Gradle 仓库映射，重用已有 `autoui-local-cache.init.gradle` 本地镜像，不改项目配置。在当前分支把两份文档、媒体包和媒体单测归入同一提交。

**验证记录：** 原样命令在 `createMinecraftArtifacts` 找不到 `net.jodah:typetools:0.6.3` 的离线仓库记录。用已有本地镜像重跑同一组任务：

```powershell
$env:AUTOUI_LOCAL_MAVEN = Join-Path $env:TEMP 'autoui-maven-repository'
.\gradlew.bat --offline -I "$env:TEMP/autoui-local-cache.init.gradle" test --rerun-tasks compileJava compileTestJava compileGameTestJava -x downloadAssets
```

全量 125 项 JUnit 通过（48 项为新增媒体测试），零失败、错误或跳过，三项编译通过。独立用 `javac --release 21` 编译六个核心类与 `ThroughputTracker`，`jdeps -summary` 仅报告 `java.base`。本阶段未启动 GameTest 服务端或 MCP 实例。

## Phase B：接入 Alpha.19 之后的真实产线

- [x] **数据/协议。** 新建 `MediaLineSection`，由 `LiveLineData.Line` 委托存取两个固定槽。`MediaSnapshot` 编解码端点观察值和运行状态；`LiveLineNetwork` v14 注册媒体动作。请求只携带产线 ID、类型和动作，绑定坐标与过滤值由服务端获得。`MediaTransportGameTests` 覆盖存档往返、迁移和过时写入拒绝。
- [x] **调度。** `MediaLinkService` 按玩家及链路轮转，每周期全服 8 次独立的媒体额度。调用 `validate()`、按端点选面探测，再调用桥接传输。仅 `moved()` 计入速率；`lost() > 0` 停用并暴露诊断。GameTest 使用 NeoForge FE 和流体夹具覆盖调度、游标、损失、禁用面、未加载和无权限。
- [x] **画布与控制台。** `CanvasModelTest` / `LiveCanvasTest` 验证同类端口、半绑定投影与自动整理。`AutoUiClient` 注册 `J` / `K`，`LiveLineScreen` 增加两条状态条；`FactoryScreen` 分离 `LineOverviewOverlay` 和 `CanvasInspector`，从 1597 行减至 1372 行。两套语言的 387 个键和占位符逐项对齐，中文字体覆盖测试通过。

**验证记录（2026-12-03）：**

```powershell
$realTemp = Join-Path $env:LOCALAPPDATA 'Temp'
$env:AUTOUI_LOCAL_MAVEN = Join-Path $realTemp 'autoui-maven-repository'
.\gradlew.bat --offline -I (Join-Path $realTemp 'autoui-local-cache.init.gradle') test --rerun-tasks build runGameTestServer -x downloadAssets --console=plain
```

JUnit 134/134，通过 `ChineseFontTest`，零失败、错误或跳过。专用服 GameTest 46/46，其中 9 项为新增媒体用例。离线构建通过，发布 JAR 的版本为 `0.1.0-alpha.20`，不含 GameTest 夹具。新 worktree 首次缺少 `build/moddev/minecraft_assets.properties` 时，用同一离线仓库设置单独执行 `downloadAssets` 生成该文件，再执行门禁。Phase B 未运行真实 Mekanism 客户端。

## Phase C：隔离世界中的 Mekanism MCP 验收

- [ ] 在隔离实例按[实机适配流程](../../MEDIA-TRANSPORT.md#mekanism-实机适配)连接可输出 FE 的电池和富集机。记录服务端供源扣减、受端电量变化和实际产出，并验证停用面、链路暂停和恢复。
- [ ] 连接真实液体储罐，记录 mB 守恒、异种液体阻塞、空槽拒收、过滤及仅在实际交付后出现的画布流动。记录版本与侧面配置；无 Mekanism 再跑 GameTest，确认没有运行依赖。
