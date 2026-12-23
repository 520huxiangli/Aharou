<!-- Android/Gradle 构建排障：构建命令选择、环境前提、常见失败与规避 -->
# Android 构建排障

## 命令选择

- 先核实模块、构建类型和产品风味。单变体足够时不要跑覆盖多个变体的聚合任务；没有风味的工程不必拼出不存在的变体。
- 推送前通常还要跑项目自带的校验脚本（迁移对账、架构门禁、技能自检等），以项目规则里写的命令为准。
- Robolectric 首次运行可能另行下载 Android 运行时（现测约 190MB，不走 Gradle 镜像），容器里可能永久挂起：worker 卡在 `futex_wait`、CPU 近 0。用依赖日志和网络错误核实，不能只凭低 CPU 判定挂起；跑不动就明确哪些测试未运行，交给 CI，不反复重试。

## 环境前提

- 容器内构建通常需要显式给 JDK（如 `JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64`）与 SDK 路径；工作区若有 `local.properties` 则以它为准。
- 先确认没有另一个 Gradle 构建在跑（重复实例会抢锁、报 `Timeout waiting to lock journal cache` 之类）。

## 常见失败

- 编译期间不改源码。遇到生成文件或增量缓存错误，先核对失败任务、输入和输出路径；`--rerun-tasks` 会与 dex 增量缓存冲突，在 `dexBuilder*` 报 `NoSuchFileException`，之后停在 `UP-TO-DATE`（日志仍写 SUCCESSFUL 但 APK 不更新），默认不这么做。大改名或大重构后先清 KSP/Hilt 缓存（`kspCaches`、`generated/ksp`、`generated/hilt`、`hilt_aggregated_deps`），按授权只清对应生成物。
- **失败要读完整报错**：Gradle / AAPT2 / Kotlin 编译错误的原文才是根因，不要只回「编译失败」。
- 产物路径形如 `app/build/outputs/apk/<flavor>/<buildType>/app-<flavor>-<buildType>.apk`；构建失败不会有产物，别拿旧产物当成功。
- 长构建放后台并靠真实信号判断（日志出现 `BUILD SUCCESSFUL`、退出码 0、产物文件时间戳），不要睡够时间就当好了。
