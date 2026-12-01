# Minecraft 节点式生产线：技术调研

调研日期：2026-12-01。本文记录候选方案与证据；首轮验证建议见 [ADR-004](./DECISIONS.md#adr-004首轮验证平台与节点画布路线提议)，目标与范围见 [PRD](./PRD.md)。

## 现成方案与源码入口

| 项目 | 已确认的能力 | AutoUI 可以借鉴什么 |
| --- | --- | --- |
| [Retro Factory Manager](https://modrinth.com/mod/super-factory-manager-retro) · [源码](https://github.com/breakinblocks/RetroSFM) | 依赖 SFM；1.21.1 NeoForge 发行包有游戏内蓝图编辑器，支持连线、平移缩放、端口吸附、生成和导入 SFML，覆盖定时、条件与物品、流体、能量等资源。 | 应先实测编辑体验和生成结果。若目标只是给 SFM 提供图形编程，该项目已经覆盖很多工作。 |
| [SFM-Flow](https://modrinth.com/mod/sfm-flow) · [源码](https://github.com/ScottDTA/SFM-Flow) | 1.21.1 NeoForge 的独立 Alpha 项目，有流程图画布、线缆扫描、设备节点和附加组件注册 API。源码标注 MIT，原始素材另有署名要求。 | 这是 AutoUI 更直接的对照。应实测它的设备绑定、实时状态和故障定位；如果线缆体系可接受，先评估扩展现有模组。如果想直接管理玩家已有的设备、不另铺线缆，则验证直绑和逐段阻塞提示是否能带来差异。 |
| [Star Factory Manager / SFM](https://github.com/TeamDman/SuperFactoryManager) · [作者发布页](https://modrinth.com/mod/super-factory-manager) | 管理器用标签关联库存，通过 SFML 程序定时或按条件执行资源转移。 | 参考标签到端点的映射、调度和资源语义。后续可考虑显式导出 SFML；首轮无需接管或读取其他管理器的执行状态。 |
| [Pipez](https://github.com/henkelmax/pipez) · [1.21.1 管道源码](https://github.com/henkelmax/pipez/blob/1.21.1/src/main/java/de/maxhenkel/pipez/blocks/tileentity/PipeTileEntity.java) | 使用独立的管道线路与抽取端配置，提供过滤、传输速率和分配模式；`PipeTileEntity` 使用按位置和方向的 `BlockCapabilityCache`。 | 参考物品过滤、目标分配和传输上限。第一条生产线可通过仓储方块的标准接口接入已有管网；未验证 Pipez 提供稳定的跨模组管网拓扑接口。 |
| [Mekanism](https://github.com/mekanism/Mekanism) · [1.21.1 源码](https://github.com/mekanism/Mekanism/tree/1.21.x) | 公开源码及 1.21.1 NeoForge 发布；机器有面向不同侧面的输入输出配置。 | 用 `TileEntityEnrichmentChamber`、`TileComponentConfig`、`TileComponentEjector` 理解侧面配置和自动输出；适合作为第二个真实机器样本。通用接口不保证能读到机器的配方进度或配置信息。 |
| [GregTech CEu Modern](https://github.com/GregTechCEu/GregTech-Modern) · [作者发布页](https://modrinth.com/mod/gregtechceu-modern) | 公开机器、配方能力与多方块相关源码；默认分支为 1.20.1，仓库说明同时列出 1.20.1 Forge 和 1.21.1+ NeoForge。 | 研究机器能力与多方块仓口如何映射成端点；在明确指定整合包后，再按其实际安装的发行包验证。 |

[ComfyUI 官方工作流文档](https://docs.comfy.org/interface/workflows)是交互参考：节点代表步骤，连线表达关系，整张画布可保存。在 AutoUI 中，设备可能缺料、停机、不可访问或被拆除；边和节点需要展示对应原因。

## 游戏内 UI 候选

| 路线 | 已核实的事实 | 风险与首轮验证重点 |
| --- | --- | --- |
| **Minecraft 原生 `Screen` + `GuiGraphics`** | [NeoForge 的 1.21.1 屏幕文档](https://docs.neoforged.net/docs/1.21.1/gui/screens/)覆盖绘制、输入、焦点和裁剪。画布可以用自定义组件实现。 | 额外运行时依赖最少，游戏图标和输入可沿用原生接口。需自己实现画布坐标、缩放、框选、连线命中、裁剪和渲染性能；先验证中文、不同 GUI 缩放及编辑手感。 |
| **LDLib2 / KilaGraph** | [LDLib2](https://github.com/Low-Drag-MC/LDLib2) 是游戏内 UI 和模块化控件库。检查过 [1.21.1 NeoForge 2.2.44 发行包](https://modrinth.com/mod/ldlib/version/s7Uru4V0)，已包含 `GraphView`、`GraphEditorView`、`GraphModel` 等类，见[图编辑组件文档](https://low-drag-mc.github.io/LowDragMC-Doc/en/ldlib2/node-graph-toolkit/)；[KilaGraph](https://github.com/Low-Drag-MC/KilaGraph) 是使用该工具包的独立图应用。 | 对照端口样式、图编辑、中文和动态反馈，为原生方案提供体验基准。 |
| **AUI（ApricityUI / 晴雪 UI）** | [Tower-of-Sighs/AUI 主仓库](https://github.com/Tower-of-Sighs/AUI)和[作者文档](https://doc.sighs.cc/ApricityUI/intro/)确认其支持以 HTML/CSS/JS 绘制游戏内界面；[1.3.2 发布页](https://modrinth.com/mod/apricityui/version/zvKYAERu)标明支持 1.21.1 NeoForge，并记录了内联 SVG 支持的修改。检查过该发行包，包含独立 WebView 桥和 Windows x64 原生库。作者文档对内置渲染与系统 WebView 分开说明，后者记录的交互能力主要是转发硬件输入。 | 可以先试原生 AUI 画布。若打算复用 [React Flow](https://reactflow.dev/learn/customization/custom-edges)，实际测试 SVG、浏览器事件与尺寸测量；若改用 WebView，还需验证双向消息、资源离线加载、中文输入、原生运行时和整合包分发。 |
| **Modern UI / MCEF** | [Modern UI](https://github.com/BloCamLimb/ModernUI)是文本、布局与控件框架；[MCEF](https://github.com/CinemaMod/mcef)提供 Chromium 嵌入。 | 可作为排版或浏览器内核的备选。前者仍需实现图编辑；后者需另外核实目标加载器、客户端二进制和分发成本。一开始无需同时引入。 |

- **LDLib2：** [样式表文档](https://low-drag-mc.github.io/LowDragMC-Doc/en/ldlib2/ui/preliminary/stylesheet.html)列出资源包覆盖，[教程](https://low-drag-mc.github.io/LowDragMC-Doc/en/ldlib2/ui/getting_start.html)有游戏内切换示例，[图工具文档](https://low-drag-mc.github.io/LowDragMC-Doc/en/ldlib2/node-graph-toolkit/commands-and-customization.html)说明了自定义节点图标和端口。其[字体文档](https://low-drag-mc.github.io/LowDragMC-Doc/en/ldlib2/ui/fonts.html)列出缩放用的平滑字体与原版兼容模式，并注明装有 Modern UI 时回退到兼容路径。需在目标发行包实测字体回退及连线与节点能否一起换肤。
- **AUI：** [1.21.1 NeoForge 发行说明](https://modrinth.com/mod/apricityui/version/zvKYAERu)记录了运行时样式重载和内联 SVG 样式。换肤是合理的试验项，仍需核对该发行线的源码与维护范围，并实测图形、字体、输入和整合包兼容性。

## 本机工具与首条真实生产线

- 本地 IC2 移植参考工程含 `forge-1.20.1`、`neoforge-1.21.1`、两套 `runClient`/`runServer` 配置和构建产物。其 Gradle Wrapper 使用 8.12.1，构建插件是 ModDevGradle `2.0.148`；两个模块配置的 Java 工具链分别是 17 和 21。该参考工程不是 AutoUI 的构建依赖。
- 原型构建使用 JDK 21。若未来选择 Forge 1.20.1，请按 [Forge 1.20.1 文档](https://docs.minecraftforge.net/en/1.20.1/gettingstarted/)配置 JDK 17。
- 参考工程的 `neoforge-1.21.1/src/main/java/ic2/neoforge/Ic2NeoForgeMod.java` 为机器注册 `Capabilities.ItemHandler.BLOCK`；同模块的 `Ic2MachineBlockEntity` 也使用 `IItemHandler` 与邻接方块交互。可用已供电的粉碎机或电炉和两个箱子验证真实生产线：**输入箱 → 机器 → 输出箱**。注册能力不等于任意方向、任意槽都能操作，需在游戏内验证选定面的插入和抽取。
- AutoUI 的原型使用参考工程的 Gradle Wrapper 四件套独立构建，参与运行的依赖见[原型记录](./UI-PROTOTYPE.md)。IC2 的本地移植元数据标注 `All Rights Reserved (Local Port)`；AutoUI 不打包其机器源码、素材、工具或 JAR。

## 首轮验证清单

1. **跑现成方案作为对照。** 在首轮候选平台分别体验 Retro Factory Manager 和 SFM-Flow，记录绑定步骤、组设备能力、逐段状态、失败原因与恢复操作。
2. **做轻量画布，按同一张图比较。** 优先验证原生 `Screen` 的交互与主题；LDLib2、AUI 可用作对照。按 [PRD 验收矩阵](./PRD.md#画布信息密度与皮肤)记录缩放、换肤、中文输入、整合包组合与性能。
3. **接通真实产线。** 先用原版箱子确认物品转移，再接参考 IC2 机器或另一个已验证端口的真实设备。按 [PRD 验收场景](./PRD.md#里程碑验收标准)覆盖条件控制、故障恢复、物品守恒、保存重进和标签组规模；另测能力缺失、机器拆除和区块卸载。
4. **确定首个专用集成。** 确认实际能读取哪些遥测、能控制哪些机器，再验证 AE2 作为可选上游或下游；选定 AE2 版本之后再核实请求接口。设备不提供的数据保留为未知。
