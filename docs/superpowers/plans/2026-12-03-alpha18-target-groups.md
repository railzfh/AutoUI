# Alpha.18 输出组实施计划

**目标：** 在现有实时产线上添加有界输出分配、容器图标和精准拒收诊断。

**设计：** [ADR-014](../../DECISIONS.md#adr-014输出端以有界扫描选择交付容器)和[输出组操作约定](../../SOURCE-GROUP.md#alpha18-输出组)。

1. 先用 `LiveLineGameTests` 复现标准能力机器无配方时的误报。给 `ItemTransfer` 增加候选有效性判定，并让 `TransferSlots` 继续扫描未检查的大库存槽位。
2. 给 `LiveLineData` 和 `LiveLineNetwork` 增加组成员、分配策略和主端点标识。验证旧存档回退、安全解绑、协议往返和 64 个端点上限。`LiveLineService` 维护输出扫描游标，并在同一轮扫描中让相同的输入候选有机会尝试每个输出。
3. 将 F6/F7 的潜行动作接入 v12，复用成员检查器；画布只增加输出组标题、异常和操作，不为成员创建新节点。更新语言资源并检查内置字库。
4. 运行八条线、每线 64 个输出、共 40 轮的 GameTest，逐轮观察实际交付，校验最终库存守恒与完整轮询；记录耗时，不以机器速度决定通过。运行离线全量门禁后提交一个本地提交。

## 验证

- 本机 Gradle 8.12.1：`--no-daemon --offline -I autoui-local-cache.init.gradle test --rerun-tasks build runGameTestServer --console=plain`。77 项 JUnit 与 28 项专用服 GameTest 通过，构建成功。
- 测试先复现标准能力机器拒收被误报为堵塞，以及主输出尚有未扫描槽位时错误溢出；修复后两项均通过。
- 字库重编为 350 个字形，`ChineseFontTest` 通过。调度数据见[输出组基准](../../SOURCE-GROUP.md#alpha18-输出组)。
