# 游戏内产线画布原型

**目标：** 在 Minecraft 1.21.1 NeoForge 客户端按可改绑的快捷键打开 AutoUI，用演示产线验证核心编辑和排错流程。首轮设计由 [产品需求](./PRD.md#画布信息密度与皮肤) 与 [ADR-004](./DECISIONS.md#adr-004首轮验证平台与节点画布路线提议) 约束。

中间是默认铺满的画布，左边添加物品和控制节点，右边显示选中节点的状态与端口。初始视图展示输入箱、粉碎机、输出箱和控制规则，默认选中堵塞的输出箱。连线以颜色和线型区分物品、数值与信号，故障另有标识。按钮提供适应画布、快速定位堵点、切换主题和关闭界面。首轮只使用示例数据；界面明确标出模拟状态，不操作任何世界方块。

## 实现与验证

1. **构建基线：** 使用参考工程的 Wrapper 四件套与可缓存的 NeoForge 21.1.268、Java 21；独立项目、无 UI 前置。`build.gradle` 注册客户端运行及测试，`META-INF/neoforge.mods.toml` 声明模组。
2. **画布规则：** 先在 `CanvasModelTest` 覆盖端口类型、输入唯一性、删除节点清理边和指针锚定缩放。`CanvasModel` 管理画布节点和连线，`Viewport` 管理坐标变换；测试不需要启动游戏。
3. **游戏界面：** `FactoryScreen` 使用原生 `Screen`、`GuiGraphics` 与字体提供器。客户端入口单独注册按键。滚轮缩放、中键或空白处拖拽平移、左键拖节点和端口；从左栏加节点，Delete 删除选中节点，Home 适应画布。主题从客户端资源读取，内置工业深色与高对比两套，资源包可增加或覆盖主题，选择在本地保存。
4. **交付：** 运行 `gradlew.bat test build`，检查 JAR 资源并启动开发客户端。检查界面入口、布局和皮肤；将实测范围与待验证组合写回 [任务追踪](./TASKS.md)。

**不在本轮：** 世界设备绑定、服务端执行、真实遥测、共享存档与资源传输。该原型不锁定正式发行平台。

## 验证记录

- 六项 JUnit 测试验证端口方向与类型、占用输入、删节点/删边、演示异常与指针锚定缩放和适应视图。JAR 包含客户端入口、主题、两种语言和字体资源。
- Windows 上启动 Minecraft 1.21.1 / NeoForge 21.1.268 开发客户端进入单人世界。实测 F8 入口、移动节点、右键断开并重新拖线，能显示示例堵塞；切换工业深色、高对比和 Aurora 后，选中节点、节点数、连线数和原视角均保留。
- [工业深色实机图](./screenshots/factory-industrial.png)与 [Aurora 实机图](./screenshots/factory-aurora.png)由 Minecraft 直接捕获，均为 1600×900。完整分辨率矩阵、光影与整合包组合、专用服务器以及客户端压力测试待测。
- 本机构建访问 NeoForge Maven 曾遇到 TLS 握手失败；本轮使用本机缓存材料和 Gradle 本地 Maven 仓库完成构建，游戏资源使用已校验的本地缓存。这是验证环境的网络限制，不是运行时依赖。

## 使用自定义皮肤

将 `examples/Aurora Skin` 文件夹或打包后的 `AutoUI-Aurora-Skin.zip` 放入游戏实例的 `resourcepacks` 并启用。重新打开界面后，顶部皮肤按钮会把 Aurora 纳入轮换。自定义配色通过 `assets/autoui/themes/<id>.json` 提供：`version` 为 `1`；`name` 是显示名；颜色使用 `#RRGGBB`。缺失颜色使用默认值，指定主题缺失时回到工业深色。

内置字体使用 Noto Sans Regular、Noto Sans SemiBold，以及覆盖本模组简体中文文案的 Noto Sans SC 子集；字体许可随 JAR 放在 `META-INF/NOTICE-NotoSans*-OFL.txt`。其他字符回退到 Minecraft 默认字体。

更新 `zh_cn.json` 时，构建会检查画布字体是否覆盖内置汉字和中文标点。需要更新子集时，使用 Noto CJK `Sans2.004` 中 `Sans/Variable/TTF/Subset/NotoSansSC-VF.ttf` 和 Python `fontTools` 运行 `python tools/subset_cjk_font.py <上游字体路径>`。脚本保留静态 Regular 字重并使用 `AutoUI CJK` 名称。FontTools 仅用于维护字体资源，运行模组不需要 Python。

Alpha.11 用 FontTools 4.69.1 生成了 330 个字形，连续两次构建子集的文件一致。[简体中文实机画布](./screenshots/live-canvas-zh-cn.png)覆盖输入组、经炉路径和状态说明。

## Windows 客户端保存后异常退出

2026 年 12 月 2 日 00:37:56（本机时间），Minecraft 日志记录所有维度保存完成，随后 Windows 报告 Microsoft JDK 21 客户端原生访问异常（`0xC0000005`），`runClient` 最终以 `0xC000041D`（`-1073740771`）结束。这次客户端未加载 MCP Test。对照 Zulu JDK 21 下两次同类故障，三份转储中的异常线程栈顶返回地址都落在豆包输入法 `tsf-oime-core.dll` 的同一调用点。其他原生异常码不按同一故障归类。

用测试存档副本、Microsoft JDK 21 和相同 NeoForge 版本对照了四种情况：基础 NeoForge、只装 AutoUI、AutoUI 加 MCP Test，以及 AutoUI 加 MCP Test 并跑完熔炉回归，均正常保存并以退出码 0 结束。基础 NeoForge 试验从带 AutoUI 的存档副本加载，因此测试数据包报告缺少 AutoUI 方块。这些结果不足以证明问题已消失，也不覆盖所有输入法或整合包组合。

如果再次遇到相同退出码，可在下一次启动前临时切换 Windows 输入法为英文键盘，保持 Minecraft 简体中文界面不变，重跑相同操作并检查进程退出码。这个方法用于隔离输入法，尚未验证为稳定修复；不要因为日志显示存档完成就把非零退出改判为通过。
