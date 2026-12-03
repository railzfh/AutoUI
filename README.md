# AutoUI

[![CI](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml/badge.svg)](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml)

## 项目简介

AutoUI 是 Minecraft 工厂的产线编排器与中控台。玩家在游戏内连接真实机器和容器，无需沿途铺管，就能看见物料流向、分支为什么停下，以及哪台设备没有接收物品。首个公开预览候选为 **0.1.0-alpha.23（协议 v17）**；升级说明和已知边界见[变更记录](./CHANGELOG.md)。

| 想做什么 | 预览版提供的操作 |
| --- | --- |
| 串联加工、按物品分流 | 在[执行图](./docs/DAG-EXECUTION-GRAPH.md)逐边设置物品过滤和继电器。每线最多 16 节点、24 边、6 层；定向支路关停时，匹配物品不会误入兜底箱。 |
| 扩充同类机器或运输媒体 | [并行机器组](./docs/SOURCE-GROUP.md)最多容纳 64 台同类设备；[FE 和流体](./docs/MEDIA-TRANSPORT.md)按选定面独立启停、核对实际交付，出现未追回损失即停链。 |
| 在生存模式运行和复用产线 | 自有[工厂中控台](./docs/FACTORY-CONTROLLER.md)管理同维度 64 格内的已加载设备。`autoResume` 默认关闭；`BlueprintWorldMatcher` 在这个范围内预览蓝图绑定，确认后暂停。 |
| 查明停线原因与成本 | [运行剖析与主题](./docs/PROFILER-AND-BLUEPRINT-MATCH.md)提供每线耗时与预算占比；`LineProfiler` 的采样写入不分配堆内存。内置工业、高对比、实验室、终端四种主题。 |

## 开发协作模式

报告问题或提交改进，参见[贡献指南](./CONTRIBUTING.md)。分支保护和版本发布规则见[仓库维护](./docs/GOVERNANCE.md)。AI 协作规范见 [AGENTS.md](./AGENTS.md)。

## 文档导航

| 文档 | 职责 |
| --- | --- |
| [AGENTS.md](./AGENTS.md) | AI 协作与工程规范 |
| [文档中心](./docs/README.md) | 文档清单、更新时机与维护原则 |
| [产品需求（PRD）](./docs/PRD.md) | 产品目标、功能范围与验收标准 |
| [系统架构](./docs/ARCHITECTURE.md) | 技术选型、模块设计与工程基线 |
| [决策记录（ADR）](./docs/DECISIONS.md) | 关键决策、依据与影响 |
| [任务追踪](./docs/TASKS.md) | 里程碑与任务进度 |

## 快速开始（Quick Start）

验证环境为 **Minecraft 1.21.1 / NeoForge 21.1.268 / Java 21**。将 `autoui-0.1.0-alpha.23.jar` 放入实例的 `mods` 目录；多人使用时，服务端和客户端安装同版。无需额外 UI 模组或 Mekanism。

- 真实送料：用 **F6** 和 **F7** 绑定输入和输出容器，用 **F9** 绑定中间机器。在 **F8** 中控或实时画布创建、切换和启动产线。权限、接口面、过滤和蓝图用法见[真实物品产线](./docs/LIVE-LINE.md)。
- 实时排障：从 F8 中控打开「实时画布」，可以缩放生产线、点击「异常」定位并查看服务端报告。
- 库存控制：在红石设备旁放置[库存继电器](./docs/STOCK-RELAY.md)，绑定输出箱后用空手右键启用。
- 新建分支产线：生存玩家先放置并右键激活自己的中控台，再从 **F8 → 新建空线 → 执行图** 添加设备、建边、设置过滤，最后手动启动。独立的[演示画布](./docs/UI-PROTOTYPE.md)用于练习，不改变真实产线。

## 从源码构建

在项目根目录执行下列 PowerShell 命令。首轮构建需要获取依赖；Linux/macOS 将 `.\gradlew.bat` 换为 `./gradlew`。

```powershell
.\gradlew.bat test build runGameTestServer --console=plain
.\gradlew.bat runClient
```

第一条命令运行单元测试、构建和专用服集成测试，JAR 位于 `build/libs/`；第二条可选，用于启动开发客户端。预览候选的门禁为 **JUnit 220/220、GameTest 76/76**；[任务记录](./docs/TASKS.md)还列出了不由自动化代替的实机验收。

## 版权

AutoUI 源码公开，项目保留现有版权，暂未采用开源许可证。第三方字体的许可证随源码和构建产物保存在 [`META-INF`](./src/main/resources/META-INF)。
