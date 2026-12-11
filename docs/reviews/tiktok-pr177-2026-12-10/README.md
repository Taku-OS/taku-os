# Draft follow-up: staged IME drafts

This draft restores only the staged-draft feature split from PR #177 at the maintainer request. Do not merge until the existing ROM signing key has signed the new IME APK, rom-input-lock.json has been refreshed, and the real IME preview/copy/insert/clear flow has passed isolated-device validation. The current lock intentionally remains unchanged and is not source-matched to the new patch.

# Split update — 2026-12-11

At maintainer request, staged IME drafts have been removed from PR #177 and preserved for a separate draft PR. The original signing and IME device-acceptance blockers below apply to that follow-up only. This PR retains TikTok public metadata lookup, cloud video understanding, and the workflow skill; its preinstalled instructions now describe manual composer handoff without the unshipped draft tools. The production debug main entry point was removed and the original device evidence was redacted. No production IME source or APK pin changes remain.

# PR #177 合并前复核（2026-12-10）

分支：`feat/tiktok-p0-closure`。复核原始 head `279251ecaef91e5696be88e9b734cd0947896436`，合入 main `405880d45866e8aedd29119fbbe90a659b8a1b68`。#165、#170 的旧 Changes requested 尚未解除，因此这里不是这两个 PR 合并后的 main。最终合并前仍需再次同步 main。

## 结果与阻塞

历史 10 条 CR 均有对应实现；本轮没有确认新的跨 UID / 跨会话访问缺口。Assistant 与 Broker 完整构建通过，独立和 ROM 形态的 ARM64 输入法 APK 均已构建通过。

**尚不可视为可发布的输入法更新**：本机没有 ROM 原签名密钥。ROM 证书为 `2052b7ae36605273c880885288dc6c09e1511d2d10d40539af891e2ffcd61c3c`；本次本地开发签名不同。没有改动生产信任证书，没有替换既有输入法，也没有把开发 APK 写入正式 ROM pin。`system/inputmethod/prepare-rom.py --verify-only` 正确拒绝旧 source lock。需由原密钥签名、更新 `rom-input-lock.json`（包含新增 0003 patch）、验证新版安装及真实 IME 操作后再合并。

Agent APK 不受此 PR 源码影响。使用 main 的 0.5.29/code41 发布 APK 后，`image/agent_ui.py check` 通过。之后同步 #170 的 main 应继承其新版 Agent pin，不能用当前旧锁覆盖。

## 历史 CR 对照

| CR comment | 当前实现与验证 |
| --- | --- |
| 4842687645 Gemini 超时 | Gemini 响应读取预算 180 秒，超时映射 VIDEO_PROVIDER_TIMEOUT；文档不再保证超长视频成功。真实云服务尚未验证。 |
| 4842687976 Supadata 重复付费 | 每会话、URL、模式、问题和 API key 组成 job key；后台任务保留 30 分钟，返回 pending/retryAfterMs 后复用同一 jobId。模拟传输验证通过。 |
| 4842688301 草稿落入错误输入框 | TikTok 强制 targetUrl；有 URL 的草稿只预览并复制，要求用户核对并手动粘贴。不会自动插入或提交。 |
| 4842688564 换行提交 | Broker 和 IME 都拒绝控制字符及 U+2028/U+2029；设备实际拒绝四类输入。 |
| 4842688842 transcript 过大 | 请求 text=true，输出最多 16000 字符，截断不拆代理对，标记 truncated。 |
| 4842689110 每次打开键盘阻塞 | 先查本地到期标记，无草稿不进 Broker；有草稿时异步查询并重新校验 editor/session。 |
| 4842689447 Agent 读写缺失 | 每会话 list/discard；受信任 content 接口提供全局 list/discard 和视频配置。设备读写同一 Broker 草稿源。 |
| 4842689746 重复插入 | 消费成功后才提交/复制；重复消费返回 false，设备验证通过。IME 实际点击仍待原签名构建。 |
| 4842689997 oEmbed 阻塞 | 有界线程池并行请求 HTML/oEmbed，最先验证成功的结果返回；手动并发测试通过。 |
| 4842690310 网络代码重复 | 共用 PhoneNetwork 和 BoundedUtf8。 |

## 访问边界

- `SystemAiProvider` 的四个新增动作只接受 0/1000/2000 或平台签名调用方；普通应用即使取得 taku.root/taku.control 也不能读取全局草稿、配置供应商。
- `ImeReplyProvider` 仍要求固定输入法包名、可信签名以及当前默认 IME。普通应用不能调用 draft_peek/consume/clear。
- NativeBridge 原始 socket 对非系统 UID 只开放既有插件协议；新管理操作再次限制系统 UID。
- Agent 的 list_staged_drafts/discard_staged_draft 使用当前执行会话作为 owner，未接受参数指定其他会话。跨会话覆盖相同包草稿被拒绝；列表和删除均过滤 owner。
- 视频任务缓存包含会话归属；供应商地址固定，用户 URL 经过支持平台 HTTPS 校验；不向用户 URL 附带供应商密钥。

## 本轮验证

- `npm run verify`：62 项命令通过。
- Assistant APK、完整 Broker 和 Android API 链接检查通过（缺失 API 0）。
- native-routing、IME replies、System AI 现有主机套件通过。
- 手动：ImeDraftStore 50 项、VideoUnderstandClient 46 项、Notebook 并发/来源验证通过；StagedDraft 的 3 项 JUnit 使用真实 JVM JSON 实现后通过。
- 输入法 standalone / ROM 两种 APK 构建成功，原有 8 项单元测试通过。新增 StagedDraftTest 原先调用 Android mock JSON，导致构建失败，已从自动构建测试 patch 移除，并手动运行验证。
- 隔离模拟器 `emulator-5594`：普通 UID 10204（显式授予 root/control）7 项拒绝验证；平台签名 Agent UID 10171 的 4 项入口验证通过。见 [普通调用方](untrusted-device.txt)、[可信调用方](trusted-device.txt)。
- 新 Assistant 与 Broker 在隔离模拟器中运行。真实 Binder/socket 数据路径完成 16 项草稿检查：创建、同源读取、跨会话隔离、错误包名不可见、一次性消费、控制字符拒绝、copy handoff、管理员删除及标记清除。见 [设备记录](device-acceptance.json)。
- 用户模拟器 `emulator-5582` 未改动。没有真实发布评论、发送消息、视频云调用或付费操作。

## 自动 CI 变更

移除该 PR 新增到 IME replies、NativeBridgeRoutingTest、NativeTurnSkillsTest、BuiltinSkillUpdateTest、NotebookSourceReviewTest 的自动测试执行/断言，以及输入法 patch 的新增自动单元测试。保留原 main 检查、编译现有测试所需的生产类依赖。独立草稿/视频 host 测试源仍保留，未挂到 CI。工作流文件未新增 job。

## 未完成的验收

原签名输入法的覆盖安装、真实 IME 预览/复制/插入/清除与焦点切换、TikTok 授权页面和真实云视频分析尚未通过设备验收。Broker 通过临时 bind mount 在隔离模拟器验证，不能视作完整 ROM 冷启动通过。
