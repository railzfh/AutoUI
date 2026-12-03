# Wave 13 渲染实施计划

**目标：** 按 [ADR-024](../../DECISIONS.md#adr-024零-mixin-与物理像素抗锯齿) 在 1.21.1 / NeoForge 21.1.268 实现物理像素抗锯齿，沿用协议 v19 和存档／蓝图 v3。

1. **卡片执行者：** 在 `UiShaders` 和 `assets/autoui/shaders/core` 注册、加载、绘制 SDF；仅替换 `UiPainter` 的圆角、卡片、点、脉冲。用 JUnit 验证 shader JSON、GLSL、半径夹紧与不可用分支；保留 CPU 画法和原调用签名。
2. **曲线执行者：** 在 `SmoothRibbon` 生成连续实心带、约一个屏幕像素的两侧羽化、有限长接头和虚线端帽；以 `RibbonPainter` 接受 `GuiGraphics` 和既有 `List<Point>, double width, int color, boolean dashed`。用纯几何测试覆盖转角、重复点、缩放与虚线切分。负责人接入 `UiPainter.path`。
3. **字体与架构执行者：** 修改两份字体 JSON，补充字体倍率和 `ZeroMixinArchitectureTest`，检查入口、构建声明及生产资源；保持字形集合不变。
4. **集成：** 负责人复核后集成三个提交，执行完整离线构建和专用服 GameTest。第三层独立审查，QA-26 以同一 JAR 在 1280×720 / GUI 3 检查三屏、四主题、双语，保留截图和日志；退出客户端并核对端口及受保护文件。

基线检查发现 alpha.2 含一条用于容器锁的 AccessTransformer。为落实第三项守卫，另行迁移 `UniversalDeviceWorldProbe` 及锁箱 GameTest 到原版公开 API；保留无人值守和带钥匙访问的权限语义。
