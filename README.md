# AutoUI

[![CI](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml/badge.svg)](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml)

## 项目简介

AutoUI 是 Minecraft 工厂的产线编排器与中控台。玩家在游戏内连接真实机器和容器，无需沿途铺管，就能看见物料流向、分支为什么停下，以及哪台设备没有接收物品。当前开发版本为 **0.2.0-alpha.1（协议 v18）**。从 `0.1.x` 升级会重置 AutoUI 产线并拒收旧蓝图；请先备份世界，详见[变更记录](./CHANGELOG.md)。

| 想做什么 | 预览版提供的操作 |
| --- | --- |
| 串联加工、按物品分流 | 在[执行图](./docs/DAG-EXECUTION-GRAPH.md)逐边设置物品过滤和继电器。每线最多 16 节点、24 边、6 层；定向支路关停时，匹配物品不会误入兜底箱。 |
| 扩充加工设备或运输媒体 | 在图中增加设备节点，按边分流；[FE 和流体](./docs/MEDIA-TRANSPORT.md)按选定面独立启停、核对实际交付，出现未追回损失即停链。 |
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

开发环境为 **Minecraft 1.21.1 / NeoForge 21.1.268 / Java 21**。将构建得到的 `autoui-0.2.0-alpha.1.jar` 放入实例的 `mods` 目录；多人使用时，服务端和客户端安装同版。无需额外 UI 模组或 Mekanism。

- 生存玩家先放置并右键激活自己的中控台。从 **F8** 新建空线，打开执行图，依次添加源容器、加工设备、目标容器。三节点快捷接线生成两条普通图边，之后可以逐边修改或扩充分支。
- 选边设置过滤或绑定[库存继电器](./docs/STOCK-RELAY.md)，确认就绪后手动启动。若不能启动，查看服务端给出的阻断原因与节点或边。图的上限、分流顺序和设备绑定规则见[有界执行图](./docs/DAG-EXECUTION-GRAPH.md)。

## 从源码构建

在项目根目录执行下列 PowerShell 命令。首轮构建需要获取依赖；Linux/macOS 将 `.\gradlew.bat` 换为 `./gradlew`。

```powershell
.\gradlew.bat test build runGameTestServer --console=plain
.\gradlew.bat runClient
```

第一条命令运行单元测试、构建和专用服集成测试，JAR 位于 `build/libs/`；第二条可选，用于启动开发客户端。各版本的门禁和实机结果见[任务记录](./docs/TASKS.md)。

## 版权

AutoUI 源码公开，项目保留现有版权，暂未采用开源许可证。第三方字体的许可证随源码和构建产物保存在 [`META-INF`](./src/main/resources/META-INF)。
