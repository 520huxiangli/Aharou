<div align="center">

# Aharou

**AI assistant, coding agent, and Linux development environment for Android**

<a href="README.md">简体中文</a> · <a href="README.en.md">English</a>

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-2563eb?style=for-the-badge)](LICENSE) [![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=for-the-badge&logo=android&logoColor=white)](#download)<br />
[![Kotlin](https://img.shields.io/badge/Language-Kotlin-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white)](#tech-stack) [![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-4285f4?style=for-the-badge&logo=jetpackcompose&logoColor=white)](#tech-stack)<br />
[![Latest release](https://img.shields.io/github/v/release/520huxiangli/Aharou?display_name=tag&include_prereleases&style=for-the-badge)](https://github.com/520huxiangli/Aharou/releases/latest) [![Downloads](https://img.shields.io/github/downloads/520huxiangli/Aharou/total?style=for-the-badge)](https://github.com/520huxiangli/Aharou/releases)

[Download latest APK](https://github.com/520huxiangli/Aharou/releases/latest) · [Documentation](https://520huxiangli.github.io/Aharou/) · [Report an issue](https://github.com/520huxiangli/Aharou/issues)

</div>

---

## About

Aharou brings an AI assistant and a full Linux development environment to your phone. Its agent can inspect and edit code, run commands, use Git and browse the web. You can also connect to a remote SSH server and work on remote projects from your phone.

**No computer or root required.** Connect your own model provider and choose a local container or remote execution environment.

## Download

1. Open [GitHub Releases](https://github.com/520huxiangli/Aharou/releases/latest) and download the latest `Aharou-*.apk`.
2. Allow installation from unknown apps when Android prompts you, then install.
3. On first launch, Aharou prepares its built-in Linux environment. Configure your own models, keys and endpoints; Aharou does not bundle a model or lock you to a provider.

**Requirements:** Android 8.0 or later. Root is not required.

## Features

### Code and run

- **AI chat and coding agent** — connect multiple model providers, view Markdown, images and reasoning, then ask the agent to search code, work with files or run commands.
- **Linux and terminal** — built-in Alpine (PRoot), multi-tab terminal, custom root filesystems and host-directory mounts.
- **Remote SSH** — use a remote server as the execution environment with SSH commands, SFTP files and interactive terminals.
- **Git** — inspect repository status, diffs, commits, branches, tags and pull requests.

### Tools and extensions

- **Built-in browser** — let the agent inspect pages, read content and perform browser actions.
- **File browser and previews** — browse project files and preview images, text, Markdown, audio, video, PDFs, APKs and archives.
- **Live execution panel** — follow terminal output, web page state and shadow-screen activity.
- **MCP, skills and sub-agents** — connect external tools and extend workflows for each task.

### Personalization and control

- **Personality file (`SOUL.md`)** — configure the name, icon, language and persona text; changes take effect in chat immediately.
- **Config channel** — the agent can update its own settings; writes require your approval and are audited and reversible.
- **Shizuku** — use authorized system capabilities for commands and access to other apps' private directories, without root.
- **Environment variables and storage management** — encrypt custom variables and inject them into container commands; inspect and clean storage by category.

## Tech stack

| Item | Details |
| --- | --- |
| Platform | Android 8.0+ (minSdk 26) |
| Language | Kotlin |
| UI | Jetpack Compose |
| Container | PRoot; Alpine included |
| License | [GPL-3.0](LICENSE) |

## Open source

This project is based on [AiCode](https://github.com/jieapi/AiCode): portions are Copyright (C) 2026 AiCode contributors, and new or modified portions are Copyright (C) 2026 Aharou contributors. See [LICENSE](LICENSE) and the related NOTICE files for third-party copyright and license notices.

## Feedback and contributions

- **Community**: QQ group **141882781**
- **Bug reports and feature requests**: open a [GitHub issue](https://github.com/520huxiangli/Aharou/issues) with reproduction steps, device model and Android version.
- **Code contributions**: pull requests are welcome at [GitHub](https://github.com/520huxiangli/Aharou/pulls).
