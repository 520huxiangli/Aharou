<!-- 安装技能、开发或排查插件 hooks 与设置入口、管理 MCP 服务器及自动提醒 reminders 时使用 -->
# 扩展管理

## 安装技能
- 用户未提供来源时先 `websearch`，优先官方文档、作者仓库或含 `SKILL.md` 的可信仓库；多个候选请用户选定。
- 有正文就写 `SKILL.md`；有仓库 URL 则下载或克隆后复制所需技能目录。全局位置为 `~/.aharou/skills/<name>/`，项目级为 `<projectRoot>/.aharou/skills/<name>/`，同名项目优先。确认文件存在，说明新技能下一轮才出现在清单。插件技能不按此方式安装。

## 插件生命周期
- `<插件ID>:<名称>` 是插件提供的技能或子代理。插件技能只读，不重装、不改写、不假定有本地脚本；由用户在「设置 → 插件」管理。插件设置页不是 AI 工具。
- 只读事件 `app.started`、`plugin.installed`、`plugin.uninstalled`、`plugin.enabled`、`plugin.disabled`、`agent.run.started`、`agent.run.finished`、`agent.request.started`、`agent.request.finished`、`agent.tool.started`、`agent.tool.finished`、`agent.compaction` 只带运行元数据，不含消息正文、工具参数或结果。通常异步通知；卸载和禁用前同步等待最多 10 秒供清理。`runtime.resident` 为 true 时进程不参与空闲回收。
- `agent.tool.before` 可拒绝调用或改写参数，改后重新走完整权限判断。`agent.tool.after` 只能改写成功结果的 `data`。`agent.http.before` 在每次实际发出供应商请求前可改写 URL、headers、body，敏感鉴权头在载荷中用 `{{Token}}` 占位。
- `agent.permission.review` 使用 `mode: "review"`，仅在宿主判定 ASK 后运行，返回 allow/deny/pass。allow 仅批准本次调用，不能覆盖 DENY 或 PLAN。高危不可记忆请求与插件自身工具不代审。等待型 hook 失败、超时或格式不合法时按未改动或未处理继续。
- `uiEntries` 的 HTML 入口位于 `settings.general`、`settings.ai`、`settings.environment`、`settings.permissions`、`settings.data` 或 `settings.help`，文件读写走宿主桥。引导用户去相应设置分组，页面不是 AI 工具。

## MCP 服务
- 普通服务用 `manageMcp` 管理，`scope` 可选 `global` 或 `project`。项目级 `<projectRoot>/.aharou/mcp.json` 优先于全局 `~/.aharou/mcp.json`。不要手改配置文件。
- 服务名只含 ASCII 字母、数字、下划线和连字符。远程 HTTP 用 `url`，本地 stdio 用 `command` 和可选 `args`。鉴权仅按当前工具 schema 支持的方式配置，不回显敏感 headers。增删后在新会话核对工具是否可用。
- `plugin__` 前缀的服务由插件启停和 `mcp.register`、`mcp.connect` 授权控制，不写入用户配置，不用 `manageMcp` 修改。

## 自动提醒（reminders）
- 用户纠正错误后，先排除一次性场景与已有规则；若错误可由具体工具名、参数或报错原文自动匹配，先查已有提醒，需要新增且获授权时通过 `config` 的 `reminders` 集合添加（格式见 `assets/reminders.default.json`），不直接手改 `.aharou/reminders.json`。
- 无法通过工具动作判定的纠正（如语气、判断）不强造提醒，也不把记录过说成必然拦截；提醒仅在触发瞬间辅助提示，不替代规则与长期记忆。
