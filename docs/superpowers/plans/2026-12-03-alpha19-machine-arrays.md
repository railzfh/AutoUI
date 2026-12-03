# Alpha.19 机器阵列与产线总览实施计划

**目标：** 多台同类机器在一个实时画布节点内并行处理，产线可命名并按 ID 直接切换。

**设计：** [ADR-015](../../DECISIONS.md#adr-015并行阵列共享单条产线的搬运预算)、[机器组](../../SOURCE-GROUP.md#alpha19-机器组)和[产线命名与总览](../../LIVE-LINE.md#产线命名与总览)。

1. 在 `LiveLineGameTests` 先验证存档读取、成员增删与迁移；在 JUnit 验证名称的长度及清洗边界。再给 `LiveLineData` 增加配置和观测，给 `LiveLineService` 增加安全绑定与独立的送料、出料游标。
2. 用真实高炉同时加工、缺失成员跳过及 64 台阵列测试每轮探测和运输预算。用能力夹具验证不同输入与机器可以轮到彼此，已有输出优先顺序不受影响。
3. 在 `LiveLineNetwork` 将成员请求、快照、改名与按 ID 选线升级到 v13。测试变更只作用于指定的当前产线、总览数据来源与编码往返。
4. `AutoUiClient` 接通潜行动作与请求；`FactoryScreen` 绘制叠在画布上的总览和机器诊断，`GroupMembersScreen` 增加机器组，`RenameLineScreen` 负责文本输入。同步语言文件和字库。
5. 用恒报有效但在插入时拒收的侧面能力复现 QA-18 Case 15。按 [ADR-016](../../DECISIONS.md#adr-016区分空槽拒收与容量堵塞)修正 `LiveLineService`，回归单槽、跨槽位窗口和跨机器探测的优先级。
6. 从 `4cd0949` 的隔离 worktree 运行完整离线 JUnit、构建、专用服 GameTest，记录结果后提交一个本地提交。

## 验证

本机使用已有的本地 Maven 缓存；专用服门禁不重新下载客户端资源。结果见[任务追踪](../../TASKS.md)。

```powershell
$env:AUTOUI_LOCAL_MAVEN = Join-Path $env:TEMP 'autoui-maven-repository'
.\gradlew.bat --offline -I (Join-Path $env:TEMP 'autoui-local-cache.init.gradle') test --rerun-tasks build runGameTestServer -x downloadAssets --console=plain
```

字库用 `python tools/subset_cjk_font.py C:\Windows\Fonts\NotoSansSC-VF.ttf` 重建，保留 354 个 CJK 字形。标准能力夹具覆盖空槽拒收、满槽堵塞、跨机器和槽位窗口归并，以及满箱暂缓进料后恢复。新界面的窗口缩放和真实 Mekanism 富集机仍待实机复验。
