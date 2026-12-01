# Minecraft MCP 回归测试

`tools/mcp_smoke.py` 使用 **Minecraft MCP** 技能附带的 Python 客户端连接 MCP Test。它验证真实客户端的绑定按键、中控启停、熔炼送料和满箱反压。断言读取服务端 NBT，并确认实时画布可打开；不以「按键已提交」判断 Minecraft 接受了操作。MCP Test 不进入 AutoUI 的 JAR。

1. 启动隔离的 AutoUI 1.21.1 开发客户端，游戏目录放在项目忽略的 `run/` 下；装 MCP Test 并创建拥有命令权限的单人测试存档。选择 **English (US)**（脚本按按钮文案定位），进入主世界并切换创造模式，关闭当前界面。
2. 仅在可覆盖的测试存档内，用 `/setblock 2 300 0 minecraft:barrel{CustomName:'{"text":"AutoUI MCP smoke fixture"}'}` 放置哨兵。在运行前前往该区域，让测试位置已加载。脚本会先读取并核对哨兵，再改动附近测试箱、熔炉和平台。
3. 运行 `python tools/mcp_smoke.py --config <测试游戏目录>/config/mcptest.json --helper <技能目录>/scripts/mcp-client.py`。可用 `--capture` 保存进入实时画布后的 PNG；指定的输出文件必须尚不存在。

程序不会修改客户端绑定、安装或升级模组，也不会读取公开服务器。每次运行会覆盖测试平台及端点库存；节点绑定保留在该测试存档，正常结束后运输保持暂停。如中途失败，脚本会尝试从中控暂停再释放模拟输入。

MCP Test 1.0.0 已通过本用例。脚本还验证了无哨兵时会在执行任何游戏修改前退出。当前桥没有通用 GUI 拖动，节点位置的保存由 Java 单元测试覆盖；若需要自动实测拖动，可在 MCP Test 源码中加入有界拖动操作。
