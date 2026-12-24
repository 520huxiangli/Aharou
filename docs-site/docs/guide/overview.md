# 功能总览

本页作为使用手册的快速导览索引，整理了主界面核心工作流与设置页各功能入口对应的文档。

本索引按**功能主题**归组，与设置页里的实际分组不完全对应：例如「无障碍」在「权限与后台」，「配置审计」「记忆」「小染」在「Aharou 助手」，而「自定义提示词」没有独立设置入口，属于文件式配置。

设置首页只有六个入口：**AI 配置、Aharou 助手、通用设置、权限与后台、更多、帮助与关于**，点进去才是组里的各项。低频的容器与镜像、网络代理、日志、影子屏、子代理、连接与同步、环境变量、存储空间、Token 统计、备份和还原都在「更多」页里。

::: tip 版本说明
标了版本的条目（如「v1.11.0-dev 起」）表示该功能自该版本起引入。
:::

## 核心工作流与主界面

| 功能 | 说明 |
| --- | --- |
| 快速上手 | 首次启动、接供应商、发第一句话的最短路径 → [文档](/guide/quick-start) |
| 免费供应商 | 不花钱的模型来源与接入方式 → [文档](/guide/free-providers) |
| 聊天交互与工作区 | 标题栏、侧边栏、工具栏、消息队列、长文本粘贴折叠、工作区切换 → [文档](/guide/chat) |
| 音乐播放与歌词弹幕 | 让 AI 放歌后聊天里出现播放器条，点开是全屏歌词页与歌词弹幕 → [文档](/guide/music) |
| 运行模式（三种模式） | Build / Plan / Auto 的权限控制与场景 → [文档](/guide/modes) |
| 检查点与撤销 | AI 修改前自动快照，支持一键安全回滚 → [文档](/guide/checkpoint) |
| 终端交互 | 多标签会话、辅助按键栏、配色与字体设置 → [文档](/guide/terminal) |
| 语音通话、朗读与唤醒 | 免手语音通话与小染气泡字幕、AI 回复朗读与自动朗读、喊「小染小染」直接唤醒（含打开应用与地图导航）、长按唤起的屏幕助手浮层 → [文档](/guide/voice) |
| 内置浏览器 | WebView 浏览器，支持 AI 自动化操作网页（导航、点击、填表、截图等）→ [文档](/guide/browser) |
| 文件浏览与代码编辑 | 缩进树形目录、语法高亮、内置代码编辑器（v1.11.0-dev 起），以及工作区文件在手机上的位置与访问 → [文档](/guide/files) |
| Git 版本管理 | 可视化状态管理、分支切换、提交历史、回退与删除（v1.11.0-dev 起）→ [文档](/guide/git) |
| 平板与大屏适配 | 响应式分栏、常驻侧边栏、并排双栏工作台（v1.11.0-dev 起）→ [文档](/guide/tablet) |
| 桌面小组件 | 快捷入口（新建对话 / 打开聊天 / 语音通话）与最近会话列表，放到手机桌面 → [文档](/guide/widget) |

## 设置项与扩展能力速查

### 通用设置

| 入口 | 说明 |
| --- | --- |
| 偏好设置 | 全局偏好：无效模型清理、启动时会话、回车发送、首字与间隔超时、重试次数、自动压缩阈值、sendFile 单文件上限 → [文档](/guide/general) |
| 外观主题、语言 | 主题明暗、预设配色、莫奈取色、背景图（已并入外观主题面板）与多语言 → [文档](/guide/appearance) |
| 终端设置 | 终端配色、字体大小与光标样式 → [文档](/guide/terminal) |
| 无障碍 | 无障碍服务（读屏、点击、截图）→ [文档](/guide/accessibility) |
| 配置审计 | AI 经配置通道修改自身设置的记录，支持一键改回旧值 → [文档](/guide/config-audit) |

### AI 配置与扩展

| 入口 | 说明 |
| --- | --- |
| AI 供应商 | 接入模型服务、管理模型列表、多 Key（v1.11.0-dev 起）、思考强度 → [文档](/guide/providers) |
| 默认与专用模型 | 新会话默认模型，以及识图、压缩、标题总结、生图的专用模型 → [文档](/guide/default-models) |
| 扩展 | 插件 / 技能 / MCP / 知识库 / 连接器的统一入口，按类型筛选与搜索 → [文档](/guide/extensions) |
| 插件 | 安装扩展包，为 AI 加工具、技能、子代理、页面与浮层 → [文档](/guide/plugins) |
| MCP 服务器 | 接入外部工具，全局与项目两级配置 → [文档](/guide/mcp) |
| 连接器 | 内置的远程 MCP 服务目录，一键接入并按需授权（OAuth / 密钥）→ [文档](/guide/connectors) |
| 凭据库 | 集中存放 API Key / 令牌，加密保存、不回显明文，供连接器等引用 → [文档](/guide/vault) |
| 技能 | 按需加载的专项能力扩展包 → [文档](/guide/skills) |
| 子代理 | 派生独立会话并行执行任务，可在设置内新建、编辑与启停，支持自定义模型与工具集（v1.11.0-dev 起）→ [文档](/guide/subagent) |
| 自动化任务 | 按时间或事件（收到通知 / 电量变化 / 网络变化 / 开机）在指定会话里自动跑一条指令，可限次、可设条件、错过不补跑 → [文档](/guide/scheduled-tasks) |
| 设备能力 | 让 AI 用上手机本体：闹钟、日历、联系人、剪贴板、定位、天气、媒体、通知、相册、设备信息；短信 / 通话记录 / 应用使用统计走同页的「个人数据查询」，只读、可收回 → [文档](/guide/device) |
| 自定义提示词 | 覆盖与定制 AI 系统的提示词片段 → [文档](/guide/custom-prompts) |
| 记忆与项目规则 | 跨会话长期记忆，以及 AGENTS.md / CLAUDE.md / rules.md 项目规则 → [文档](/guide/memory) |
| 共享知识库 | 从一个公开 Markdown 仓库同步资料到本地，AI 用 `knowledge_search` 检索 → [文档](/guide/knowledge-base) |
| Telegram 机器人 | 在 Telegram 里给机器人发消息，本机跑 AI 并流式回复，需先配对 → [文档](/guide/telegram-bot) |
| 微信 / 飞书 / QQ / 钉钉 / 企业微信接入 | 同样的能力接到微信（iLink）、飞书、QQ、钉钉与企业微信，都是长连接、不用公网 → [文档](/guide/im-bots) |
| 跨设备协作 | 本机作为可被调用的执行端（局域网或跨网络直连），另一台 Aharou 配对后可请求读/写文件、执行命令、截图、给本机当前会话传话（配对一次即双向互通）；也可反向「接受协助」去连别人的设备 → [文档](/guide/cross-device) |
| 依赖版本检查 | 让 AI 检查 Gradle 依赖是否有新版本，并给出「改哪一行、从什么改成什么」的建议 → [文档](/guide/dependency-check) |
| 人格（Soul） | 助手的名字、图标、风格与人格正文，注入系统提示词 → [文档](/guide/soul) |

### 运行环境

| 入口 | 说明 |
| --- | --- |
| 容器与镜像 | 本地 Linux 容器、环境体检与一键补装、自定义镜像、挂载手机目录、远程 SSH 后端 → [文档](/guide/container) |
| 远程 SSH 模式 | 把终端与 AI 命令放到另一台服务器上跑 → [文档](/guide/remote-ssh) |
| 网络代理 | 全局代理与供应商级代理（v1.11.0-dev 起）→ [文档](/guide/proxy) |
| 连接与同步 | SFTP / FTP 通道、工作区同步、内置 FTP 服务端 → [文档](/guide/sync) |
| 宿主执行后端 | 执行系统命令、读写 /sdcard：有 root 走 root（uid 0），否则走 Shizuku（adb shell，uid 2000） → [文档](/guide/shizuku) |
| 影子屏 | 不显示在屏幕上的虚拟显示屏，Agent 可在其中启动 App、截图、点按 → [文档](/guide/shadow-screen) |
| 环境变量 | 注入容器内所有进程的全局环境变量（值加密存储）→ [文档](/guide/env-vars) |

### 权限与后台

| 入口 | 说明 |
| --- | --- |
| 工具授权 | AI 调用工具的授权规则 → [文档](/guide/permissions) |
| 软件权限 | 安装未知应用、存储、电池优化、自启动、root、Shizuku 等系统权限 → [文档](/guide/app-permissions) |
| 后台运行 | 后台保活、屏幕常亮、AI 完成通知 → [文档](/guide/background-run) |

### 数据与诊断

| 入口 | 说明 |
| --- | --- |
| Token 统计 | 用量、费用估算、调用明细 → [文档](/guide/token-stats) |
| 存储空间 | 按类别看聊天、容器、工作区等占用，并清理临时数据 → [文档](/guide/storage) |
| 备份与还原 | 加密导出导入配置与工作区 → [文档](/guide/backup) |
| 日志 | 查看运行日志、崩溃报告、性能分析（CPU / 内存 / 流量）→ [文档](/guide/logs) |
| 常见错误提示 | 重试气泡分类含义、常见 HTTP 错误码与排查 → [文档](/guide/error-codes) |

### 帮助与关于

| 入口 | 说明 |
| --- | --- |
| 关于 | 版本信息与检查更新 → [文档](/guide/about) |

## 进阶教程

| 主题 | 说明 |
| --- | --- |
| 在容器中编译 Android 应用 | 搭 JDK 与 Android SDK，从源码出 APK → [文档](/advanced/build-android-app) |
| 在容器中编译 Flutter 应用 | 装 JDK、Android SDK 与 Flutter SDK，构建 Flutter debug APK → [文档](/advanced/build-flutter-app) |
| 安装 Playwright 浏览器自动化 | 容器内装 Chromium 并接入 Playwright MCP，让 AI 操作网页 → [文档](/advanced/playwright-mcp) |
| 用 adb 无线调试其他设备 | 在容器里用 adb 连接另一台手机或本机，安装应用、抓日志、截屏 → [文档](/advanced/adb-wireless-debug) |
| 自定义面板 | 用脚本在输入框上方画余额或用量卡片 → [文档](/advanced/dashboard-cards) |
| 插件宿主方法总览 | 179 个宿主方法按域列全，标注页面/进程/浮层可用来源 → [文档](/advanced/plugin/api-reference) |
| 插件入口与页面导航 | 槽位入口、Compose 面板、返回键与关闭的位置规则 → [文档](/advanced/plugin/ui-navigation) |
| 工具授权与代审核 | 插件工具的授权链、代执行审批轮询与代审核 hook → [文档](/advanced/plugin/tool-permissions) |
| 设备能力与系统工具 | 点屏、截图、通知、蓝牙/BLE 的前置权限与报错 → [文档](/advanced/plugin/device-tools) |
| 兼容 Operit 插件 | `api_version` 的含义、兼容分级与迁移写法 → [文档](/advanced/plugin/compat-v1) |
