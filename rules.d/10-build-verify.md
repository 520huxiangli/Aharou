# 构建与验证

- 构建、单测、发版分别授权。每次 Gradle 调用前都要取得当轮明确授权，一次授权只够一条命令。「继续」「可以」不算编译授权。未经授权不写 `.aharou/build-allowed`，不设置 CI 变量绕过。改完并自检后再申请，子代理不跑 Gradle。
- 选 Gradle 任务、处理构建问题、写 SSE 断流测试、交付产物、核对 CI 或发版前，先读 `rules.d/details/10-build-verify.md`。用单变体，不用聚合任务或 `--rerun-tasks`。构建期间不改源码，核对新产物后交付。
- 静态检查直接用 Python：改编译型代码跑 `scripts/check_migrations.py`，架构检查用 `scripts/check_architecture.py`。涉及技能或评测跑 `scripts/check_skills.py`，涉及插件跑 `scripts/check_plugins.py`。纯文档或资源文案可跳过这些检查。
