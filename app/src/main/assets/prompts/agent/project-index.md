<!-- 项目上下文分层索引：仅在工作区被识别为本仓库（settings.gradle.kts + com/aharou/feature）时注入 -->
# 项目上下文索引（Aharou）

Aharou 是 Kotlin + Compose + Hilt 应用。`core/` 与 `feature/` 相对 `app/src/main/java/com/aharou/`。按符号搜索，只读相关文件。未单列索引的条目查 `docs/FILE_INDEX.md`。

## 工程骨架

- `settings.gradle.kts` — 模块清单：`:app`、`:core-pure`、`:terminal-emulator`、`:terminal-view`、`:benchmark`
- `app/build.gradle.kts` — flavor（universal / armsolo / x86solo）、buildType、SDK 与签名配置 — `app/build.gradle.kts`
- `app/src/main/java/com/aharou/AIEditorApp.kt` — Application 初始化：日志、保活服务、MCP 管理器
- `app/src/main/java/com/aharou/MainActivity.kt` — 单 Activity 与 `NavHost` 路由
- `app/src/main/java/com/aharou/di/` — Hilt 装配：数据库、网络、工具注册、工作流

## core（跨 feature 基础设施）

- `core/config/` — 配置通道：字段注册、确认与审计
- `core/db/` — 文件式数据库迁移加载
- `core/memory/` — 长期记忆存储
- `core/net/` — 代理、DNS 回退、URL 安全策略
- `core/ui/` — 通用组件（输入框 / 开关 / 模态底栏 / 左滑删除），新增 UI 前先看有没有现成组件
- `core/theme/` — 设计 token：`Spacing`、`Radius`、`semanticColors`
- `core/util/` — 日志、限长读、安全写盘等工具
- `core/watch/` — 文件变更监听总线
- `core/soul/`、`core/identity/`、`core/privacy/`、`core/security/`、`core/datastore/` — 人格、身份、隐私过滤、密钥加密、本地存储

## feature（按业务模块）

- `feature/agent/` — agent 内核：提示词、工具注册与权限、MCP、provider 适配、会话、调度、子代理、工作流（内部仍分 data / domain / presentation）
- `feature/settings/` — 模型 provider 与全部设置页
- `feature/workspace/` — 工作区管理与 DocumentsProvider
- `feature/terminal/` — 终端会话：PRoot 本地容器与 sshj 远程
- `feature/editor/` — sora-editor 编辑器与 LSP
- `feature/git/` — Git 操作
- `feature/browser/` — 内置 WebView 与网页自动化
- `feature/sandbox/` — 容器文件浏览与预览
- `feature/voice/` — 语音识别、合成、通话、唤醒
- `feature/im/` — 微信 / 飞书 / QQ / Telegram 机器人接入
- `feature/remotedevice/` — 远程设备配对与控制
- `feature/auth/` — 供应商 OAuth 登录（PKCE / DeviceCode 认证流、凭据存储与日志脱敏）
- `feature/proxy/` — 内置 Mihomo 代理、VPN 分流、订阅解析、测速与网络体检
- `feature/backup/`、`feature/credentials/`、`feature/vault/` — 备份恢复、凭据注入、敏感信息脱敏
- `feature/connectors/`、`feature/plugin/`、`feature/extension/` — 外部连接器与插件扩展
- `feature/onboarding/`、`feature/account/`、`feature/widget/` — 首启引导、账号、桌面小组件
- `terminal-emulator/`、`terminal-view/` — Termux 终端组件（上游代码，改终端功能优先动 `feature/terminal/`）

## 资产与工具链

- `app/src/main/assets/prompts/` — AI 提示词：顶层 `NN-*.md` 常驻，`agent/` 按需注入 — `docs-site/docs/guide/custom-prompts.md`
- `app/src/main/assets/rules/` — 内置按需规则：首行摘要进清单，命中时自动注入或由 `loadRule` 取正文
- `app/src/main/assets/migrations/` — 文件式数据库迁移（编号连续，已发布即冻结）
- `skills/`、`evals/` — 官方技能定义与对应验收用例
- `scripts/` — 校验脚本：迁移对账、技能自检、架构门禁、任务清单
- `docs/` — 面向开发者与 AI 的文档：文件索引、调用链、签名与发版
- `docs-site/docs/` — 用户文档站唯一事实源（构建时同步进 APK） — `docs-site/docs/index.md`
- `.githooks/` — 提交信息与任务清单校验钩子 — `.githooks/`

需要运行时调用链（谁调用谁、消息怎么流转）时读 `docs/EXECUTION_TRACES.md`；构建、发版与环境约定以项目规则为准。
