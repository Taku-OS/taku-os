<h1 align="center">Taku OS</h1>

<p align="center"><img src="docs/media/taku-os-banner.webp" alt="Taku OS — 每个时代都需要自己的操作系统" width="100%"></p>

<p align="center"><strong>面向 AI 时代的开源手机操作系统。</strong></p>

<p align="center">AI 是手机系统的一部分。设备端 Agent 可以跨支持的应用执行任务、按需生成新应用、调用相机和传感器，并在明确的权限边界内使用后台工作区。</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue.svg" alt="License: Apache-2.0"></a>
  <a href="https://github.com/Taku-OS/taku-os/releases/latest"><img src="https://img.shields.io/github/v/release/Taku-OS/taku-os?label=Latest%20Release" alt="Latest Release"></a>
  <a href="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml"><img src="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://discord.gg/NYK47Ngucm"><img src="https://img.shields.io/badge/Discord-Join%20Community-5865F2?logo=discord&logoColor=white" alt="Discord"></a>
  <a href="https://trendshift.io/repositories/374755"><img src="https://img.shields.io/badge/Trendshift-Trending-orange" alt="Trendshift"></a>
</p>

<p align="center"><a href="#开始使用">开始使用</a> · <a href="#社区精选案例">社区案例</a> · <a href="https://docs.taku.ai/zh/os/">文档</a> · <a href="https://github.com/Taku-OS/taku-os/releases">发布版本</a> · <a href="https://taku.ai">官网</a> · <a href="https://discord.gg/NYK47Ngucm">Discord</a> · <a href="LICENSE">许可证</a></p>

<p align="center"><a href="README.md">English</a> | 简体中文 | <a href="README.ja.md">日本語</a></p>

---

## Taku OS 是什么？

Taku OS 基于 Android 17 构建，兼容常见 Android 应用。你可以接入自己的模型 API Key（BYOK），或使用 ChatGPT 订阅账号登录，为设备端 Agent 提供模型能力。

大多数手机助手停留在单个应用中等待提问。在 Taku OS 里，Agent 直接运行在系统层，可通过标准 Android 接口、独立后台屏和硬件服务跨应用执行任务；凡是 GUI 能调整的系统设置，Agent 也能通过同一份数据源完成读写。

本仓库以 Apache-2.0 协议开源 Taku OS 的系统组件、Agent UI、SDK、插件宿主、ROM 集成工具及工程文档。上游完整 AOSP/LineageOS 源码树、托管服务端、Taku for Mac 与托管版 Marketplace 独立维护，不在此仓库中。

| 体验方式 | 支持环境 | 入口 |
| --- | --- | --- |
| **真机刷入** | Pixel 9（`tokay`），Android 17 | [手机安装指南](https://docs.taku.ai/zh/quickstart/mobile/) · [最新版本](https://github.com/Taku-OS/taku-os/releases/latest) |
| **ARM64 模拟器** | Apple Silicon（M1+）或支持 KVM 的 ARM64 Linux | [ARM64 镜像](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz) · [模拟器文档](https://docs.taku.ai/zh/os/install/emulator/) |
| **Windows x86_64 模拟器** | Windows x86_64 预览版（不含部分仅 ARM64 模块） | [x86_64 预览版](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) |
| **本地 SDK（30 秒）** | macOS / Linux / Windows，Node.js 22+ | [`docs/first-change.md`](docs/first-change.md)（英文） |

---

## 开始使用

> [!WARNING]
> **研发预览版提示：** Taku OS 处于早期开发阶段，仅供测试与开发使用。预览镜像为面向解锁 Bootloader 的 `userdebug` 构建，使用公开 AOSP 开发密钥（`test-keys`）签名。**刷入后切勿回锁 Bootloader（`fastboot flashing lock`）**，请勿侧载来源不明的 APK，也不要安装在主力机、工作机或网银设备上。

### 选择体验方式

**在 Pixel 9（`tokay`）上体验**

你需要一台电脑、一台已解锁 Bootloader 的 Pixel 9（`tokay`）以及支持数据传输的 USB 线。其他机型尚未完成兼容性验证。刷机前请先备份数据并查看[设备支持状态](https://docs.taku.ai/zh/os/capabilities/status/)（或 [docs/current-status.md](docs/current-status.md)，英文）。

[手机安装指南](https://docs.taku.ai/zh/quickstart/mobile/) · [最新 Pixel 9 版本](https://github.com/Taku-OS/taku-os/releases/latest) · [Recovery 引导包](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-tokay-recovery.zip) · [发布元数据（`latest.json`）](https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json)

**在模拟器中体验**

- **Apple Silicon Mac（M1+）或 ARM64 Linux（KVM）：** [下载 ARM64 模拟器镜像](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz)（[SHA-256](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz.sha256)），参考[模拟器指南](https://docs.taku.ai/zh/os/install/emulator/)。
- **Windows x86_64（预览版）：** [下载 Windows x86_64 模拟器预览版](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738)（注：x86_64 预览版不包含 GMS、输入法、音频引擎和设备端 Codex/Magpie 等仅 ARM64 模块，详见 [image/emulator/README.md](image/emulator/README.md)，英文）。

**30 秒本地体验 SDK（无需手机或模拟器）**

```sh
git clone https://github.com/Taku-OS/taku-os.git && cd taku-os
node sdk/cli/taku.mjs call methods.list
```

*（若当前 shell 已设置 `TAKU_OS_TRANSPORT` 或 `TAKU_OS_SERIAL`，请先取消设置，或在 macOS/Linux 下加前缀 `env -u TAKU_OS_TRANSPORT -u TAKU_OS_SERIAL`。）*

### 让 Coding Agent 引导安装

将以下提示词粘贴给 Claude Code、Codex 或其他 Coding Agent。执行任何解锁或刷机命令前，请先核对计划步骤。

```text
请阅读 https://github.com/Taku-OS/taku-os/blob/main/docs/agent-setup.md ，帮我在手机或模拟器上安装并配置 Taku OS。
```

### 连接模型并开始定制

Taku OS 启动后，使用自己的 API Key（BYOK）或 ChatGPT 订阅登录。Google 应用和 Play 商店为可选项；部分第三方应用在已解锁或修改过的系统上表现可能不同。

体验之后，可以从[第一次 SDK 改动](docs/first-change.md)（英文）、[Skill/MCP 插件教程](https://docs.taku.ai/zh/os/extensions/first-plugin/)、[系统级 God Mode 插件](docs/plugins/README.md)（英文）或[从源码构建指南](docs/getting-started.md)（英文）开始深入。

### Nightly 构建

Nightly 直接从 `main` 构建，新的修复和功能会比稳定版更早出现在这里。构建发布前不会在手机或模拟器上验证能否开机，随时可能出问题。除非想试用尚未发布的改动，否则请继续使用稳定版。

如果 `main` 在上一次 Nightly 之后有新提交，每天北京时间 02:00（UTC 18:00）会自动开始构建，产物包括 Pixel 9（`tokay`）和 ARM64 模拟器。x86_64 模拟器和通用系统镜像（GSI）只在维护者手动触发时构建。构建 ID 的末尾是它所基于的 `main` 提交，例如 `20261216180700-36a10c9`。手动触发的构建可能只更新其中一个目标，所以各目标的文件可能来自不同构建。想确认某个修复是否已包含在你要下载的文件里，请看该文件下载链接中的构建 ID，或 `latest.json` 里该目标的 `sourceCommit`。

[Nightly 预发布页](https://github.com/Taku-OS/taku-os/releases/tag/nightly) · [Nightly 元数据（`latest.json`）](https://nightly.taku.ai/latest.json)

构建一发布，`latest.json` 就会更新。GitHub 预发布页在 UTC 20:00 和 21:30 从它同步，可能会滞后。完整 OTA 包和 Recovery 引导包请从同一个构建下载。

安装 Nightly 前请注意：

- Pixel 9 的 Nightly 是 `userdebug` 构建，使用单独的 Nightly 密钥签名；稳定版使用公开的 AOSP 测试密钥。两者之间不能直接升级。无论从稳定版换到 Nightly 还是反过来，都要像首次安装一样刷入该构建的 Recovery 引导包并清除数据。切勿回锁 Bootloader。
- 手机上的“系统更新”不会推送 Nightly，每个新构建都要手动安装。在旧 Nightly 上直接 sideload 新 Nightly 能否保留数据尚未验证，请先备份。
- 安装步骤参照[手机安装指南](https://docs.taku.ai/zh/quickstart/mobile/)或[模拟器指南](https://docs.taku.ai/zh/os/install/emulator/)，把文件换成 Nightly 的即可。每个下载的文件都要校验 SHA-256，同时对照 `latest.json` 和预发布页说明（GitHub 上单独保存的一份）里的值。两边不一致就不要安装；如果预发布页还没同步到这个构建，等下次同步后再核对。Nightly 模拟器镜像不含 Google 应用。
- `nightly.taku.ai` 只保留最近 7 个构建，更早构建的下载链接会失效。

构建流程定义在 [`.github/workflows/taku-nightly.yml`](.github/workflows/taku-nightly.yml) 和 [`scripts/nightly_pipeline.py`](scripts/nightly_pipeline.py)。

---

## 生成式界面与端侧应用创建

说出需求，留下好用的能力。下面精选了 **Pixel 9 真机实录**，完整代码索引见 [docs/cases.md](docs/cases.md)（英文）。

### 在手机上直接生成并安装应用

拍下菜单，说一句要个点单 App。Agent 会在设备端写代码、编译、安装并打开应用，内置菜品图、营养估算和饮食记录。

https://github.com/user-attachments/assets/5259f48b-9422-4ec7-885e-80bacade1df6

<p align="center"><sub>Pixel 9 · 真机录制 · 代码已合入 <code>main</code>（<a href="docs/cases.md#menu-scan-to-ordering-app">代码说明</a>）</sub></p>

---

## 直接调用硬件与系统设置

Taku OS 在明确的权限边界内，通过标准 Android 接口向 Agent 开放手机硬件与系统设置（具体可用范围取决于设备驱动与权限）：

- **直接读写系统设置，无需翻找菜单：** GUI 中可见的设置均通过标准 `settings`、`cmd` 和 `content` 接口向 Agent 开放（例如 `content call --uri content://org.agentos.assistant.open-access --method workspaces/list --arg '{}'`），详见 [docs/agent-open-access.md](docs/agent-open-access.md)（英文）。
- **按描述生成相机滤镜：** 描述想要的画面风格，Agent 在拍摄时直接调整相机滤镜。
- **实时对话翻译：** 耳机收听译文、扬声器播报回复，由 [system/audio-engine](system/audio-engine/README.md)（英文）驱动。
- **传感器与连接接口：** 相机、麦克风、Wi-Fi、蓝牙、定位和运动传感器均通过文档化接口开放，详见 [docs/raw-android-interfaces.en.md](docs/raw-android-interfaces.en.md)（英文）。

---

## 跨应用与主动式 Agent

Agent 不局限于单个应用窗口，可以在独立后台屏跨应用执行任务、在合适时机主动召回收藏内容，并支持随时语音交互。

### 在后台屏跨应用办事

让 Agent 安排四人聚餐。你可以照常用手机，Agent 在后台工作区自动发起 WhatsApp 投票、订位、写入日历并准备好叫车。

https://github.com/user-attachments/assets/2917a0b2-f791-42c5-bc9c-efa541d0e5e1

<p align="center"><sub>Pixel 9 · 真机录制 · 代码已合入 <code>main</code>（<a href="docs/cases.md#group-dinner">代码说明</a>）</sub></p>

---

### Notebook 地点到达主动召回

把帖子存进 Notebook。之后走到帖子提到的地点附近时，Taku 会主动推回原帖并提供步行路线。

https://github.com/user-attachments/assets/38ebb70f-53e5-4d67-9aa1-c3a06513d6c3

<p align="center"><sub>Pixel 9 · 真机录制 · 代码已合入 <code>main</code>（<a href="docs/cases.md#save-a-post-get-reminded-nearby">代码说明</a>）</sub></p>

---

### 实时观看后台屏构建过程

让 Agent 做一个文件上传动效。它会从 Notebook 召回你收藏的动效参考，并在可实时观看的后台屏中搭出 Figma 原型。

https://github.com/user-attachments/assets/405f5043-d434-43f2-9cd4-7b5eeee0f415

<p align="center"><sub>Pixel 9 · 真机录制 · Notebook 与动效技能已合入 <code>main</code> · 桌面桥接审核中：<a href="https://github.com/Taku-OS/taku-os/pull/75">#75</a>（<a href="docs/cases.md#saved-post-to-figma-prototype">代码说明</a>）</sub></p>

---

### 语音与实时入口

- **点击底部语音条**直接说出需求。
- **长按侧键**在任意界面进入语音模式。
- **开启 Live** 与 Agent 实时对话，同时让它在后台执行任务。

<details>
<summary>查看更多网页交互演示（5 个示例数据场景）</summary>

以下录屏来自交互式网页演示（使用示例数据，详见 [docs/cases.md](docs/cases.md#what-taku-os-can-do-web-demo-recordings) 与 [docs.taku.ai/zh/os/capabilities/cases/](https://docs.taku.ai/zh/os/capabilities/cases/)）：

- **动态主页重绘：** [playground-mood.mp4](docs/media/cases/playground-mood.mp4)
- **Feed 植物浇水日记：** [playground-plant.mp4](docs/media/cases/playground-plant.mp4)
- **Feed 内容偏好调节（京都行程）：** [playground-less.mp4](docs/media/cases/playground-less.mp4)
- **跨应用聚餐订位：** [playground-dinner.mp4](docs/media/cases/playground-dinner.mp4)
- **截图生成京都行程面板：** [playground-kyoto.mp4](docs/media/cases/playground-kyoto.mp4)

</details>

---

## 社区精选案例

这里收录基于 Taku OS 打造的优秀第三方案例仓库、分支实验与扩展项目。所列仓库均由各自作者独立维护，在运行或刷入第三方代码前请自行审查。

| 项目 | 类型 | 亮点 | 作者 |
| --- | --- | --- | --- |
| **[Live Mode 能力展示](https://github.com/HotBlackTeaLatte/taku-os)** | 系统 Fork | 系统级全双工多模态 **Live Mode**（支持 `MOSS-Live`、`fal-grok`、`gemini-live`），包含实时屏幕与相机视觉流、独立于聊天页的灵动岛与电源键常驻入口、语音并行派发后台任务，以及端侧 VAD + 双语 `Hey Taku` 唤醒的两级待机架构（源码展示仓库）。 | [@HotBlackTeaLatte](https://github.com/HotBlackTeaLatte) |

> **基于 Taku OS 做出了有意思的项目？** 欢迎提交 Pull Request 将你的公开仓库加入此列表（同步更新 `README.md`、`README.zh-CN.md` 和 `README.ja.md`），或在 [Discord](https://discord.gg/NYK47Ngucm) / [GitHub Discussions](https://github.com/Taku-OS/taku-os/discussions) 分享。请在仓库 README 中清楚说明项目展示的能力以及查看或运行方式。

---

## 架构

```mermaid
flowchart TD
    Surfaces["交互入口层<br/>(Home / Feed、Agent UI、小组件、语音、镜像视图)"]
    TaskService["任务服务<br/>(统一队列与任务生命周期)"]
    Runtime["设备端 Agent 运行时<br/>(Codex App Server)"]
    Gateway["模型网关<br/>(ChatGPT / 本地 Magpie)"]
    CloudAPI["在线模型 API"]
    Android["Android 系统层<br/>(Shell、Binder、Framework、VirtualDisplayHost、硬件)"]
    SDK["CLI / SDK / 本地扩展<br/>(12 方法能力门面)"]

    Surfaces --> TaskService
    TaskService --> Runtime
    Runtime --> Gateway --> CloudAPI
    Runtime --> Android
    SDK --> Android
```

所有交互入口共用同一套任务服务与生命周期。设备端运行时通过模型网关调用在线模型 API（需联网），同时直接调用 Android 系统工具、虚拟显示和硬件能力。完整组件边界与扩展契约见 [ARCHITECTURE.md](ARCHITECTURE.md)（英文）。

---

## 文档

| 主题 | 链接 |
| --- | --- |
| 使用指南、安装与 API 参考 | [docs.taku.ai/zh/os](https://docs.taku.ai/zh/os/) |
| 设备与功能当前状态 | [docs.taku.ai/zh/os/capabilities/status](https://docs.taku.ai/zh/os/capabilities/status/) · [docs/current-status.md](docs/current-status.md)（英文） |
| 真机案例与代码索引 | [docs/cases.md](docs/cases.md)（英文） · [docs.taku.ai/zh/os/capabilities/cases](https://docs.taku.ai/zh/os/capabilities/cases/) |
| Skill / MCP 插件教程 | [docs.taku.ai/zh/os/extensions/first-plugin](https://docs.taku.ai/zh/os/extensions/first-plugin/) |
| 系统级 God Mode 插件宿主 | [docs/plugins/README.md](docs/plugins/README.md)（英文） |
| 仓库工程文档总目录 | [docs/README.md](docs/README.md)（英文） |
| Agent 开放访问契约 | [docs/agent-open-access.md](docs/agent-open-access.md)（英文） · [AGENTS.md](AGENTS.md)（英文） |
| 架构与设计理念 | [ARCHITECTURE.md](ARCHITECTURE.md)（英文） · [PHILOSOPHY.md](PHILOSOPHY.md)（英文） |

---

## 开发与贡献

阅读[入门构建指南](docs/getting-started.md)（英文）配置依赖（`Node.js 22+`、`Python 3.11+`、`JDK 17+`、`kotlinc`、`Android SDK 36`）、运行校验测试（`npm run verify`）并构建各系统组件。

- [完成第一次改动](docs/first-change.md)（英文）— 无需真机即可上手 SDK 与协议。
- [项目结构](docs/project-structure.md)（英文）— 快速定位 `system/`、`core/`、`sdk/`、`adapters/`、`image/` 与 `tooling/`。
- [开发指南](docs/development.md)（英文）— 了解验证检查、工具链与模块依赖。
- [贡献指南](CONTRIBUTING.md)（英文）— 提交 Pull Request 前请先阅读工作流与测试要求。
- [新手任务](docs/contributing-first-tasks.md)（英文）— 浏览适合首次参与的边界明确任务。

<a id="bounties"></a>

### 赏金任务

我们为部分能够拓展 Taku OS 能力的贡献提供奖励，例如设备与应用兼容性测试、应用接入和创意类功能。如果涉及核心功能，请先发邮件至 [emily@taku.ai](mailto:emily@taku.ai) 与我们的团队成员联系，进一步讨论。

只有带 [`bounty-open`](https://github.com/Taku-OS/taku-os/issues?q=is%3Aissue%20is%3Aopen%20label%3Abounty-open) 标签的 Issue 接受方案。`bounty-assigned` 表示已经确认了贡献者。

1. **提交方案**：在 Issue 下留言，并说明以下内容。只报价的留言不予考虑。
   - **范围**：你会完成 Issue 中的哪一部分，哪些不包含在内。
   - **技术方案**：会用到哪些 API、权限或应用操作流程，以及已知的限制。
   - **用户控制**：哪些步骤需要用户确认或接手。
   - **测试**：使用的真机或模拟器、测试用例，以及会提供哪些验证材料。
   - **时间**：预计什么时候交付。

   如果是纯测试任务，无需提供实现方案，请说明你的设备、Taku OS 版本和测试计划。
2. **等待筛选**：维护者会查看各个方案，并在 Issue 中回复选中的贡献者。技术问题可以在 [Discord](https://discord.gg/NYK47Ngucm) 上讨论。
3. **确认条件**：被选中后，请发邮件至 [emily@taku.ai](mailto:emily@taku.ai)，并附上 Issue 链接和你的 GitHub 用户名。我们会通过邮件与你私下约定任务范围、验收标准、时间、奖励和支付安排。
4. **开始工作**：等我们通过邮件确认第 3 步的条件后再动手。在 Issue 中被选中不代表可以开始。留言、提交方案或未经约定的 Pull Request 都不代表已认领任务，也不保证获得奖励。
5. **提交成果**：将 Pull Request、测试报告或其他约定的成果关联到原 Issue。维护者验收通过后，我们会按约定发放奖励。

可以使用 AI 协助开发，但提交者需要对提交的全部内容负责并自行确认，且必须通过要求的测试。详见 [AI 辅助贡献](CONTRIBUTING.md#ai-assisted-contributions)（英文）。

各 Issue 可能另有具体要求。赏金任务之外的贡献同样欢迎，请参阅[贡献指南](CONTRIBUTING.md)（英文）。

---

## 社区与支持

欢迎加入社区交流想法、分享作品或反馈问题：

- **[Discord](https://discord.gg/NYK47Ngucm)** — 与维护者和其他开发者实时交流、展示你的扩展与案例。
- **[GitHub Discussions](https://github.com/Taku-OS/taku-os/discussions)** — 提问、讨论设计与提出新能力建议。
- **[GitHub Issues](https://github.com/Taku-OS/taku-os/issues)** — 报告缺陷与跟踪功能需求。
- **微信群** — 用微信扫描下方任一二维码，加入 Taku OS 中文社区群（二维码 12 月 24 日前有效）。

<table>
  <tr>
    <td align="center"><img src="docs/media/community/wechat-group-1.png" alt="Taku OS 中文社区群 1 微信二维码" width="180"><br><sub>中文社区群 1</sub></td>
    <td align="center"><img src="docs/media/community/wechat-group-2.png" alt="Taku OS 中文社区群 2 微信二维码" width="180"><br><sub>中文社区群 2</sub></td>
    <td align="center"><img src="docs/media/community/wechat-group-3.png" alt="Taku OS 中文社区群 3 微信二维码" width="180"><br><sub>中文社区群 3</sub></td>
  </tr>
</table>

排障帮助见 [SUPPORT.md](SUPPORT.md)（英文）；安全漏洞请通过 [SECURITY.md](SECURITY.md)（英文）私下报告；所有参与者均需遵守 [社区行为准则](CODE_OF_CONDUCT.md)（英文）。

<details>
<summary>Star History</summary>

[![Star History Chart](https://api.star-history.com/svg?repos=Taku-OS/taku-os&type=Date)](https://www.star-history.com/#Taku-OS/taku-os&Date)

</details>

---

## 许可证

Taku OS 原创源码与文档采用 [Apache-2.0](LICENSE) 许可证。第三方组件保留各自许可证，详见 [NOTICE](NOTICE)。
