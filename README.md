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

当前可试用的是 **Minecraft 1.21.1 / NeoForge 21.1.268 / Java 21** 的游戏内 UI 原型。把构建出的 `autoui-0.1.0-alpha.1.jar` 放入实例的 `mods` 目录，进入世界后按 **F8** 打开；快捷键可在游戏的「按键控制」中修改。无需另装 UI 前置。

- 滚轮缩放，拖动空白区域平移，拖节点移动，拖端口连线，右键连线移除。
- 左栏加入节点，右栏查看诊断，顶部「异常」定位堵点，点「皮肤」在可用主题间切换。
- 本地开发用 `.\gradlew.bat runClient`，构建和测试用 `.\gradlew.bat test build`。JAR 输出到 `build/libs/`。

画布为模拟数据，本轮不会绑定、移动或控制真实设备。实机截图、主题资源包和验证范围见[游戏内画布原型](./docs/UI-PROTOTYPE.md)。

## 版权

AutoUI 源码公开，项目保留现有版权，暂未采用开源许可证。第三方字体的许可证随源码和构建产物保存在 [`META-INF`](./src/main/resources/META-INF)。
