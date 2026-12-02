# 聚合输入组实施计划

> 按项目规范由当前会话直接执行。先写行为测试，再实现并复验。

**目标：** 用现有实时画布操作多个实际输入箱，并保持受限调度和故障定位。

**设计：** [聚合输入组原型](../../SOURCE-GROUP.md)。

1. 在 `LiveLineGameTests` 验证多个真实输入共享一条线、单轮上限、故障后的继续运输、移除故障绑定和 NBT 往返。再改 `LiveLineData` 和 `LiveLineService`。
2. 在 `LiveLineNetwork` 同步工具动作与组读数；`AutoUiClient` 绑定按键，`FactoryScreen` 在输入卡片和检查器上显示组读数，补充中英文界面。
3. 专用服通过 `build runGameTestServer`，实机读取多个输入和输出的服务端库存，确认任一成员不能绕过原有访问限制；截图留档。64 成员基准单独记录。
