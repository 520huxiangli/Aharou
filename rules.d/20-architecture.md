# 架构地图与数据迁移

- 按现有 feature 分层。跨模块设计、查架构地图、改斜杠命令、工具序列化、IM 前台服务或数据库前，先读 `rules.d/details/20-architecture.md`。按符号查 `docs/FILE_INDEX.md`，调用链查 `docs/EXECUTION_TRACES.md`。
- 单文件上限 1000 行，已超限文件只许缩减。新增逻辑拆到同包文件，不用 `--sync-baseline` 提高基线。
- 工具结果文本用 `ToolResult.toTransportString()`，图片本体不进文本。IM 凭据由用户填写，不内置。
- 迁移编号连续，每版只用文件式或 AutoMigration 之一，保持 `SCHEMA_VERSION` 一致。已发布迁移的编号和内容冻结，合流时冲突的未发布迁移后移。推送前跑 `python3 scripts/check_migrations.py`。
