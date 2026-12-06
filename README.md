# AutoUI

[![CI](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml/badge.svg)](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml)

## 项目简介

AutoUI 是 Minecraft 工厂的产线编排器与中控台。玩家可以把同一台机器的物品口、流体口和供电口接到一张图上；安装 Mekanism 后，还可以连接化学品罐并按物料分流。当前候选为 **0.5.0-beta.1（协议 v29）**。可直接读取 Wave 25 的 v12 工厂和蓝图，已有工厂从零级、空范围卡槽继续；新保存或导出的格式为 v13。Beta 之后升级提供迁移。建议先备份世界，不要用旧版服务端打开新存档。详见[变更记录](./CHANGELOG.md)。

| 想做什么 | 预览版提供的操作 |
| --- | --- |
| 串联加工、按物品或流体分流 | 在[执行图](./docs/DAG-EXECUTION-GRAPH.md)逐边设置过滤和继电器；定向支路关停时，匹配的物料留在源端。 |
| 优先回收、限制新料、排出过量副产物 | 用回流边把回收料送回缓冲罐；给新料边设库存上限，给溢流边设源端保留量。 |
| 查看多介质设备 | 在画布切换全部、物品、流体、能量或化学品图层，沿相应端口检查线路。过滤图层不会暂停其他介质的运输。 |
| 在生存模式运行和复用产线 | 每台[工厂中控台](./docs/FACTORY-CONTROLLER.md)默认管理各轴 ±16 格内的已加载设备；可用范围卡扩展区域。`autoResume` 默认关闭；`BlueprintWorldMatcher` 在这个范围内预览蓝图绑定，确认后暂停。 |
| 查明停线原因与成本 | 画布 X 光显示各边流速与阻断原因；服主用 [`/autoui profile`](./docs/PROFILER-AND-BLUEPRINT-MATCH.md#服主诊断命令) 查看每 tick 用量、顺延、慢端点和退避边。内置工业、高对比、实验室、终端四种主题。 |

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

开发环境为 **Minecraft 1.21.1 / NeoForge 21.1.268 / Java 21**。将构建得到的 `autoui-0.5.0-beta.1.jar` 放入实例的 `mods` 目录；多人使用时，服务端和客户端安装同版。无需额外 UI 模组或 Mekanism。

- 放置并右键中控台，在中控界面创建产线。持设备录入手杖潜行右键该中控进行绑定，再对空气右键选择录入归属。可分别开启中控轮廓和控制区域线框。依次右键源容器、加工设备和目标容器的**水平侧面**。点击面是设备正面；顶面和底面不能用来录入。
- 在空画布也可以打开「设备」。选中库中的机器，选择介质，点击对应面设置输入或输出，再添加到产线画布。从源机器的输出圆点拖到目标机器的同介质输入圆点即可连线。例如熔炉从「上」进料、从「下」出料。若打算让同一中控的两张画布共用箱子，先录入该中控的全局设备库，再从两张画布分别引用它。换机和重绑见[设备操作指南](./docs/DAG-EXECUTION-GRAPH.md#设备录入与换机)。
- 选边设置过滤或绑定[库存继电器](./docs/STOCK-RELAY.md)，确认就绪后手动启动。若不能启动，查看服务端给出的阻断原因与节点或边。图的上限、分流顺序和设备绑定规则见[有界执行图](./docs/DAG-EXECUTION-GRAPH.md)。
- 需要更快的传输或更大的阵列时，在中控的[升级面板](./docs/FACTORY-CONTROLLER.md#升级与范围卡)使用升级晶片。六件物品均在 AutoUI 创造栏中；生存配方使用原版材料和 AutoUI 部件。

## 从源码构建

在项目根目录执行下列 PowerShell 命令。首轮构建需要获取依赖；Linux/macOS 将 `.\gradlew.bat` 换为 `./gradlew`。

```powershell
.\gradlew.bat test build runGameTestServer --console=plain
.\gradlew.bat runClient
```

第一条命令运行单元测试、构建和专用服集成测试，JAR 位于 `build/libs/`；第二条可选，用于启动开发客户端。各版本的门禁和实机结果见[任务记录](./docs/TASKS.md)。

## 版权

AutoUI 源码公开，项目保留现有版权，暂未采用开源许可证。第三方字体的许可证随源码和构建产物保存在 [`META-INF`](./src/main/resources/META-INF)。
