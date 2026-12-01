# AutoUI

[![CI](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml/badge.svg)](https://github.com/railzfh/AutoUI/actions/workflows/ci.yml)

## 项目简介

AutoUI 是 Minecraft 工厂的产线编排器与中控台。玩家用类似 ComfyUI 的节点画布连接真实设备、调度物料、配置机器控制，并从整厂视图定位停产原因。[产品需求](./docs/PRD.md)记录玩法范围；候选平台与实现参考见[技术调研](./docs/RESEARCH.md)。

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

当前原型面向 **Minecraft 1.21.1 / NeoForge 21.1.268 / Java 21**。把 `build/libs/` 中构建出的 AutoUI JAR 放入实例的 `mods` 目录，进入世界按 **F8** 打开；快捷键可在游戏的「按键控制」中修改。无需另装 UI 前置。

- 真实送料：瞄准两个普通单箱分别按 **F6** 和 **F7**，也可瞄准中间的原版熔炉按 **F9** 绑定（燃料手动放入）。在 **F8** 中控点击「开始送料」。权限、范围和操作步骤见[真实物品产线](./docs/LIVE-LINE.md)。
- 实时排障：从 F8 中控打开「实时画布」，可以缩放生产线、点击「异常」定位并查看服务端报告。
- 库存控制：在红石设备旁放置[库存继电器](./docs/STOCK-RELAY.md)，绑定输出箱后用空手右键启用。
- 演示画布：用于拖节点、接线、排错和换肤。画布编辑目前不改变真实产线。实机图和主题资源包见[画布原型](./docs/UI-PROTOTYPE.md)。
- 本地开发用 `.\gradlew.bat runClient`，构建和单元测试用 `.\gradlew.bat test build`，无界面集成测试用 `.\gradlew.bat runGameTestServer`。

## 版权

AutoUI 源码公开，项目保留现有版权，暂未采用开源许可证。第三方字体的许可证随源码和构建产物保存在 [`META-INF`](./src/main/resources/META-INF)。
