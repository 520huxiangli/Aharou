<div align="center">

# Aharou

**手机上的 AI 助手、Coding Agent 与 Linux 开发环境**

<a href="README.md">简体中文</a> · <a href="README.en.md">English</a>

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-2563eb?style=for-the-badge)](LICENSE) [![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=for-the-badge&logo=android&logoColor=white)](#下载)<br />
[![Kotlin](https://img.shields.io/badge/Language-Kotlin-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#技术信息) [![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-4285f4?style=for-the-badge&logo=jetpackcompose&logoColor=white)](#技术信息)<br />
[![Latest release](https://img.shields.io/github/v/release/520huxiangli/Aharou?display_name=tag&include_prereleases&style=for-the-badge)](https://github.com/520huxiangli/Aharou/releases/latest) [![Downloads](https://img.shields.io/github/downloads/520huxiangli/Aharou/total?style=for-the-badge)](https://github.com/520huxiangli/Aharou/releases)

[下载最新版 APK](https://github.com/520huxiangli/Aharou/releases/latest) · [使用文档](https://520huxiangli.github.io/Aharou/) · [反馈问题](https://github.com/520huxiangli/Aharou/issues)

</div>

---

## 关于 Aharou

Aharou 把 AI 助手和完整 Linux 开发环境装进手机。Agent 可以查看和修改代码、执行命令、使用 Git 与内置浏览器；你也可以连接远程 SSH 服务器，在手机上继续操作远程项目。

**不用电脑，不用 root。** 连接你自己的模型服务，按需要选择本机容器或远程执行环境。

## 下载

1. 打开 [GitHub Releases](https://github.com/520huxiangli/Aharou/releases/latest)，下载最新的 `Aharou-*.apk`。
2. 按 Android 提示允许安装未知应用，然后安装。
3. 首次启动会自动准备内置 Linux 环境。模型、密钥和服务端点由你自行配置，Aharou 不内置模型，也不绑定供应商。

**系统要求：** Android 8.0 或更高版本；无需 root。

## 功能

### 编码与运行

- **AI 对话与 Coding Agent**：连接多种模型服务，查看 Markdown、图片和思考过程；让 Agent 搜索代码、读写文件和执行命令。
- **Linux 与终端**：内置 Alpine（PRoot）、多标签终端、自定义 rootfs，以及宿主目录挂载。
- **远程 SSH**：把远程服务器用作执行环境，通过 SSH 命令、SFTP 文件和交互式终端操作项目。
- **Git**：查看仓库状态、差异、提交、分支、标签与 Pull Request。

### 工具与扩展

- **内置浏览器**：让 Agent 查看网页、读取内容并执行网页操作。
- **文件浏览与预览**：浏览代码和项目文件，查看图片、文本、Markdown、音频、视频、PDF、APK 与压缩包。
- **实时执行小屏**：查看终端输出、网页状态和影子屏画面。
- **MCP、技能与子代理**：按任务连接外部工具并扩展工作流程。

### 个性化与控制

- **人格文件（SOUL.md）**：配置名称、图标、语言与人格正文，聊天中即时生效。
- **配置通道**：Agent 可修改自身设置；写入需用户确认，并提供审计和回滚。
- **Shizuku**：在已授权的系统能力范围内执行命令、访问其它应用的私有目录，无需 root。
- **环境变量与存储管理**：加密保存自定义变量并注入容器命令；按类别查看存储占用并清理。

## 技术信息

| 项目 | 信息 |
| --- | --- |
| 平台 | Android 8.0+（minSdk 26） |
| 语言 | Kotlin |
| 界面 | Jetpack Compose |
| 容器 | PRoot；默认提供 Alpine |
| 许可证 | [GPL-3.0](LICENSE) |

## 开源说明

本项目基于 [AiCode](https://github.com/jieapi/AiCode) 改造：部分代码版权归 AiCode contributors，新增与改动部分版权归 Aharou contributors。第三方组件的版权与许可信息见 [LICENSE](LICENSE) 和相关 NOTICE 文件。

## 反馈与贡献

- **交流群**：QQ 群 **141882781**
- **Bug 反馈与功能建议**：提交 [GitHub Issues](https://github.com/520huxiangli/Aharou/issues)，请附复现步骤、设备型号和系统版本。
- **贡献代码**：欢迎提交 [Pull Request](https://github.com/520huxiangli/Aharou/pulls)。
