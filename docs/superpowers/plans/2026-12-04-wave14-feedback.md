# Wave 14 实施与验收

[ADR-025](../../DECISIONS.md#adr-025带缓冲回流与阈值仲裁) 是策略的唯一契约。三个隔离交付面共用以下 Java 接口，保留旧构造器供默认常规边调用。

| 交付面 | 文件边界与接口 | 验收 |
| --- | --- | --- |
| 图和执行 | `logistics.dag`（不含 codec）、`DagDispatch`、`DagLineState` 与独立传输内核；新建同包 `EdgeRole`、`ThresholdRule(Mode mode, Unit unit, int value)`，`Mode` 为 NONE/TARGET_BELOW/SOURCE_ABOVE，`Unit` 为 ABSOLUTE/PERCENT，常量 `ThresholdRule.NONE`。`DagGraph.Edge` 在现有字段之后追加 `EdgeRole role, int priority, ThresholdRule threshold`。 | Kahn、预算竞争、过滤隔离、取整与同轮屏障；三内核守恒。 |
| 协议和存储 | `DagNetwork`、`DagGraphEditing`、`LiveLineService`、图 codec、产线表、蓝图与扫描；`EdgeView` 和 `Request` 均追加相同三个字段；`ADD_EDGE` 可带角色直接建回流，`SET_POLICY` 以 `a=edgeId, b=-1` 原子编辑。 | 有界 v20 往返、旧 v3 拒收、v4 保存与扫描确认后暂停；编辑失败保持原图。 |
| 客户端 | `client.dag`、主题绘制、双语资源与字体；使用上述请求和快照，禁止客户端自行改变运行许可。 | 角色可区分和命中，闭环可直接建，检查器支持单位、快捷与微调；双语低分辨率实机核查。 |

集成后在专用服验证共享液罐的回收优先和半罐补液、物品控量与双箱屏障、溢流保底以及蓝图暂停恢复。独立复核后运行离线全量门禁，使用同一 JAR 在隔离的 QA-27 实例采集真实 Mekanism NBT、双语画布和日志；证据分别记入任务追踪。
