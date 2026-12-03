# 产线剖析、蓝图世界匹配与内置主题

## Wave 8：真实产线接入契约

- 当前线检查器与跨线总览展示服务端实测的每线耗时和 50 ms 预算占比。没有采样的线不应被误报为已测得零耗时。采样随运行时绑定释放，不写入存档。
- 扫描仅在服务器上处理玩家当前产线；生存模式以已加载且可交互的自有中控台为中心，三维半径 64 格。扫描不得加载区块、打开战利品箱或用无向能力代替禁用面。原有 OP/房主 128 格直绑入口保留。
- 预览展示各槽位匹配结果和未匹配原因，不修改配置或运行状态。确认时服务器必须再次验证当前产线、访问权限和预览所指设备；过期或不完整的方案不能部分写入。成功绑定后物品、FE 与流体均暂停，必须手动启动。
- 协议版本和信任边界见 [ADR-020](./DECISIONS.md#adr-020蓝图扫描与确认分离运行耗时按需同步)。

## Wave 7B：独立核心

本轮只交付独立核心与主题资源，不修改现有调度、网络协议、存档、界面或蓝图格式。[架构边界与测试策略](./ARCHITECTURE.md)仍适用。

## 产线性能剖析

`LineProfiler` 由服务端调度线程独占。每次实际调度结束后，由调用方以 `System.nanoTime()` 测得差值，直接调用已注册的采样器 `recordNanos(long)`。默认每线用一个 64 项 `long[]` 环形缓冲（512 B 样本数据）；热路径只钳位负值为 0、写入样本和更新计数，O(1)，不查表、不排序、不分配堆对象。快照只在观测时构建，最多复制并排序 64 项，不在每次调度时计算分位数。

| 指标 | 定义 |
| --- | --- |
| `samples` | 自注册或清空以来的调度周期数，含耗时为 0 的周期；达到 `Long.MAX_VALUE` 后饱和。 |
| `lastMicros` | 最近一次调度耗时，纳秒转换为整微秒。 |
| `avgMicros` | 最近最多 64 个样本的算术平均耗时，保留小数微秒。 |
| `p95Micros` | 同一窗口的最近秩分位数：升序第 `ceil(0.95 × n)` 项，从 1 开始计，转换为整微秒。 |
| `maxMicros` | 同一窗口的峰值，转换为整微秒；被环形覆盖后不再计入。 |
| `tickBudgetPercent` | `avgMicros / 50,000 × 100`，可超过 100%。表示一次调度相对于单 tick（50 ms）的平均成本，不是整服 MSPT，也不折算跨 tick 的调度间隔。 |

无样本时各指标为 0。`LineProfiler.Registry` 以维度 ID 和产线 ID 注册采样器，默认最多 1024 条（512 KiB 样本数据，另有索引与对象开销）；满额拒绝新条目但保留既有条目。清空指定线保留其注册，移除释放名额；删除线、卸载世界或停止服务器时应移除关联注册并丢弃调用方持有的采样器。可在服务端按需取得不可变快照，经现有查看权限过滤后接入画布产线总览和中控诊断，本轮不接线、不持久化。

## 蓝图世界匹配

`BlueprintWorldMatcher` 接受同一维度、同一锚点下的候选快照，坐标是方块整数坐标，距离是至锚点的平方距离。`WorldDeviceCandidate` 记录注册 ID、物品/机器/能量/流体能力和可选默认侧面；侧面是建议，不保证可读写。未来由 `FactoryController` 的 64 格半径适配层探测已加载、可访问的方块，并在探测端限制候选数量；核心不依赖 Minecraft，也不读取世界。

`requirementsFrom(WorkflowBlueprint)` 保留逻辑节点 ID 与顺序，每个物理节点提取一个名额：`SOURCE` → 物品源、`MACHINE`/`FOUNDRY` → 机器、`STORAGE` → 物品目标，四类能量及流体端点保持源/目标角色。纯逻辑或观察节点不匹配。可选节点参数 `block_id` 是完整 `namespace:path` 注册 ID 提示，格式无效时忽略；不解释画布坐标或连线为世界绑定。显式 `SlotRequirement` 可为一组设备请求 1 至 256 个同角色名额，槽位 ID 不得重复。

1. 只读取输入列表的前 256 个候选，超出时设置 `truncated`。调用方需提供稳定的输入顺序，优先把希望纳入预算的设备放在前面；不再遍历尾部挑选近邻。
2. 角色能力是硬前提：物品源/目标要求 `hasItem`，机器要求 `isMachine`，其余分别要求 `hasEnergy` 或 `hasFluid`。在兼容候选中先为所有槽位分配精确 ID，再分配能力回退。每轮以距离升序、坐标 `x/y/z` 字典序选取设备；同坐标的候选变体再按 ID、能力和侧面决胜。槽位之间争用时按需求列表顺序决定，任何同坐标候选只能分配一次。这是确定性的优先级推荐，不为求全改派既有分配。
3. `MatchPlan` 按需求顺序返回每个槽位及其设备列表。未满槽位报告缺失数量，原因是 `NO_COMPATIBLE_DEVICE`（已检查范围内没有所需能力）或 `COMPATIBLE_DEVICES_EXHAUSTED`（有兼容候选但可分配坐标不足）。`isComplete()` 表示没有缺失，`truncated` 独立提示扫描边界。

匹配结果只用于预览。未来显式确认部署时，服务端仍须复核权限、区块状态、侧面输入/输出能力和实际产线组上限；匹配和绑定均不得自动启动传输。

## 内置主题

- **Laboratory**：冷白画布与浅灰面板，深石板正文。物品橙、数值蓝、信号紫、能量深金、流体青、警告红以较深的色阶落在浅底上，细线和标签均可辨认。
- **Terminal**：墨绿黑底、翠绿焦点和清晰的浅色文字，用暖橙、冰蓝、淡紫、琥珀、青蓝和珊瑚红区分线缆与告警，避免所有状态都依赖绿色亮度区分。

新资源在 `assets/autoui/themes` 下按现有加载器发现：`version: 1`、1 至 32 字符的可读名称、全部 17 个小写色键均显式使用 `#RRGGBB`。以 sRGB 相对亮度计算对比度，正文和次级文字在画布和面板上至少为 `4.5:1`；新主题还覆盖全局背景、控件表面和悬停底色，并对用于标签的强调色、线缆色和告警色应用这一下限。旧 `industrial` 和 `contrast` 不改文件：缺省名称取现有翻译，缺省 `energy`、`fluid` 取 `UiTheme.Color` 的默认色，测试以实际生效值验证同一契约。

## 验证范围

- `LineProfilerTest`：空快照、覆盖边界、分位数与均值、负值、tick 预算、维度隔离与容量回收。
- `BlueprintWorldMatcherTest`：从蓝图提取、精确/能力优先级、坐标排他、顺序、阵列、缺失原因和候选扫描边界。
- `ThemeResourcesTest`：遍历打包的主题，检查版本、名称、语义色和亮度对比。
- 先运行新测试确认能发现缺失的实现，再运行全量 JUnit 与专用服 GameTest。本轮未启动客户端或运行 MCP；匹配器及剖析器尚未接入游戏交互。

**验证记录（2026-12-03）：**

```powershell
$realTemp = Join-Path $env:LOCALAPPDATA 'Temp'
$env:AUTOUI_LOCAL_MAVEN = Join-Path $realTemp 'autoui-maven-repository'
.\gradlew.bat --offline -I (Join-Path $realTemp 'autoui-local-cache.init.gradle') test --rerun-tasks compileJava compileTestJava compileGameTestJava -x downloadAssets --console=plain
.\gradlew.bat --offline -I (Join-Path $realTemp 'autoui-local-cache.init.gradle') runGameTestServer -x downloadAssets --console=plain
```

JUnit 155/155，通过三项编译；新增剖析 8 项、匹配 9 项、主题 4 项，零失败、错误或跳过。专用服 GameTest 46/46；首次启动生成本地资产配置后，再跳过资产下载任务复跑。`jdeps -s` 确认剖析包只依赖 `java.base`，`javap -c` 确认 `recordNanos` 没有堆分配指令。
