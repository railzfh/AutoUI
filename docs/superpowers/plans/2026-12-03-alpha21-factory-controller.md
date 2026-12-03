# Wave 7A Factory Controller Implementation Plan

**Goal:** 交付可在生存多人环境使用的实体中控台及按线选择的自动恢复。

**Architecture:** 维度存档保存玩家的活跃坐标与运行意图，方块实体保存所有权。独立权限与调度模块为物品和媒体提供同一世界访问约束，但两类执行预算分开；控制台和画布只展示服务端状态。

**Tech Stack:** Java 21、NeoForge 21.1.268、JUnit 5、NeoForge GameTest。

**Spec:** [工厂中控台](../../FACTORY-CONTROLLER.md)、[ADR-018](../../DECISIONS.md#adr-018采用区域工厂中控台方块定案生存锚点与后台恢复)。

## 全局约束

- `659584d` 独立 worktree；不委派、不合并、不改主 worktree；最终一个提交。
- 保留 Alpha.20 的 46 项旧 GameTest 和无锚点的 OP / 单人房主直绑。所有新生存绑定以锚点为中心含 64 格边界。
- 后台绝不强制加载区块、不碰未开战利品箱或锁箱、不能回退到禁用面的无向能力；拆锚点立即停止。

## 实施顺序

- [x] **权限和方块。** 在 `FactoryControllerGameTests` 验证无锚点的普通玩家被拒、激活后正好 64 格可用、超过 64 格拒绝、非所有者不能右键及方块 NBT 往返。`FactoryController`、`ControllerAccess`、注册、配方和模型接入真实箱子及权限路径。
- [x] **生命周期与调度。** 验证拆锚点、离场及序列化重载：运行线恢复，手动暂停和未开启的线保持暂停。`ControllerLifecycle` 清理锚点与继电器，`FactoryScheduler` 轮转在线和已加载锚点，`LiveLineData` / `MediaLineSection` 分别保存运行意图。真实箱子和标准能力夹具验证锁箱、战利品箱、禁用侧面、守恒与不加载区块。
- [x] **协议与客户端。** `Snapshot`、`Request` 和 `OpenConsolePayload` 编解码往返及陈旧产线 ID 拒绝通过；接入 v15、3D 定位及两个界面的开关。运行字体脚本和 `ChineseFontTest`。
- [x] **离线门禁。** 更新版本与变更日志，执行完整命令、计数、检查发布 JAR 不含 GameTest 夹具及检查差异，核对两个主类的行数。

## 验证命令

```powershell
$realTemp = Join-Path $env:LOCALAPPDATA 'Temp'
$env:AUTOUI_LOCAL_MAVEN = Join-Path $realTemp 'autoui-maven-repository'
.\gradlew.bat --offline -I (Join-Path $realTemp 'autoui-local-cache.init.gradle') test --rerun-tasks build runGameTestServer -x downloadAssets --console=plain
```

## 验证记录

- `2026-12-03`：JUnit **135/135**，零失败、错误或跳过，含 `ChineseFontTest`；专用服 GameTest **52/52**，其中原有 46 项未改动。新 worktree 先单独运行 `downloadAssets` 生成构建清单。
- `build/libs/autoui-0.1.0-alpha.21.jar`：版本清单、方块资产、配方和战利品表齐全，不含 GameTest 夹具。中英文 399 个键及占位符一致，使用 `NotoSansSC-VF.ttf` 重建 386 个中文字形。模型引用在原版 1.21.1 客户端 JAR 中均存在。
- `FactoryScreen.java` 1372 → 1374 行；`LiveLineService.java` 1220 → 1189 行。真实 Mekanism 设备和图形客户端交互冒烟不在本次离线门禁内。
