# 文档中心

从[安装、快速开始和构建命令](../README.md#快速开始quick-start)开始。目标版本 `0.5.0-beta.1` 的升级说明见[变更记录](../CHANGELOG.md)，Beta 迁移承诺见 [ADR-032](./DECISIONS.md#adr-032中控台唯一宿主多人协作与分级生存成长)；阶段一收官设计见 [ADR-026](./DECISIONS.md#adr-026跨画布共享缓冲接力与单节点并行机器阵列)；设备库、画布引用、端口配置与可选插件契约见 [ADR-030](./DECISIONS.md#adr-030设备库画布引用与可选模组集成)；门禁与实机进度见[任务追踪](./TASKS.md)。下表中的 Alpha.16–23 是 `0.1.x` 的历史记录。

物流优化的选型依据见[实测结论](./LOGISTICS-ALGORITHMS-BENCHMARK.md)。

## 文档清单

阶段二收官的兼容与退避设计见 [ADR-028](./DECISIONS.md#adr-028可选化学品有界探测与空闲退避)。阶段二「工厂 X 光」的采样、过滤与画布交互设计见 [ADR-027](./DECISIONS.md#adr-027工厂-x-光画布编辑与高级过滤)。

| 路径 | 用途 | 更新触发时机 | 当前状态 |
| --- | --- | --- | --- |
| [README.md](../README.md) | 项目简介、快速开始与导航 | 项目定位、使用步骤或导航变化时 | 0.3 开发指南 |
| [CHANGELOG.md](../CHANGELOG.md) | 版本说明、升级与兼容性 | 准备新版本时 | 0.5.0-beta.1 |
| [AGENTS.md](../AGENTS.md) | AI 协作与工程规范 | 分工、模型约束或工程规范变化时 | 已建立 |
| [docs/README.md](./README.md) | 文档索引与维护约定 | 文档增删、职责或维护方式变化时 | 已建立 |
| [docs/PRD.md](./PRD.md) | 产品目标、需求范围与验收标准 | 需求确认或变更时 | 已记录产品目标和建议首版范围 |
| [docs/ARCHITECTURE.md](./ARCHITECTURE.md) | 技术栈、系统结构与工程基线 | 技术选型或架构变化时 | 已记录预览版架构 |
| [docs/RESEARCH.md](./RESEARCH.md) | 上游源码、UI 路线、本机工具与验证建议 | 新证据影响可行性或候选者时 | 已完成首轮调研 |
| [docs/UI-PROTOTYPE.md](./UI-PROTOTYPE.md) | 游戏内画布设计、实施与验证记录 | 原型交互或验收变化时 | 首轮 UI 原型可试用 |
| [docs/LIVE-LINE.md](./LIVE-LINE.md) | 真实物品产线的操作、边界与验证记录 | 真实设备原型变化时 | 单箱送料原型可试用 |
| [docs/FACTORY-CONTROLLER.md](./FACTORY-CONTROLLER.md) | 生存权限、实体锚点与后台恢复 | 中控台操作或运行边界变化时 | Alpha.21 |
| [docs/PROFILER-AND-BLUEPRINT-MATCH.md](./PROFILER-AND-BLUEPRINT-MATCH.md) | 实时耗时、蓝图匹配与内置主题 | 采样、扫描或确认流程变化时 | Wave 17 |
| [docs/DAG-EXECUTION-GRAPH.md](./DAG-EXECUTION-GRAPH.md) | 多介质执行图、分流与门控 | 图语义或升级边界变化时 | 0.3.0-alpha.5 |
| [docs/SOURCE-GROUP.md](./SOURCE-GROUP.md) | 输入组、输出分配与并行机器阵列 | 组绑定或调度变化时 | Alpha.19 |
| [docs/MEDIA-TRANSPORT.md](./MEDIA-TRANSPORT.md) | FE 与流体链路、守恒与侧面边界 | 媒体接口或验证结论变化时 | Alpha.20 |
| [docs/MEKANISM-TEST.md](./MEKANISM-TEST.md) | 可选富集机接入与兼容验证 | 第三方设备支持变化时 | 首台第三方机器可试用 |
| [docs/STOCK-RELAY.md](./STOCK-RELAY.md) | 实体库存继电器、接线与失效行为 | 控制规则或支持设备变化时 | 漏斗控制已实测 |
| [docs/GOVERNANCE.md](./GOVERNANCE.md) | 分支保护、维护者权限和发版流程 | 规则或发布流程变化时 | 已制定维护基线 |
| [docs/DECISIONS.md](./DECISIONS.md) | 关键决策及其依据 | 关键决策提出、采纳或被替代时 | 已建立 |
| [docs/TASKS.md](./TASKS.md) | 里程碑与任务状态 | 新增任务、进度变化或验收时 | Wave 17、QA-30 |

## 维护原则

- 正文以简体中文为主，常见技术术语可保留英文。
- 尚未补齐的内容标记为 `[待补充]`，尚未确认的选型或方案标记为 `[待确定]`。
- 按[工程与文档纪律](../AGENTS.md#工程与文档纪律)维护单一事实来源；跨文档只链接相关规则或结论。
- 关键决策写入 [ADR](./DECISIONS.md)，保留背景、决策与影响。
