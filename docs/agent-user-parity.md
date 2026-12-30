# Agent 与用户同权能力台账

这张表把“用户在界面上能做的事”和“agent 有没有对应工具”逐条对齐，用来暴露缺口，不用来论证应该少给 agent 工具。**每次新增用户可见功能（设置页新分区、编辑器新操作）或增删工具时都要回来核一遍**，等新增工具后再把对应行的“无”划掉。

## 0. 工具集合与事实来源

- 内置工具的唯一注册点是 `app/src/main/java/com/aharou/di/AgentModule.kt:472-517`，共 **43 个**：`readFile` `sendFile` `sendToChat` `send_im_message` `viewImage` `writeFile` `editFile` `generateImage` `Bash` `Shizuku` `terminal` `list` `search` `loadSkill` `loadRule` `knowledge_search` `askUserQuestion` `manageMcp` `tool_search` `websearch` `webfetch` `planMode` `todo` `memory` `task` `messageParent` `browser` `napcat` `maibot` `config` `vscreen` `a11y` `open_app` `check_dependencies` `sessions` `device` `phone_call` `personal_context` `diagnostics` `git_blame` `mcp_app` `app_knowledge` `music`。
- MCP 工具在连接时动态注册（`feature/agent/domain/mcp/McpManager.kt:266`，卸载见 `:272` / `:354`）。
- 工具注册不等于首轮可见。`ToolRegistry.requestTools` 选择常驻工具和已展开的按需工具。除了 MCP，`napcat`、`maibot`、`personal_context`、`phone_call`、`generateImage`、`mcp_app` 也需通过 `tool_search` 按需展开。
- `config`（`di/AgentModule.kt:501`，实现 `feature/agent/domain/tool/config/ConfigTool.kt`）是一层**通用配置接口**：agent 能改什么，取决于 `ConfigRegistry` 里注册了哪些字段，注册入口集中在 `AIEditorApp.kt:334-360`（26 个 `Config*Fields`）。下文写“config `path`”即指这条路径。
- `config get providers.<id>.credential_status` 返回本机静态认证方式、填写状态与正权重候选数，不执行网络验证，也不授予远端服务使用权。读取 `api_key`、`api_keys`、`proxy_password` 可从 `configured` 判断是否填写，原 `value` 仍为掩码。授权读取明文及审计机制不变。
- 关于页的 `app.auto_check_update`、`app.auto_download_update`、`app.auto_install_update`、`app.update_channel` 由 `ConfigAppFields` 和界面共同写入 `UpdateCheckSettingsRepository`。`AppUpdateController` 监听同一份状态，下载不依赖弹窗，自动安装等待主会话、斜杠命令、子代理与后台终端空闲。
- 「设置 → 帮助与关于 → 关于」可重新运行新手引导，调用 `OnboardingCoordinator.resetAndStart()`。这是引导动作，不是持久偏好；没有独立的 agent 重播命令。
- 权限档只影响“执行时要不要弹确认”（`ToolPermissionPolicyEngine`），**不影响工具有没有**；本表只统计有没有。
- 同任务明确续接时，未完待办下无新结果的相同只读查询复用现有停滞提示，不跨轮累计熔断。`turn_end` 提醒只依据本轮输入后的工具结果，未解除才续行一次。
- `todo` 全部完成后自动清空当前会话清单；`search` 的 `symbols` 可配 `context_lines` 合查多处上下文。重复搜索仅在请求投影中引用相同结果，工具卡保留原始输出。
- 子代理：`task(action="read")` 返回 `termination`、`accepted`、`terminationReason`（有原因时）和 `changedFiles`。列表仅表示运行状态；运行中、失败、停止、中断和缺少最终结论都不是交付证明。文件列表依据本轮成功的文件写入工具记录，不覆盖所有命令产生的变更。
- 按需规则：内置 20 份，`TaskRuleMatcher` 支持全部 20 类，包括 Android 构建排障、设备操作、定时任务、扩展、工作区信箱及记忆仓库。沿用同名覆盖和区块开关；新建规则只按需读取。命中不扩大工具权限，`loadRule` 可用时才手动补取。

## 1. 自动化任务

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 查看任务列表（名称/启停/周期/下次运行/上次结果） | `feature/settings/presentation/component/ScheduledTasksSection.kt:79`、行渲染 `:132`、`:297` | 有 | `config` `action=get path=scheduledTasks`（`AgentModule.kt:475`；集合 `feature/agent/data/ConfigScheduledTaskFields.kt:75`） | 无独立任务工具，只有 config 集合；要先 `get scheduledTasks` 拿 id 再逐条 `get`，没有“一屏看全表”的动作 |
| 新建任务 | `ScheduledTasksSection.kt:147`（新建入口）、`:161`（`viewModel.save`）、编辑器 `:464` | 有 | `config` `action=add path=scheduledTasks`（`ConfigScheduledTaskFields.kt:341`） | add 只收 `name/prompt/schedule_type/...` 白名单字段，其余沿用实体默认值；漏传 `once_at_millis` 时 once 类型会被拒（`:365`） |
| 编辑任务（指令/周期/每天时刻/单次时刻/运行方式/触发方式/触发条件/目标会话/工作区/运行上限/防抖） | `ScheduledTasksSection.kt:133`（点行进编辑器） | 有 | `config` `action=set path=scheduledTasks.<id>.<字段>`（字段清单 `ConfigScheduledTaskFields.kt:88-338`） | 字段级写入会顺带重排调度（`:104`），无缺口 |
| 暂停 / 启用 | `ScheduledTasksSection.kt:132` | 有 | `config` `action=set path=scheduledTasks.<id>.enabled`（`ConfigScheduledTaskFields.kt:230` 区段） | 无 |
| 删除任务 | `ScheduledTasksSection.kt:197`（确认框）、滑删 `:238` | 有 | `config` `action=remove path=scheduledTasks id=<id>`（`ConfigScheduledTaskFields.kt:421`） | 无 |
| 看上次运行结果 / 已运行次数 / 下次运行 | `ScheduledTasksSection.kt:297`（`outcomeLabel(task.lastOutcome)`） | 有 | `config` `action=get` 只读字段 `run_count` / `next_run_at` / `last_run_at` / `last_outcome`（`ConfigScheduledTaskFields.kt:322-338`） | 无 |
| 手动跑一次 | 未找到（UI 无入口；`ScheduledTasksViewModel.kt:24-98` 只有 `save/delete/setEnabled`） | 无 | 未找到（config 通道也没有 run 动作，`ConfigTool.kt:113-150`） | 双方都没有：这条不是 agent 缺口，是功能缺口 |

## 2. 记忆

会话的长期记忆模式由 `config` 字段 `chat.memory.<sessionId>.mode` 控制，仅当前会话在所属工作区内可读写，变更需用户确认。`ConfigSessionMemoryFields.kt` 读写本会话设置，`SessionMemoryPolicy.kt` 另行合并上级限制。正常 `NORMAL` 可读写；只读 `READ_ONLY` 读两个范围；独立 `INDEPENDENT` 不读写；仅全局 `GLOBAL_ONLY`、仅项目 `PROJECT_ONLY` 都是限定范围的只读模式。

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 查看和筛选记忆 | `MemorySection.kt`、`MemorySettingsController.kt` | 部分 | `memory` 的 `list`、`search`、`read` | 界面在全局或项目内搜索名称、摘要、关键词和正文，可叠加全部、待确认或冲突筛选；工具列出命中字段和减词重试的实际查询，不额外展示正文；没有同名筛选开关 |
| 读取正文 | `MemorySection.kt:348`（点行进 `MemoryEditorPane` `:575`） | 有 | `memory` `action=read`（`MemoryTool.kt:438`） | 无；read 会回 `version` 供乐观锁 |
| 保存（新建/覆盖） | `MemorySection.kt:624`、`:632` | 有 | `memory` `action=save`（`MemoryTool.kt:497`） | 无；覆盖必须带 `version` |
| 局部编辑 | `MemorySection.kt:575`（同一编辑器改正文） | 有 | `memory` `action=edit`（`MemoryTool.kt:606`） | 无 |
| 删除 | `MemorySection.kt:156`、`:160` | 有 | `memory` `action=delete`（`MemoryTool.kt:648`） | 无 |
| 合并压缩（compact） | `MemorySection.kt:282` → `SettingsViewModel.kt:304` | 有 | `memory` `action=compact`（`MemoryTool.kt` 经 `MemoryCompactor`） | 无；可按 `scope` 整理全局/项目或全部记忆 |
| 蒸馏（distill） | `MemorySection.kt:311` → `SettingsViewModel.kt:320` | 有 | `memory` `action=distill`（`MemoryTool.kt` 经 `MemoryDistiller`） | 无；强制立即执行一次流水蒸馏 |
| 自动整理开关 | `MemorySection.kt:294` | 有 | `config` `memory.auto_organize`（`feature/agent/data/ConfigMemorySyncFields.kt:42`） | 无 |
| 立即同步 | `component/MemorySyncSection.kt:97`（`syncNow`） | 有 | `memory` `action=sync`（`MemoryTool.kt:250`） | 无；有 60 秒限频 |
| 同步配置（仓库地址/令牌/分支/间隔/自动同步） | `MemorySyncSection.kt:81`、`:89`、`:108`、`:118` | 有 | `config` `memory.sync.repo_url` / `.token` / `.branch` / `.auto` / `.interval_minutes`（`ConfigMemorySyncFields.kt:59` 起） | 无；token 是 SENSITIVE，需确认 |
| 看上次同步结果 / 时间 | `MemorySyncSection.kt:53` | 有 | `config` 只读 `memory.sync.last_result` / `.last_sync_at`（`ConfigMemorySyncFields.kt:128`、`:143`） | 无 |
| 回滚到归档 | `MemorySection.kt:392`（`restoreMemoryArchive` → `SettingsViewModel.kt:302`，可选具体归档） | 部分 | `memory` `action=undo`（`MemoryTool.kt:420`） | 只能回滚“最近一次归档”，不能像 UI 那样在归档列表里挑某一份 |
| 记忆总开关 | `MemorySection.kt:264` | 有 | `config` `memory.enabled`（`core/config/ConfigBuiltins.kt:167`） | 无 |
| 召回预览 | 无独立界面 | 有 | `memory` `action=recall_test`（`MemoryTool.kt`） | 按会话允许读取的范围只读预览候选，不能回放某次请求实际发送的清单 |
| 使用统计/冷记忆清单 | 未找到独立界面（只在 `memory` 工具的 `stats` 里） | 有 | `memory` `action=stats` | 反向：agent 有、用户没有 |

## 3. 工作区 / 文件

本地容器额外挂载：侧栏「文件」和 Agent 的 `list`、`readFile` 通过 `LocalFileAccess` 使用工作区镜像的挂载映射。挂载目标即使在镜像中没有占位目录，也能从父目录展开；嵌套挂载按最深路径匹配。侧栏删除、改名或覆盖挂载入口不等于操作宿主源目录，解除绑定请在容器设置中进行。已启动的终端需新开标签才能使用新绑定。

`diagnostics` 与编辑器共享轻量语法检查，支持 Python、Lua、Shell、JavaScript、JSON。类型不支持返回 `supported=false`，支持类型但文件超过 512 KiB 返回 `skipped=true`。不是语言服务器的完整语义检查。

侧栏文件搜索按原文匹配，切换工作区会用原关键词重新查找，旧结果不能再打开。对应 `FileSearchViewModel.kt:46`、`ChatDrawer.kt:388` 和 `WorkspaceSearchEngine.kt:148`。Agent 的 `search` 工具仍使用 ripgrep 参数，按原文查找可传 `-F`。

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 切换工作区 | `feature/workspace/presentation/component/WorkspacePicker.kt:70`（顶栏图标）、`:128`（`selectWorkspace`） | 无 | 未找到（config 无“当前工作区”字段，`AIEditorApp.kt:409-434` 全部注册项里没有） | **缺口**：会话绑死自己的 `projectRoot`（`feature/agent/domain/tool/file/FileTools.kt:98` 注释明示“本会话的文件操作只落在自己的工作区”） |
| 新建工作区 | `WorkspacePicker.kt:179` | 无 | 未找到 | **缺口** |
| 重命名工作区 | `WorkspacePicker.kt:186` | 无 | 未找到 | **缺口** |
| 删除工作区 | `WorkspacePicker.kt:184` | 无 | 未找到 | **缺口** |
| 添加外部目录作为工作区 | `WorkspacePicker.kt` 系统目录选择器 | 授权后可访问 | `list`、`readFile`、`writeFile`、`editFile` 等经 `DelegatingFileAccess` 访问授权目录 | 选择目录与持久授权需用户操作；仅有 SAF 授权时不等于容器命令可直读该目录 |
| 新建文件 / 文件夹 | `feature/agent/presentation/component/ChatDrawer.kt:1004`、`:1009` → `FileBrowseController.kt:294`、`:307` | 有 | `writeFile`（`AgentModule.kt:453`）、`Bash`（`:456`） | 无；`writeFile` 的 `overwrite=false` 对应“新建”语义 |
| 重命名文件 | `ChatDrawer.kt:1014`、`:1050` → `FileBrowseController.kt:320` → `MainActivity.kt:807-811` | 部分 | 无专用 rename；只能 `Bash` `mv`（`ExecuteCommandTool`） | 无原子重命名工具，文件名校验/冲突处理要自己写命令 |
| 删除文件 | `ChatDrawer.kt:1018`、`:1075` → `FileBrowseController.kt:332`；沙盒浏览器 `feature/sandbox/FileBrowserScreen.kt:363` | 部分 | 无专用 delete；只能 `Bash` `rm` | 同上；且 `rm` 走 shell，绕开了 UI 的删除确认 |
| 复制 / 剪切 / 粘贴 | `ChatDrawer.kt:1024`、`:1028`、`:1035`（粘贴覆盖 `:404`）→ `FileBrowseController.kt:345`、`:350`、`:365` | 部分 | 无专用工具；`Bash` `cp`/`mv` | 同上 |
| 打开 / 预览文件 | `ChatDrawer.kt:938`（`onOpenFile`）→ `MainActivity.kt:795`；沙盒 `FileBrowserScreen.kt:195` → `FilePreviewScreen.kt:99` | 有 | `readFile`（`AgentModule.kt:449`）、`viewImage`（`:452`） | 无；图片走 `viewImage`，文本走 `readFile` |

## 4. 模型与供应商配置

网络代理入口为「更多 → 网络代理」的 `ProxyDashboard`。`ConfigNetworkFields` 接入 `ConfigProxyFields`，沿用 `config` 工具：

- `network.vpn_profiles` 通过 add 导入本地当前工作区的 YAML 附件或 HTTPS 订阅，通过 remove 按 ID 移除。订阅项提供 `refresh` 和 `interval_hours`。界面可使用系统文件选择器，工具仅接收当前工作区的附件，不读取任意设备文件，不返回原配置或订阅地址。
- `network.vpn_active_id`、`network.vpn_scope`（app/device）、`network.vpn_mode`（rule/global/direct）、`network.vpn_node_sort`（latency/speed/stability/quality）、`network.vpn_select`、`network.vpn_select_best`、`network.vpn_test_delay`、`network.vpn_test_all`、`network.vpn_health_check` 对应切换配置、范围、分流、节点排序、手动/最佳节点选择、单节点/批量测速和网络体检。
- `network.vpn_enabled` 请求连接或断开，`network.vpn_status` 读取实际状态、当前规则兜底、失败节点、体检结果和断网恢复标志。系统要求 VPN 授权时必须由用户在界面授权；切换范围后应重新核实运行状态。旧 `network.proxy_*` 仍为手动代理。

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 新增供应商 | `component/SettingsScreen.kt:745-752`（顶栏 +） | 有 | `config` `action=add path=providers`（`domain/tool/config/ConfigTool.kt:349`；集合 `feature/settings/data/ConfigProviderFields.kt:86`、`:446`） | 无；api_key 类字段是 SENSITIVE，需弹确认 |
| 编辑供应商（baseUrl/key/多 key/模型/面板脚本/代理/自定义头/缓存开关） | `component/ProvidersAndLogSection.kt:113` → `ProviderEditorScreen.kt:169`（`:398` 保存） | 有 | `config` `action=set path=providers.<id>.<字段>`（字段表 `ConfigProviderFields.kt:85-100` 描述行） | 无 |
| 删除供应商 | `ProvidersAndLogSection.kt:114` | 有 | `config` `action=remove path=providers id=<id>`（`ConfigProviderFields.kt:470`） | 无 |
| 选当前会话的模型 | `component/ChatModelSheet.kt:56`（`ModelIconButton`）、`:89`（`onSelect`）→ `ChatInputBar.kt:584` → `AIChatPanel.kt:1505` | 有 | `sessions` `action=set_model`（`SessionTool.kt`） | 无；限定当前工作区校验并更新会话绑定供应商与模型 |
| 设全局角色模型（默认/标题/压缩/视觉/生图） | `component/DefaultModelsSection.kt:93`、挂载 `SettingsScreen.kt:1024` | 有 | `config` `model.roles.default` / `.default_effort` / `.title` / `.compaction` / `.vision` / `.image_gen`（`feature/settings/data/ConfigModelRoleFields.kt:41`、`:51`、`:82`、`:92`、`:102`、`:112`） | 无 |
| 改采样温度 | 未找到（用户界面也没有） | 无 | 未找到 | 双方都没有：温度由固定表决定（`feature/agent/domain/provider/AIProvider.kt:251` `fixedTemperature`），不是可配置项 |
| 改思考强度（reasoning effort） | `ChatModelSheet.kt:107`（`ReasoningEffortSelector`）→ `AIChatPanel.kt:1511` | 有 | `sessions` `action=set_reasoning_effort`（`SessionTool.kt`） | 无；校验枚举并写入当前或指定会话 |
| 测试模型/供应商连通性 | `component/ProviderModelComponents.kt`、`DefaultModelsSection.kt` | 有 | `config action=test_model provider_id=<id> model=<model>`，与设置页共用 `ModelApiService.testModel(provider, model)` | 按配置使用账号或 API Key，真实请求可能计费；不返回凭据。只测 HTTP，不验证 WebSocket |
| 账号授权与 Responses 传输 | `ProviderPages.kt`、`ProviderEditorScreen.kt` | 部分 | `config` 可读写 `use_response_api`、`use_response_websocket`，首次握手不兼容时自动转 HTTP Responses | 账号授权与退出由用户在设置页完成；协议回退不改开关，不重放已发送的任务 |

## 5. 技能

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 从本机导入/安装技能 | `SettingsScreen.kt:830-838`（`showSkillAddSheet`），导入解析在 `feature/agent/domain/skill/SkillImport.kt` | 部分 | 无安装工具；按 `feature/agent/data/ConfigSkillFields.kt:22-24` 的注释，“新建/删除技能该走文件工具”——用 `writeFile` 在 `~/.aharou/skills/<名>/SKILL.md` 建目录（全局技能根见 `SkillRepository.kt:14`） | 没有“解析 zip/md 并校验 frontmatter”的能力，agent 只能手写文件，格式错了不会报 |
| 从技能市场搜索/安装 | `SettingsScreen.kt` → `SkillSettingsController.installFromMarket`，按目标环境、作用域及来源核对安装状态，单项更新失败尝试恢复旧包 | 无 | 未找到（只能 `webfetch` 市场页面） | **缺口** |
| 启用/停用 | `component/SkillDetailSection.kt` → `SkillConfigRepository.setDisabled`，下一轮重新计算可用技能清单 | 有 | `config` `action=set path=skill.skills.<名>.disabled`（`ConfigSkillFields.kt:54`） | 写入只改全局禁用名单，项目级名单不动（`ConfigSkillFields.kt:66`） |
| 读取技能正文 | `SkillDetailSection.kt:39`、`:121`（详情页正文） | 有 | `loadSkill`（`AgentModule.kt:461`；`domain/tool/skill/LoadSkillTool.kt:30`） | 无 |
| 编辑技能正文 | `SettingsScreen.kt:845`（编辑入口 → `SkillEditor`） | 有 | `writeFile` / `editFile`（`AgentModule.kt:453`、`:454`） | 无专用技能编辑器，但文件工具等价 |
| 删除技能 | `component/SkillsSection.kt:158`（批量删除确认） | 部分 | 无专用工具；`Bash` `rm -r` | 无目录合法性校验，容易误删（`SkillRepository.kt:247` 有“仅当目录含 SKILL.md 才删”的保护，agent 侧没有） |
| 导出技能 | `SkillDetailSection.kt:121`（`onExport`） | 无 | 未找到 | **缺口** |

## 6. MCP

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 添加 server（stdio / http） | `SettingsScreen.kt:767-775`（顶栏 + → `McpDialogRequest`） | 有 | `manageMcp` `action=add_stdio` / `add_http`（`AgentModule.kt:465`；`domain/tool/mcp/ManageMcpTool.kt:54`）；也可 `config` `action=add path=mcp.servers`（`feature/agent/data/ConfigMcpFields.kt:57`、`:202`） | 新配置下次会话生效（`ManageMcpTool.kt:117` 自述） |
| 移除 server | `component/McpSettingsSection.kt:246` | 有 | `manageMcp` `action=remove`、`config` `remove mcp.servers`（`ConfigMcpFields.kt:254`） | 无 |
| 列出 server | `McpSettingsSection.kt:245`（列表行） | 有 | `manageMcp` `action=list`、`config get mcp.servers` | 无 |
| 编辑 server 参数 | `McpSettingsSection.kt:245`（`onEdit`） | 有 | `config` `action=set path=mcp.servers.<id>.<段>`（`ConfigMcpFields.kt:67-98`） | 无 |
| 启用/停用 server | `SettingsScreen.kt:1077`（`setMcpServerEnabled`） | 有 | `config` `mcp.servers.<id>.enabled`（`ConfigMcpFields.kt:174`） | 无 |
| 重连接 / 刷新连接 | `SettingsScreen.kt:755`（`viewModel.reloadMcp()`） | 有 | `manageMcp` `action=reconnect`（`ManageMcpTool.kt`） | 无；支持按 `server_name` 重连单个或重载当前工作区全部 MCP |

## 7. 规则文件

- 工具授权的整工具禁止可从当前项目和全局两组管理，配置集合分别为 `permission.project_rules`、`permission.rules`。仅显式关闭的可选内置工具从模型请求和按需搜索中移除；插件及 MCP 沿用各自入口。
- SSH 会话的项目主规则和 `rules.d` 片段来自绑定服务器的工作区；全局规则仍由手机提供。项目文件用当前会话的文件工具读取。

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 编辑全局规则 | `component/RulesSection.kt:56`（列表）、`:71`（保存）、`:187-193`（停笔自动保存） | 有 | `config` `rules.global`（`feature/agent/data/ConfigRuleFields.kt:33`，写回生效那份 AGENTS.md/CLAUDE.md）；或用 `writeFile` 直写 `~/.aharou/AGENTS.md` | 无 |
| 编辑项目规则 | `RulesSection.kt:56`、作用域切换 `:96` | 有 | `config` `rules.project`（`ConfigRuleFields.kt:47`）+ `writeFile` 写 `<工作区>/AGENTS.md` | 无工作区时写入会报错（`ConfigRuleFields.kt:53`） |
| 新建 / 编辑 `rules.d` 片段 | `RulesSection.kt:106`、`:152`（新建）、`:187`（编辑自动存） | 部分 | 无专用工具；`config rules.fragments` 是只读清单（`ConfigRuleFields.kt:57`），写入靠 `writeFile` 到 `~/.aharou/rules.d/` 或 `<工作区>/rules.d/` | 片段命名规则见 `RuleFiles.fragmentPattern`。后台整理落盘前核对快照，并跨主规则和片段比对操作示例及编号步骤。过期或丢失这些内容的整理稿不覆盖已保存的编辑 |
| 删除规则片段 / 清空主规则 | `RulesSection.kt:221`（删）、`:304`（确认） | 部分 | 主规则清空可用 `config set rules.global ""`；片段删除只能 `Bash rm` | 无专用删除动作 |
| 读取生效规则正文 | `RulesSection.kt:56`（列表展示摘要与路径） | 有 | `loadRule`（`AgentModule.kt:462`；`domain/tool/rule/LoadRuleTool.kt:29`） | 无 |

## 8. 远程设备（跨设备协作）

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 开/关本机 MCP 服务 | `feature/remotedevice/presentation/RemoteDeviceSection.kt:105` | 有 | `config` `remote.device.enabled`（`feature/remotedevice/data/ConfigRemoteDeviceFields.kt:36`） | 无 |
| 查看配对码 | `RemoteDeviceSection.kt:119`（配对码面板 `:188`） | 有 | `config` `action=get path=remote.device.pair_code`（只读，`ConfigRemoteDeviceFields.kt:153`） | 只读；要换码得等对端配对成功后自动轮换 |
| 接受协助（主动连到别人） | `RemoteDeviceSection.kt:131`、`:139`（`acceptAssistance`） | 无 | 未找到（config 只有只读 state/pair_code） | **缺口**：agent 不能代用户发起一次协助连接 |
| 改端口 | 有意不做界面：设置页没有端口输入，需要时由 agent 走 `config` | 有 | `config` `remote.device.port`（`ConfigRemoteDeviceFields.kt:53`） | 只有端口撞车才需要改，不做入口（2026-11-03 定） |
| 查看已配对设备 | `RemoteDeviceSection.kt:135`（`devices.forEachIndexed` 列表） | 有 | `config` `action=get path=remote.devices.<设备id>`（`ConfigRemoteDeviceFields.kt:211`） | 有 |
| 撤销某台设备授权 | `RemoteDeviceSection.kt:144`（`viewModel.revoke`） | 有 | `config` `action=remove path=remote.devices id=<设备id>`（`ConfigRemoteDeviceFields.kt:246`） | 有 |

## 9. IM 接入

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 启用/停用渠道（Telegram/微信/飞书/QQ/钉钉/企业微信） | 挂载 `SettingsScreen.kt:1261-1262` → `ImBotChannelSection.kt:16`（以 `TelegramBotSection.kt:86` 为例） | 有 | `config` `im.telegram.enabled` / `im.weixin.enabled` / `im.feishu.enabled` / `im.qq.enabled` / `im.dingtalk.enabled` / `im.wecom.enabled`（`feature/im/data/ConfigImFields.kt:72-362`） | 无 |
| 填 token / app_id / app_secret / client_id / bot_id / secret / base_url / 代理 | 各渠道 `*BotSection.kt`（如 `TelegramBotSection.kt:121-140`、`DingTalkBotSection.kt:77-125`、`WeComBotSection.kt:77-118`） | 有 | `config` `im.<渠道>.*`（`ConfigImFields.kt:82-361`） | 密钥类字段（`bot_token` / `app_secret` / `client_secret` / `secret`）是 SENSITIVE，写入需弹确认 |
| 看连接状态 | 各平台机器人设置页状态行 | 有 | `config get im.<渠道>.state` / `.error`，`ConfigImFields` 读取六个桥接实例的运行状态 | 只读，错误脱敏，不返回身份或凭据 |
| 向当前 IM 会话发文件/图片 | 用户在 IM 客户端聊天（无 App 内入口） | 有 | `sendToChat`（`SendImFileTool.kt`） | 按调用会话映射到来源聊天，不回退到最近活跃聊天；当前覆盖 Telegram / 微信 / 飞书 / 官方 QQ / 个人 QQ（微信不支持发送媒体，见能力声明） |
| 主动往已配置的 IM 会话发消息（可选带文件） | 无 App 内入口（用于定时任务结果、后台任务完成通知） | 有 | `send_im_message`（`ImSendMessageTool.kt:53`） | 覆盖全部七个通道标识（`telegram` / `weixin` / `feishu` / `qq` / `qq_napcat` / `dingtalk` / `wecom`）；微信需用户先发过消息且无 `sendMedia`，发文件会退化成只发正文并提示 |
| 启停与管理 MaiBot 拟人机器人 | `NapCatBotSection.kt:151-179` | 有 | `maibot action=status/start/stop/logs/install`（`feature/im/MaiBotTool.kt:25`） | 写操作在 PLAN 模式不可用 |
| 安装、更新和取消个人 QQ 运行环境安装 | `NapCatBotSection.kt` 安装、更新与取消 | 有 | `napcat action=install/update/cancel_install`（`feature/im/NapCatTool.kt`） | 独立安装前台服务与单一安装任务；页面退出不取消，不更改默认开发容器 |
| 启动、停止个人 QQ | `NapCatBotSection.kt` 运行管理 | 有 | `napcat action=start/stop`；`config im.qq_napcat.enabled` | UI 与配置调用同一前台服务 |
| 个人 QQ 登录、账号状态与退出 | `NapCatBotSection.kt` 登录区域、`NapCatWebUiSheet.kt` | 有 | `napcat action=login/refresh_qr/logout/status` | 扫码、账密与验证码需用户在登录界面完成；工具不返回密码和登录二维码 |
| 个人 QQ 私聊、群聊响应与允许列表 | `NapCatBotSection.kt` 消息响应 | 有 | `config im.qq_napcat.respond_private/respond_groups/require_mention/respond_self`；`allowed_users/allowed_groups` 集合 add/remove | 自消息过滤保留防循环；绑定记录按登录账号隔离 |
| 个人 QQ 新会话工作区与模型 | `NapCatBotSection.kt` 工作区、模型选择 | 有 | `config im.qq_napcat.session_defaults` 对象 | 使用已有会话字段；未指定且没有当前工作区时自动创建机器人工作区，不切换当前项目 |
| 个人 QQ 日志与高级管理 | `NapCatBotSection.kt` 日志和 WebUI | 有 | `napcat action=logs/webui/status`；`config im.qq_napcat.runtime/login/state/version/error` | 安装阶段由 status.stage 与 runtime.stage 提供；实时脱敏命令日志可查，完整交互在内嵌 WebUI |
| 查看个人 QQ 的群、群成员与好友 | NapCat WebUI 内自行查看 | 有 | `napcat action=groups/group_members/friends`（`NapCatTool.kt`） | 只返回群号群名人数、成员昵称群名片角色、好友昵称备注；手机号与邮箱等联系方式不提供给模型 |
| 修改个人 QQ 环境的配置与插件 | 无独立界面，仅高级 WebUI | 有 | `napcat action=exec`（带 `command`） | 专用 Debian 已就绪即可执行，包括后续安装失败时的诊断；不自动安装或回退开发容器，输出脱敏并限 12k 字符；需 EXECUTE_COMMANDS 和 MODIFY_CONTAINER_ENV 能力，PLAN 模式不可用 |
| 看状态行里的失败环节、处理建议与参考号 | 七个渠道中状态行统一追加：`TelegramBotSection.kt:208`、`WeixinBotSection.kt:217`、`FeishuBotSection.kt:144`、`QqBotSection.kt:169`、`NapCatBotSection.kt:120`、`DingTalkBotSection.kt:167`、`WeComBotSection.kt:160`；拼装逻辑 `ImDiagnosticText.kt:16` | 有 | `config get im.<渠道>.diagnostic` / `im.weixin.qr_diagnostic`，配合 `state` / `error`（`ConfigImFields.kt`） | 透传参考号、失败环节、类型与脱敏原因；无诊断时返回空串 |
| 在 IM 里发 `/new` 开新会话、`/status` 看当前会话状态、`/stop` 软打断 | 无 App 内入口，在聊天客户端直接发（`ImBotBridge.kt:489` 拦截、`:532` 处理、`:552` 软打断、`:581` 拼状态行） | 部分 | `sessions` `action=create` 可等价开新会话；`/status` 与 `/stop` 仍只在 IM 编排层 | agent 能开会话，但不能替用户在 IM 侧取轮次状态或投递打断 |
| 引用某条消息回复，让模型看到被引用原文 | 无 App 内入口，用聊天客户端的「回复」（`ImMessageContext.kt:9-19`；`TelegramBotClient.kt:378`、`NapCatChannelClient.kt:189`、`WeComChannelClient.kt:444` 填充） | 无 | 行为在 IM 编排层，没有对应工具 | 差异：agent 不能主动「引用某条历史消息」进 prompt；飞书、微信、官方 QQ、钉钉不提供引用原文（入站结构里没有） |
| 每个聊天独立的文件目录 | 无界面，自动生效（`ImBotBridge.kt:792` 建会话时分配目录） | 有 | 会话工作区就是该目录，`Bash` / `writeFile` / `readFile` 直接可用 | 无差异；目录名由渠道与聊天标识生成（`im/<渠道>-<净化id>-<8 位短码>`），agent 不能改归属或重命名，且只对新建会话生效 |

> 无界面但属于行为变化的三项，补在本节而不占表格行：发送结果分「已送达 / 明确失败 / 结果未知」三态，结果未知不再自动补发（`ImChannel.kt` 的 `ImSendResult`，`ImBotBridge.kt:607-623`、`:951-958`）；处理失败重试 3 次后发提示并推进游标（`:377-409`）；各渠道集中声明能力（编辑消息 / 内联按钮 / 发媒体 / 收附件）由编排层统一降级（`ImChannel.kt` 的 `ImChannelCapabilities`，`WeixinIlinkClient.kt:70` 已将 `sendMedia` 修正为 `false`）。三者都只影响行为，用户没有单独开关，agent 也没有对应工具。

## 10. 会话

聊天外观由 `ChatAppearanceSheet.kt` 提供。`config` 可读写 `chat.font_scale_percent`（消息字号，整数 70 至 200，默认 100，叠加系统字号）和 `chat.compact_messages`（紧凑消息布局，默认关闭）。

外部分享由 `MainActivity.handleShareIntent` 接收，同一启动请求在界面重建时不重复导入，部分失败会显示失败数。重新生成保留原提问和新旧回答，轻点停止后不再派发下一轮动作。后台命令的结束通知归属发起会话。这些行为沿用现有入口，不增加工具或配置项。

侧栏「推荐」可直接打开内置连接器目录，按状态和关键词筛选、授权或管理；已连接且有可用工具的应用可将名称追加到当前会话草稿。加入输入栏是用户界面操作，不发起工具调用，不授予额外权限。带目录标识的应用卡根据当前配置和连接状态决定可见性。

侧栏「推荐」对应英文 **Recommended**，支持打开真实产物和发布公告、发回原会话、反馈和手动刷新。推荐开关 `chat.suggestions.<sessionId>.enabled` 通过 `config` 读写，仅限发起调用的会话及其所属工作区，参见 `ConfigSessionSuggestionFields.kt`。

`SuggestionUseCase.kt` 在原有生成流程中按素材编号核对依据，原有推荐卡片内展示方案依据、2 至 4 个步骤和收益取舍。查看不执行，点击「按此方案继续」才发送这句指令、标题和编号步骤，不附依据或取舍。合并保留旧卡和反馈，无方案的卡仍按原方式追问。

主动关心使用 `chat.care.enabled/weather/city/projects/news/agenda/work/breaks/interests/notify/birthday/quietStart/quietEnd/muted`。`CareWorker` 周期检查最近打开的普通会话，按工作区、授权、反馈和免打扰判断是否发消息。用户可直接回复「我对这些不感兴趣」停推紧邻推荐的主题。提醒不启动主 Agent，不触发聊天推荐生成。后台天气只查询指定城市，日历预告不读标题。通知不显示消息正文。

独立来源不依赖聊天生成：`chat.suggestions.<sessionId>.feeds` 管理公开订阅，`.calendar` 管理日程显示，均为敏感字段，沿用会话及工作区校验。日历还需系统权限，不通过配置返回日程。前台合入待办、失败任务和日程；星标公开仓库的推送时间另建基准。用户可确认新增批次、筛选有用、恢复隐藏来源。连接器可查看授权、作用域和工具，单独重连，选工具只回填草稿。

聊天建议在已开启的会话成功结束一个回合且有实质新结果时自动更新，同一素材不重复生成。进入推荐页会另行核对星标发布，5 分钟内不重复，手动刷新可强制检查。公告来源是当前工作区所用 GitHub 账号的星标列表：逐页读完整份列表，只查看公开仓库的发布公告。新加星标或换账号后，第一次检查只记录当前版本，不作为新公告推荐。

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 新建会话 | `component/ChatHeaderComponents.kt:115` → `AIChatPanel.kt:1209`（`newSession`） | 有 | `sessions` `action=create`（`SessionTool.kt`） | 支持可选标题、模型与思考强度；不改界面当前激活会话 |
| 切换会话 | `MainActivity.kt:838`（`selectSession`） | 无 | `sessions` 无切换界面前台会话的动作 | **缺口**：只能读写指定会话，不能替用户把界面切过去 |
| 重命名会话 | `ChatDrawer.kt:436`、`:508` → `MainActivity.kt:840` | 有 | `sessions` `action=rename` | 限当前工作区 |
| 删除会话 | `ChatDrawer.kt:450`、`:471` → `MainActivity.kt:839` | 有 | `sessions` `action=delete` | 限当前工作区，且拒绝删除正在执行的会话 |
| 置顶/取消置顶 | `ChatDrawer.kt:1391` → `MainActivity.kt:841` | 有 | `sessions` `action=pin` | 限当前工作区 |
| 导出会话 | `MainActivity.kt:842-845`（`sessionExportLauncher`） | 无 | 未找到 | **缺口** |
| 归档会话 | 未找到（`ChatSessionEntity.kt:19-52` 无归档字段，只有 `isPinned`） | 无 | 未找到 | 双方都没有：这条能力不存在 |
| 浏览/搜索其它会话内容 | `ChatDrawer.kt:337`、`:556`（列表）、搜索命中 `:348` | 有 | `sessions` `action=list/search/read`（`AgentModule.kt:480`；`domain/tool/session/SessionTool.kt:31`） | 严格只读，且限当前工作区（`:150` 跨工作区拒绝） |

## 11. 备份

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 导出备份到本地文件 | `feature/backup/presentation/BackupSection.kt:124`、`BackupViewModel.kt:151` | 无 | 未找到 | 系统文件选择器指定目标，输出流成功关闭后才报告导出成功 |
| 从备份导入/恢复 | `BackupSection.kt:416`、`BackupViewModel.kt:209` | 无 | 未找到 | 只处理供应商冲突时不按工作区过滤项目记忆；列出工作区时保留勾选范围 |
| 改导出范围（9 个开关） | `BackupSection.kt:170-250` | 部分 | `config` `backup.providers` / `.remote_connections` / `.chat_history` / `.mcp_servers` / `.permission_rules` / `.app_settings` / `.workspace_files` / `.memory_and_soul`（`feature/settings/data/ConfigBackupFields.kt`） | 项目记忆在界面单独勾选，配置通道未提供对应开关 |
| 网络备份目标增删改/测试连通 | `BackupSection.kt:336`（上传入口）、`BackupViewModel.kt:345`、`:355`、`:359` | 无 | 未找到 | **缺口** |
| 上传到网络目标 / 从网络恢复 | `BackupSection.kt:336`、`:338`、`BackupViewModel.kt:374`、`:446` | 无 | 未找到 | **缺口** |

## 12. 浏览器

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 新建标签页 | `feature/browser/presentation/BrowserSheet.kt:185`（`newTabFromUI`） | 有 | `browser` `action=new_tab`（`AgentModule.kt:474`；`feature/browser/BrowserTool.kt:34-40`） | 无；上限 3 个标签 |
| 切换 / 关闭标签页 | `BrowserSheet.kt:211`（`selectTab`）、`:212`（`closeTabFromUI`） | 有 | `browser` `list_tabs` / `close_tab` | 无 |
| 改 UA 档位 / 自定义 UA | `presentation/BrowserSettingsSheet.kt:183`、`:215` | 有 | `browser` `action=set_user_agent`；`config` `browser.user_agent_profile`（`feature/browser/data/ConfigBrowserFields.kt:34`）、`browser.custom_user_agent`（`:58`） | 无 |
| 改视口（宽/高或回默认） | `BrowserSettingsSheet.kt:229-280` | 有 | `browser` `action=set_viewport`；`config` `browser.viewport_width` / `.viewport_height`（`ConfigBrowserFields.kt:74`、`:91`） | 无 |
| 改标签空闲回收时长 | `BrowserSettingsSheet.kt:323` | 有 | `config` `browser.idle_timeout_minutes`（`ConfigBrowserFields.kt:108`） | 无 |
| 页内开发者工具开关 | `presentation/BrowserMenuSheet.kt:58-67`（Eruda） | 有 | `config` `browser.devtools_enabled`（`ConfigBrowserFields.kt:134`） | 无 |

## 12b. 插件

聊天输入框上方的插件面板及工具栏卡片由用户操作，表单提交回到来源插件。它们不会自动注册为模型工具；若还需要 AI 调用，插件须另外声明对应工具。开发侧载版和正式版使用独立安装身份。

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 用插件提供的 AI 工具 | 无界面，装完即可用 | 有 | `mcp__plugin-<id>__<工具名>`（`feature/agent/domain/mcp/McpPluginServers.kt` 从清单 `mcpEntry` 派生，并入 `McpConfigRepository.getEffectiveServersFor`） | 2026-11-09 新增；清单未声明 `mcpEntry` 的插件仍然只给用户手动用 |
| 打开插件管理页 | 插件卡片「打开管理页」（`PluginSettingsSection.kt`） | 部分 | `browser` 工具可直接访问 `http://127.0.0.1:<端口><路径>` | 能达成同样效果，但不是专用工具；端口与路径要先从插件清单里读到 |
| 导入本地 `.txplugin` 包 | `PluginSettingsSection.kt:59`（`OpenDocument` 启动器） | 无 | — | 需要系统文件选择器，agent 无法替用户挑本地文件；能先把包写进工作区，但仍需用户点一下导入 |
| 启动 / 停止 / 卸载插件 | 插件卡片操作行（`PluginSettingsSection.kt:250` 附近） | 有 | `config` `set plugins.<id>.enabled` / `remove plugins`（`ConfigPluginFields.kt`） | 无；启停同步 Hook 与自定义供应商，卸载清理数据与授权 |
| 看插件运行状态 / 失败原因 | 卡片右上状态词与副标题 | 有 | `config` `get plugins.<id>.status` / `active` / `version` / `name` / `errors`（`ConfigPluginFields.kt`） | 只读诊断字段，不阻断操作 |

## 12c. 音乐播放

| 用户能做什么 | 界面入口（file:line） | Agent 有对应工具吗 | 工具名与入口（file:line） | 差距说明 |
|---|---|---|---|---|
| 播放 / 暂停 / 继续 / 停止 / 跳转 / 查看进度 | 聊天输入框上方播放器条与全屏歌词页（`feature/music/presentation/MusicChatPlayer.kt`、`MusicLyricsDialog.kt`） | 有 | `music`（`feature/music/domain/MusicTool.kt`，注册于 `di/AgentModule.kt` 的 `register("music", musicTool)`） | 2026-12-24 新增；AI 播放时播放器条自动出现，不设单独入口；只做进程内播放 |
| 歌词与歌词弹幕 | 全屏歌词页「歌词 / 弹幕」切换（`MusicLyricsDialog.kt`、`MusicDanmaku.kt`） | 有（歌词随歌曲传入） | `music` 的 `lyrics` / `lyrics_url` 参数 | 歌词由 AI 传入，不自动联网匹配歌词库 |

## 13. 缺口汇总

统计（2026-11-30 复核，按表格重数）：共 106 行能力对照——**有对应工具 77 行 / 靠 `config`、`Bash` 或文件工具部分替代 10 行 / agent 完全没有 19 行**。19 行「无」里有 3 行属于「双方都没有」（手动跑一次、采样温度、会话归档），故实际 agent 缺口为 **16 条**（本轮补齐会话新建/重命名/置顶/删除与 IM 诊断字段；此前缺失的记忆压缩/蒸馏/召回、会话切模型/思考强度、MCP 重连、插件启停卸载与状态查询也已补齐）。反向缺口 1 条（远程设备端口，属有意不做界面）。

### A. 用户能做、agent 完全没有工具（16 条）

1. 手动跑一次自动化任务 —— 双方都无（不计入 16，列在此处便于对照）
2. 记忆：合并压缩 —— 已由 `memory action=compact` 补齐
3. 记忆：蒸馏 —— 已由 `memory action=distill` 补齐
4. 记忆：召回测试 —— 已由 `memory action=recall_test` 补齐
5. 工作区：切换（`WorkspacePicker.kt:128`）
6. 工作区：新建（`WorkspacePicker.kt:179`）
7. 工作区：重命名（`WorkspacePicker.kt:186`）
8. 工作区：删除（`WorkspacePicker.kt:184`）
9. 工作区：添加外部目录（`WorkspacePicker.kt:151`）
10. 模型：选当前会话的模型 —— 已由 `sessions action=set_model` 补齐
11. 模型：改思考强度 —— 已由 `sessions action=set_reasoning_effort` 补齐
12. 供应商：测试连通性已由 `config action=test_model` 补齐
13. 技能：从市场搜索/安装（`SettingsScreen.kt:1121`）
14. 技能：导出（`SkillDetailSection.kt:121`）
15. MCP：重连接/刷新 —— 已由 `manageMcp action=reconnect` 补齐
16. 远程设备：接受协助（`RemoteDeviceSection.kt:139`）
17. IM：运行状态与诊断查询已由 `config im.<渠道>.state/error/diagnostic` 补齐
18. 会话：新建 —— 已由 `sessions action=create` 补齐
19. 会话：切换（`MainActivity.kt:838`）
20. 会话：重命名 —— 已由 `sessions action=rename` 补齐
21. 会话：删除 —— 已由 `sessions action=delete` 补齐
22. 会话：置顶 —— 已由 `sessions action=pin` 补齐
23. 会话：导出（`MainActivity.kt:842`）
24. 备份：导出（`BackupSection.kt:357`）
25. 备份：导入/恢复（`BackupSection.kt:380`）
26. 备份：网络目标增删改/测试（`BackupViewModel.kt:345`、`:359`）
27. 备份：上传/从网络恢复（`BackupViewModel.kt:374`、`:446`）
28. IM：`/status` 看当前 IM 轮次状态与 `/stop` 软打断（`ImBotBridge.kt:532`；`/new` 已可用 `sessions action=create` 等价完成）
29. IM：引用某条消息回复，带被引用原文进模型——`ImMessageContext.kt:9-19`；agent 没有「引用某条历史消息」的工具

（第 1 条属于“双方都没有”，不计入；已补齐项不再计入缺口，加上 12b 插件剩余 1 项「导入本地 `.txplugin` 包」，合计剩余 16 条。）

按域看，缺口最集中的是**工作区（5 条）**与**备份（4 条）**，其次是**会话切换与导出（2 条）**、**IM（2 条）**：前几块多依赖系统文件选择器或跨屏态，会话本身的增删改已由 `sessions` 补齐。

### B. 靠 `config` / `Bash` / 文件工具部分替代（10 条，下面按大类归并）

文件重命名、文件删除、复制/剪切/粘贴、`rules.d` 片段新建与编辑、规则片段/主规则删除、技能导入安装、技能删除、（补）文件新建虽已用 `writeFile` 覆盖，但“文件夹新建”同样只有 `Bash`（`writeFile` 不建目录）。

IM 侧：`/status`（看当前轮次状态）与 `/stop`（软打断）仍只在编排层，没有工具镜像；`/new` 已可用 `sessions action=create` 等价完成。

共同问题：这些动作**没有专用工具，所以不在工具名层面可发现**——agent 得先知道“可以用 shell 凑”，才做得出来；也没有 UI 那层的合法性校验（片段命名、技能目录必须含 SKILL.md）。

### C. 反向缺口：agent 有 `config` 字段，用户却没有界面入口（1 条，且属有意设计）

- 远程设备端口：`ConfigRemoteDeviceFields.kt:53` 可写；设置页没有端口输入——**有意不做界面**（只有端口撞车才需要改，不做入口），不算缺口。
- （已消）已配对设备列表与撤销设备授权均已接入设置页：`RemoteDeviceSection.kt:135` 列表、`:144` 撤销按钮（提交 `201e3c60`）。

### D. 双方都没有（3 条）

采样温度调节、会话归档、自动化任务「手动跑一次」。其中采样温度用户在参数里能碰到，但由固定表决定；会话归档与「手动跑一次」连入口都没有（后者已明确不做，2026-11-03 主人定，调试用单次任务凑合）。（IM `/stop` 软打断已于 2026-11-30 在 `ImBotBridge.kt` 接通 `AgentNotificationCenter` 投递 `USER_INTERRUPT`。）写在这里是为了说明：它们不是 agent 工具缺口，不要照着补工具。

## 14. 方法说明

- **“有工具”的判据**：`di/AgentModule.kt:472-517` 里出现注册名，且工具实现里确实有对应动作（逐个读了 `MemoryTool.kt`、`ConfigTool.kt`、`SessionTool.kt`、`ManageMcpTool.kt`、`BrowserTool.kt`、`LoadSkillTool.kt`、`LoadRuleTool.kt`、`SendImFileTool.kt`、`ImSendMessageTool.kt`、`NapCatTool.kt`、`MaiBotTool.kt`、`PhoneCallTool.kt`、`McpAppTool.kt`、`AppKnowledgeTool.kt`、`PlanModeTool.kt` 的 `name`/`description`/`parameters`）。
- **`config` 通道算不算“有工具”**：算。它同样是 agent 可调用的工具，只是能力面由字段注册决定；因此“有 config 字段”一律记为“有”，并在差距说明里注明“无独立工具、要靠 `config list` 才能在索引里发现”。
- **界面入口的判据**：从 `component/SettingsScreen.kt:123-178`（`SettingsSection` 枚举）与 `:963-1331`（分区到组件的映射）找到分区文件，再在该文件里定位真正触发调用的 `onClick`/`viewModel.*` 行；不按文件名猜。
- **2026-11-30 复核范围**：核对 `di/AgentModule.kt:472-517` 全部 42 个内置工具并补齐清单；核实钉钉（`DingTalkChannelClient.kt`、`DingTalkBotSection.kt`）与企业微信（`WeComChannelClient.kt`、`WeComBotSection.kt`）已完成设置页、`ImBridgeModule.kt` 与 `ConfigImFields.kt` 接入；`WeixinIlinkClient.kt:70` 已将 `sendMedia` 能力声明修正为 `false`；`ImBotBridge.kt:552-565` 已接通 `/stop` 软打断并补齐发送与附件阶段的 `ImChannelDiagnostic` 记录。

不确定项（列出来，不猜）：

1. **MCP 重连接**：`viewModel.reloadMcp()` 是否等价于“改 `mcp.servers.<id>.enabled` 后自动重连”，未核实 `McpManager` 的监听链路；表里按“无工具”记。
2. **技能导入**：`SkillImport.kt` 的 zip/md 解析没有对应工具，但“用 `writeFile` 手写 SKILL.md 能否被正确扫描并出现在 `skill.skills` 集合里”未实测（只读到 `SkillRepository.kt:14` 的目录约定与 `ConfigSkillFields.kt:22-24` 的注释）。
3. **记忆 compact / distill**：确认没有工具与 config 字段，但后台 `MemoryMaintenanceWorker` 的触发条件未逐行读，因此“agent 完全无法触发”是按工具范围下的结论，不等于“这两件事永远不会发生”。
4. **会话导出**（`MainActivity.kt:842-845`）的具体产物格式未核实，只确认入口存在且无对应工具。
5. `docs/` 下此前没有本文件；本表未接入任何索引（`docs/FILE_INDEX.md` 未改，任务只允许写一份文档）。
6. **IM 诊断已暴露到 `config` 只读字段**：`ConfigImFields.kt` 已新增 `im.<渠道>.diagnostic`（覆盖六个桥接）与 `im.weixin.qr_diagnostic`（读取 `WeixinIlinkClient.lastQrDiagnostic`），透传参考号、环节、类型与脱敏原因。
7. **IM `/stop` 专用文案已落盘**：`ImBotBridge.kt` 的 `/stop` 受理回执使用 `im_cmd_stop_requested`、空闲提示使用 `im_cmd_stop_idle`，已同步全部语言 `strings.xml`，并移除旧的 `im_cmd_stop_unavailable`。
8. **微信发媒体**：`WeixinIlinkClient.kt:70` 已修正为 `sendMedia = false` 并移除空实现，与“微信不支持发送媒体”现状一致。
9. **钉钉 / 企业微信**：均已接入设置页（`DingTalkBotSection.kt` / `WeComBotSection.kt`）、服务与桥接（`ImBridgeModule.kt`）及 `ConfigImFields.kt`；`sendToChat`（`SendImFileTool.kt`）未注入这两个桥接实例，不过两者当前均不支持媒体发送（`capabilities.sendMedia = false`），主动发消息走 `send_im_message` 已覆盖。
