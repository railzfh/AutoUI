# 项目里程碑与任务追踪

## Wave 20：从设备库到可运行画布

- [x] [ADR-030](./DECISIONS.md#adr-030设备库画布引用与可选模组集成) 记录玩家试玩反馈、生命周期与工程治理。
- [x] `72b5ce0` 完成库与引用、六面自由配置、拖线和可选插件；按所选面查询公开能力。库存继电器的旧物流草稿不再妨碍将它添加为红石门控。最终离线 JUnit **631/631**、专服 GameTest **168/168**，含同址丢失、蓝图替代匹配、模组非标准面和能力恢复。
- [x] [QA-33 实机记录](./DAG-EXECUTION-GRAPH.md#qa-33-实机记录)区分无插件走查、Jade/JEI 集成、真实侧面输送和交付包复验。最终 JAR 与实例内文件哈希一致；客户端正常退出，`28565` 无监听，Java 进程数为 0。

## Wave 19：设备世界高亮与准星 HUD

- [x] `0.3.0-alpha.4` 的显示契约已写入 [ADR-029](./DECISIONS.md#adr-029设备身份与相对端口)，沿用 v24/v8；见[实施分工](./superpowers/plans/2026-12-04-wave19.md)。
- [x] `9eff85c` 已集成透视面框及正面圆点、巡检与画布定位、丢失红框和主题准星卡片。交叉复核后补上 X 光成员身份复验、远端仅提示方向距离、原地更换容器钥匙后的授权刷新。全量离线门禁：JUnit **609/609**（含 47 项架构守卫与字库）、专服 GameTest **156/156**；双语各 **551** 键。
- [x] 独立复核签收 `9eff85c`。同一 JAR 完成 [QA-32 双语实机验收](./DAG-EXECUTION-GRAPH.md#qa-32-实机记录)，客户端正常退出，`28565` 无监听，Java 进程数为 0。

## Wave 18：设备录入与世界绑定

- [x] [ADR-029](./DECISIONS.md#adr-029设备身份与相对端口) 与[交付分工](./superpowers/plans/2026-12-04-wave18.md)定案。
- [x] `b2cdc3e` 集成录入器、注册表、相对端口与丢失重绑。指定离线门禁通过：JUnit **568/568**（含字库及 47 项零侵入架构守卫，无跳过），专服 GameTest **147/147**。服务器验证六个独立物品面的旋转重绑、全局缓冲双线恢复、同类阵列与注销边界，以及破坏事件与运行时丢失检测。候选 JAR SHA-256：`6E505379EE5C58178220ED38EAC97D0C126838F4120EFD723C2E8E0CA2C723A1`。
- [x] `b2cdc3e` 的[首轮 QA-31](./DAG-EXECUTION-GRAPH.md#qa-31-实机记录)通过。
- [x] `56f2724`、`c0fd88e` 修复旧坐标已不可访问时的重绑、蓝图槽位误配、跨画布双箱隔离和首次探测缺失时的持久 LOST。`c0fd88e` 完整离线门禁：**568/568 JUnit、155/155 专服 GameTest**；双语各 533 键。JAR SHA-256：`32B145E42F8DCDCE84BBF54CBB3B1A9C0C44D2FE68F1419FC855B447369D96AE`。与首轮实机 JAR 比较，479 个条目中 33 个内容变化，客户端、手杖及视觉资源无差异。
- [x] `07b0fd4` 将破坏事件关联到稳定设备 ID，避免同 tick 删除标签后错过实际破坏；蓝图检查只排除当前画布即将被替换的原生绑定。两项均在旧代码实测失败。完整离线门禁 **568/568 JUnit、156/156 专服 GameTest**，含旧世界轮转扫描。JAR SHA-256：`631F1CE20653EDD17594992070A05EDB9C00E37D6FF9452A5AF372636FF2D34C`。
- [x] 交叉复核确认修复；最终 JAR [实机重绑与守恒](./DAG-EXECUTION-GRAPH.md#qa-31-实机记录)通过。补齐 GameTest 超时路径的夹具清理后，同一专服世界复跑完整门禁仍为 **568/568、156/156**；重建与实机 JAR 的 479 个条目解包内容完全一致。已保留实际加载的 JAR，交第一层终审。

## Wave 17：阶段二收官

- [x] [ADR-028](./DECISIONS.md#adr-028可选化学品有界探测与空闲退避) 与[实施分工](./superpowers/plans/2026-12-04-wave17.md)定案。
- [x] `f92ce05` 集成四介质守恒、轮转探测、退避与服主命令。离线 `test --rerun-tasks build runGameTestServer`：JUnit **493/493**（含字库、43 项零侵入守卫及四内核类依赖检查），专服 GameTest **137/137**。双语 469 键和占位符一致；288 条文档内链、142 个锚点，无断链。
- [x] 64 轮、60 条闲线加 4 条忙线：能力查询从 **4,352 次降至 992 次（−77.2%）**，忙线交付不降；启用全服轮转时每轮最多调度 8 线，峰值 9 次查询。候选 JAR SHA-256：`0B5A2EC19267B5964262D8CF93F1BDDAC7C9E4461F67B4C05D4F2C027936DB73`。
- [x] `f92ce05` 的 [QA-30](./MEKANISM-TEST.md#qa-30真实化学品) 已记录真实双化学品、画面与命令回执。
- [x] `1918417` 修复诊断触发旧档加载、范围外脉冲与接力 1× 等待；`ef109be` 修复流体变种、整仓扫描和回流仲裁；`4d0eec2` 修复共享化学罐别名及提供方故障隔离。
- [x] `4d0eec2` 完整离线门禁：**504/504 JUnit、142/142 无模组专服 GameTest**，0 失败、0 跳过；另开 Mekanism 10.7.19.85 专服 **6/6**（含真实 Dynamic Tank 双阀门）。64 线混合负载查询仍减少 **77.2%**；64 条全忙线预热 8 轮后测 32 轮，每轮限 8 线，本机平均 **52.19 μs**、P95 **95 μs**、峰值 **157 μs**。此耗时不代表任意整合包或硬件。候选 JAR SHA-256：`33AF74A1880FBF1BCF179FD59F8840A259216C3F467FE8F94F41BCEE5DD429F8`。
- [x] `4d0eec2` 的双化学品实际交付、跨语言重载和命令回执通过 QA-30 复验。独立终核未发现搬运或调度阻断；`d76783d` 修复概览窄屏按钮的字体测宽与 TOML 引号键的守卫。
- [x] `d76783d` 完整离线门禁：**505/505 JUnit**（无跳过，含字库、47 项架构守卫）、**142/142 无模组 GameTest**，独立真实 Mekanism 专服 **6/6**。最终 JAR SHA-256：`7C0DBE59A77D42F83F0597A5F36404026DBC1204BBCCB0B2B3FFB5BE756E334F`。与 `4d0eec2` 对比 416 个 JAR 条目，仅两个客户端显示类变化。
- [x] `d76783d` 实机通过：紧凑宽度下短标签、计数和悬停全文可读；同一 JAR 的真实双罐交付、断电隔离和服主命令已核对。完整证据见 [QA-30](./MEKANISM-TEST.md#qa-30真实化学品)。Wave 17 本地验收完成，交第一层终审。

## 0.3.0：工厂诊断与画布编辑

- [x] Wave 16 · `0.3.0-alpha.1`：[ADR-027](./DECISIONS.md#adr-027工厂-x-光画布编辑与高级过滤) 定案。
- [x] 按边采样与根因追踪、服务端校验的编辑工具、物品与流体高级过滤已接入 v22/v6。根因按实际端口和可见成员追踪；已回归多次编辑冲突、过滤撤销/重做与阵列成员定位。
- [x] `7ed3caf` 已关闭第二次复核问题：粘贴、撤销与重做在过滤改变时复验主设备、副成员与继电器；旧式流体指纹先匹配 ID，不可解析时物料留在源端。旧规则转换须明确确认。
- [x] `7ed3caf` 通过 `--offline test --rerun-tasks build runGameTestServer`：JUnit **449/449**（无跳过；含 `ChineseFontTest`、38 项架构守卫和三独立传输内核检查），专服 GameTest **122/122**；中英文 **459** 个键和占位符一致，文档内链及锚点无断链。发布 JAR SHA-256：`21720C11DED062E943EFA97CC9A94C5E5D97F3473589C6B7A324E934AE33E0EA`。
- [x] [QA-29 首轮实机](./DAG-EXECUTION-GRAPH.md#qa-29-实机记录)验证热力诊断、过滤守恒、规则复制粘贴、搜索与中文成员/设备定位首击。`faf112e` 修复首轮发现的中文排版问题；修正版全量门禁 **450/450 JUnit、122/122 GameTest**，无失败或跳过。修正版 JAR SHA-256：`35527338EB11842969FEB8E8E870D9530F5772C5B1489C9681BEB13F8227C3B7`。
- [x] `faf112e` 实机定点复验通过：两种主题下中文设备详情可读；真实画布拖动后重开保留坐标，自动排版、撤销及重做与服务端导出一致。详见 [QA-29 记录](./DAG-EXECUTION-GRAPH.md#qa-29-实机记录)。Wave 16 已完成本地验收，待终审。

## 0.2.0：统一图

- [x] Wave 15 定案 [ADR-026](./DECISIONS.md#adr-026跨画布共享缓冲接力与单节点并行机器阵列) 与[实施分工](./superpowers/plans/2026-12-04-wave15.md)。
- [x] Wave 15 候选 `fe71483` 完成交叉复核返修。测试覆盖 512 个蓝图绑定的扫描与确认、阵列候选重排、同介质独立储槽的拒绝、双箱两半授权、跳转重试、双端轮询、全额退款后的后备接管及距离限制。离线 `test --rerun-tasks build runGameTestServer`：JUnit **389/389**（无跳过，含 `ChineseFontTest`、零 Mixin 和独立内核守卫），专用服 GameTest **100/100**；中英文 **385** 个键及占位符一致。
- [x] [QA-28 实机](./DAG-EXECUTION-GRAPH.md#qa-28-实机记录)通过：双向跳转聚焦同一共享箱；三成员轮询、锁定降级、世界高亮与重载库存均已核验。阶段一交付已在本地完成，待终审。

- [x] Wave 14 采用 [ADR-025](./DECISIONS.md#adr-025带缓冲回流与阈值仲裁)；[实施与验收](./superpowers/plans/2026-12-04-wave14-feedback.md)规定模块接口和测试范围。
- [x] Wave 14 候选 `837754f` 通过离线 `test --rerun-tasks build runGameTestServer`：JUnit **340/340**（无跳过，含 `ChineseFontTest`、零 Mixin 和独立内核守卫），专用服 GameTest **77/77**，中英文 **352** 个键及占位符一致。覆盖回收优先、同轮跨面屏障、三介质阈值、溢流底仓、回流缓冲接收资格及 v4 蓝图暂停重载。
- [x] [QA-27 真实水路与双语画布](./DAG-EXECUTION-GRAPH.md#qa-27-实机记录)通过。实机 JAR 与离线门禁构建 SHA-256 一致（`06A48BE777B3F0F2AF1694A5545D5497592368F9F4DEE3AFAE704600499214CE`）；保存退出后 `28565` 无监听，无残留 Java 进程。

- [x] Wave 13 通过 [ADR-024](./DECISIONS.md#adr-024零-mixin-与物理像素抗锯齿) 确定渲染边界；[实施计划](./superpowers/plans/2026-12-04-wave13-renderer.md) 划分着色器、曲线与架构守卫。
- [x] Wave 13 候选 `832e753` 通过离线全量 `test --rerun-tasks build runGameTestServer`：JUnit **284/284**（含 `ChineseFontTest`），专用服 GameTest **67/67**，中英文 **323** 个键及占位符一致。复核发现的叠影、链接后 GLSL 类型不匹配和 AT 配置缺失均已修复。
- [x] QA-26 在 1280×720、GUI 3、RX 9070 XT 上用门禁同一 JAR 验收：Demo／执行图／中控 × 四主题 × 中英文共 24 组，另有 11 张交互截图。10 设备、6 条多介质边的图上可见平滑连线和正确裁剪；实物传送期间命中 GPU 脉冲绘制，资源重载后新着色器继续工作。未见 AutoUI 着色器警告、降级或 GL 错误；原版 `Sampler2` 警告仍在。报告与 35 张原图位于本机 `D:\AutoUI-QA-26`。两次最终客户端均已正常关闭。

- [x] Wave 12 设计契约已采纳：[ADR-023](./DECISIONS.md#adr-023多介质端口与执行能力边界)。[集成计划](./superpowers/plans/2026-12-03-wave12-ports.md)列出图、协议、蓝图及画布的交付边界。
- [x] Wave 12 本地候选 `f9315ad` 通过指定离线 `test --rerun-tasks build runGameTestServer`：JUnit **230/230**（含 `ChineseFontTest`），专用服 GameTest **67/67**，中英文 **323** 个键及参数占位符一致。覆盖同图多流体过滤、FE 分支独立门控、极低预算公平性、损失停线、v3 蓝图确认后重载仍暂停与中控自动恢复。
- [x] [QA-25 混合图实机](./DAG-EXECUTION-GRAPH.md#qa-25-实机记录)通过：同一候选在真实 Mekanism 设备上完成三类传输、过滤与继电器隔离；四图层、双语及三套主题抽检通过，客户端已清场。
- [x] Wave 11 架构与破坏性升级策略已采纳：[ADR-022](./DECISIONS.md#adr-022020-单一执行图与破坏性升级策略)。
- [x] Wave 11 单一图、v18 快照及 v2 存档／蓝图已集成。`0000fd3` 完成离线 `test --rerun-tasks build runGameTestServer`：JUnit **207/207**、专用服 GameTest **60/60**；中英文 **336** 个键及占位符一致，`ChineseFontTest` 通过。模块边界见[交付计划](./superpowers/plans/2026-12-03-wave11.md)。
- [x] [QA-24 双语实机](./DAG-EXECUTION-GRAPH.md#qa-24-实机记录)确认新建、三节点快捷接线、启停与重启读回。实机构建为 `436fa3a`；其后的代码改动仅在服务端，熔炉面、媒体异常和库存槽公平性由上述最终离线门禁覆盖。此分支交付供终审，未发布。

## 任务状态图例

| 状态 | 含义 |
| --- | --- |
| 待办 | 尚未开始 |
| 进行中 | 正在执行 |
| 验收中 | 已提交交付结果，等待复核 |
| 已完成 | 对应交付物已就绪 |
| 阻塞 | 缺少继续推进的条件，需记录原因 |

## Phase 0：项目初始化与文档基线

- [x] 确立项目统筹与执行规范（见 [AGENTS.md](../AGENTS.md)）
- [x] 建立项目基础文档体系（[AGENTS.md](../AGENTS.md)、[README.md](../README.md)、[docs/](./README.md)）
- [x] 完成首轮科技模组、物流模组、UI 和本机环境[调研](./RESEARCH.md)
- [x] 记录高清、信息密度、美观、兼容和皮肤的[验收要求](./PRD.md#画布信息密度与皮肤)
- [x] 记录工厂中控定位、核心能力与[候选分期](./PRD.md#功能范围)
- [ ] 确认建议的 MVP 范围与必须兼容的整合包（[PRD](./PRD.md)）
- [x] 为候选平台建立 Gradle 构建与单元测试基线
- [x] 配置版本管理、CI 工作流和[公开协作规则](./GOVERNANCE.md)
- [x] 验证本预览版的平台、原生画布和换肤路线（[QA-23](./DAG-EXECUTION-GRAPH.md#qa-23-实机记录)）。
- [x] 根据验证结果记录预览版[技术栈与总体架构](./ARCHITECTURE.md)。

## Phase 1：产线验证

- [x] 实现原生[游戏内画布原型](./UI-PROTOTYPE.md)，已在单人测试世界验证示例产线、连线编辑与换肤
- [x] 验证[真实单箱物品产线](./LIVE-LINE.md)的绑定、送料、堵塞和持久化
- [x] 接入[原版熔炉](./LIVE-LINE.md#熔炉接入)，验证加工、分段诊断和燃料槽隔离
- [x] 用[库存红石继电器](./STOCK-RELAY.md)验证独立设备控制
- [x] 让[实时节点画布](./LIVE-LINE.md#实时节点总览)展示服务端数据和异常
- [x] 验证[真实物品连线编辑](./LIVE-LINE.md#连线编辑)能改变服务端运输并保存，覆盖断开、换线暂停和拒绝
- [x] 定案生存锚点为区域工厂中控台（[ADR-018](./DECISIONS.md#adr-018采用区域工厂中控台方块定案生存锚点与后台恢复)）
- [x] 在[富集机实测](./MEKANISM-TEST.md)及 [QA-23](./DAG-EXECUTION-GRAPH.md#qa-23-实机记录)范围内测通远程送料、独立红石控制和画布排错；整合包规模性能另行验收。
- [x] 验证[输入组原型](./SOURCE-GROUP.md)的轮询与故障定位
- [x] 验证[输入组成员检查器](./SOURCE-GROUP.md)：分页、异常筛选、服务端安全解绑
- [x] 验证[富集机适配](./MEKANISM-TEST.md)：真实送料、侧面约束、反压与独立红石控制
- [x] 实现 [Alpha.16](./PRD.md#alpha16-验收切片)：多产线、通用能力适配、输入过滤及蓝图剪贴板。自动化验收见[实施记录](./superpowers/plans/2026-12-03-alpha16-live-line.md#verification)。
- [x] 实现 Alpha.17 [实时画布增强](./LIVE-LINE.md#实时节点总览)：v11 吞吐速率与继电器位置、3D 设备定位、流动脉冲、卡片绕线与一键自动整理。已通过 76 项 JUnit、离线构建与 21 项专用服 GameTest 门禁。
- [x] 实现 Alpha.18 [输出组](./SOURCE-GROUP.md#alpha18-输出组)：优先填充、轮询分流、成员检查器、动态容器图标、机器拒收诊断和八条线的服务端调度基线。离线构建、77 项 JUnit 与 28 项专用服 GameTest 通过。
- [x] 实现 Alpha.19 [并行机器组](./SOURCE-GROUP.md#alpha19-机器组)、[产线命名与健康总览](./LIVE-LINE.md#产线命名与总览)及 [Mekanism 空槽拒收修复](./DECISIONS.md#adr-016区分空槽拒收与容量堵塞)。v13 离线构建、84 项 JUnit（含 `ChineseFontTest`）和 37 项专用服 GameTest 全部通过；[验证命令](./superpowers/plans/2026-12-03-alpha19-machine-arrays.md#验证)。
- [x] 实现 Alpha.20 [独立 FE 与流体链路](./MEDIA-TRANSPORT.md)，通过 v14 离线门禁；[实施与验证记录](./superpowers/plans/2026-12-03-alpha20-fluid-energy.md#phase-b接入-alpha19-之后的真实产线)。
- [x] 实现 Alpha.21 [工厂中控台](./FACTORY-CONTROLLER.md)、生存权限与受控自动恢复，通过 v15 离线门禁；[实施与验证记录](./superpowers/plans/2026-12-03-alpha21-factory-controller.md#验证记录)。
- [x] Alpha.22 [产线耗时与蓝图预览绑定](./PROFILER-AND-BLUEPRINT-MATCH.md)完成 v16 离线验收。
- [x] [QA-22 实机验收](./PROFILER-AND-BLUEPRINT-MATCH.md#qa-22-实机验收)：中控台、Laboratory / Terminal、耗时与扫描确认后暂停。
- [x] Alpha.23 [有界 DAG 执行图](./DAG-EXECUTION-GRAPH.md)：v17 离线门禁 JUnit 220/220（含 `ChineseFontTest`）、GameTest 76/76，其中新增 DAG 世界用例 14 项。原协议通道用例随版本从 v16 更新为 v17。
- [x] [QA-23 实机验收](./DAG-EXECUTION-GRAPH.md#qa-23-实机记录)：服务端库存守恒、双继电器独立门控、旧线快捷键及双语画布复拍通过，已清场。
- [x] Wave 10：整理[首个公开预览候选说明](../CHANGELOG.md)、升级边界及本地 PR 草案。推送、PR、合并和预发布由维护者确认后按[发布流程](./GOVERNANCE.md#发布流程)执行。
- [ ] 在隔离 Mekanism 实例完成 [Phase C 实机验收](./MEDIA-TRANSPORT.md#mekanism-实机适配)。
- [ ] 验证标签组扩容、成员展开与定位，记录服务端负载与实际吞吐（[性能验证](./ARCHITECTURE.md#构建测试与质量保障基线)）

后续生态集成和工作流复用能力见 [PRD 候选分期](./PRD.md#功能范围)。
