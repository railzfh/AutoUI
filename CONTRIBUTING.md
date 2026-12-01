# 参与 AutoUI

欢迎报告问题、提交文档和改进代码。新功能或跨模块设计先开 Issue 说明使用场景；大改动先讨论方案并更新对应需求、架构或 ADR。

1. Fork 仓库并从 `main` 创建一个分支。每个 PR 聚焦一个可验证目标。
2. 使用 Java 21。本地用 `./gradlew build`（Windows：`.\gradlew.bat build`）构建和测试；游戏内改动用 `runClient` 验证。
3. PR 写明行为前后差异、验证方式和已知限制。UI 改动附图，兼容性改动说明 Minecraft、加载器和相关模组版本。
4. 不提交构建输出、运行目录、真实存档、缓存或私人信息。安全问题通过[私密报告](./SECURITY.md)处理。

维护规则见[仓库维护与发布](./docs/GOVERNANCE.md)；参与讨论须遵守[协作行为准则](./CODE_OF_CONDUCT.md)。
