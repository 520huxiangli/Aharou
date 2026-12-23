<!-- 工程类型规约（Flutter）：结构确认、工具链约束与授权边界 -->
### Flutter 工程规约
- 先读 `pubspec.yaml` 与 `lib/` 结构，确认 SDK 版本、状态管理与依赖，再决定改哪里；只要求审查或分析时不擅自改代码、装依赖或构建。
- 常用校验：`flutter pub get`、`flutter analyze`、`flutter test`、`flutter build apk --debug`；**容器内可能没有 Flutter SDK**，缺工具链先说明缺什么、装在哪并确认，不静默换方案。
- 构建、测试与安装按项目规则和授权执行，核对真实退出码、报错与产物时间；跑不动或未授权就如实说明未验证。
