# Taku OS × Taku Account 集成设计规范（v2 精简版）

> **English summary:** Specification for integrating Taku Account (`taku-credits`) as a secondary fallback provider behind BYOK and personal subscriptions, using `TakuProxyRelay` (`127.0.0.1:3426`, UID-gated to `0/1000`) and `TakuAuthManager` (AndroidKeyStore AES-256-GCM session storage, PKCE OAuth, single-flight token refresh). Implemented in TakuOS 1.4.4.
>
> **状态**：已合入 TakuOS 1.4.4（v2 方案，作为次级回退通道）
> **适用范围**：`taku-os` 系统 AI（Magpie、`org.agentos.assistant`、`taku_broker`、`org.agentos.agent`）  
> **前置假设**：手机端 **BYOK 与个人订阅（如 ChatGPT Subscription）优先级远高于 Taku Account**。Taku 账号仅作为已有 Taku 用户的**次级回退通道（Fallback Provider）**，用于登录一次并消费账户内的 Taku Credits。

---

## 1. 范围收敛与架构决策摘要（v1 → v2）

| 维度 | v1 设计（已废弃） | v2 最终方案（已锁定） | 核心原因 |
| :--- | :--- | :--- | :--- |
| **路由地位** | 全局默认 AI 出口 | **次级回退 Provider（`taku-credits`）** | BYOK（OpenRouter/fal 等）与订阅（`connection.json` `openai` 模式）永远优先 |
| **鉴权与策略** | `Execution Policy v3`（`L1–L3`、`/session-bindings/v1/sessions`、`/ai/execution-leases/*`、30s 心跳） | **全部砍掉** | 不做执行等级控制；通过公共 AI Gateway `https://worker.taku.ai` 访问已放行模型及 `worker.taku.ai/typesafe/v1` |
| **前端入口** | 独立全套 iOS 风格用户中心（头像、改资料、销号、账单、订阅管理） | **极简登录态卡片（仅登录）** | 挂在 `Taku AI`「管理模型与服务商」内，样式与添加 BYOK Provider 一致 |
| **注册与后端改造** | 移动端新增注册与发码流程 | **零服务端改动（仅登录）** | 默认用户已有 `taku.ai` 账号；移动端无注册与重置密码流程 |
| **运维前提** | — | **服务端关闭 `Single session per user`** | `auth.taku.ai` 与桌面端共用同一认证服务，避免手机登录踢掉桌面端刷新令牌 |

### 明确保持不变的模块（Out of Scope）
- **Vela 音频与语音引擎（`system/audio-engine`）**：`fal-kotoba`、`fal-grok`、`fal-whisper`、Zipformer、Kokoro 及现有 OpenAI Realtime 链路**完全不动**。
- **已有 BYOK 与订阅通路**：`ByokProviders.java`（OpenRouter / fal / 自定义 BYOK）与 `ModelConnection.java`（ChatGPT `openai` 连接模式）逻辑与优先级保持原样，禁止被 Taku Account 覆盖。

---

## 2. 系统架构：Magpie `taku-credits` Provider + `TakuProxyRelay`

### 2.1 为什么不把 JWT 直接写入 Magpie 配置文件

根据 [system-ai-data-contract.md](./system-ai-data-contract.md) 与 [MagpieSettings.java](../system/assistant/broker/org/agentos/lab/MagpieSettings.java)、[MagpieProviderSecrets.java](../system/assistant/broker/org/agentos/lab/MagpieProviderSecrets.java)：
1. `Settings.Global` 中的 `taku_system_ai_config`、`taku_magpie_providers`、`taku_magpie_models`、`taku_magpie_groups`、`taku_magpie_scene_bindings` **严禁保存任何密钥、Token、Header 或 URL Query 凭据**；密钥必须剥离并通过 `credentialRef` 写入 `/data/local/agentos/magpie/config/magpie/taku-credentials.json`（`0600`）。
2. Supabase `access_token` 是短时效 JWT，依赖单飞 `refresh_token` 轮转刷新；若把动态 JWT 直接静态落盘到 `taku-credentials.json`，每次刷新都要触发 Magpie Provider 重载且存在竞态过期风险。

### 2.2 架构拓扑：Broker 环回代理 + `taku-credits`

在 `taku_broker` 内新增轻量环回转发器 **`TakuProxyRelay`**（监听 `127.0.0.1:3426`）：

```mermaid
flowchart TD
    Prio["路由优先级：1) BYOK (OpenRouter/fal/自定义) > 2) 个人订阅 > 3) taku-credits"]
    Magpie["Magpie Runtime (:3425 / :3430) — provider: taku-credits"]
    Relay["taku_broker: TakuProxyRelay (:3426) — 校验本地令牌 · 拉取最新 JWT · 单飞刷新 + 401 重试"]
    Catalog["Unified Model Catalog — https://worker.taku.ai/models/v1/{responses,messages}"]
    OpenAI["Legacy OpenAI Responses — https://worker.taku.ai/openai/v1/*"]
    Claude["Legacy Anthropic Messages — https://worker.taku.ai/claude/v1/*"]
    Gemini["Legacy Gemini Native — https://worker.taku.ai/gemini/v1beta/*"]
    Decide["Jev Decision — https://worker.taku.ai/typesafe/v1/*"]

    Prio -->|"仅当选中 taku-credits"| Magpie
    Magpie -->|"Bearer / x-api-key / x-goog-api-key · http://127.0.0.1:3426/{models,gemini,decide}"| Relay
    Relay --> Catalog
    Relay --> OpenAI
    Relay --> Claude
    Relay --> Gemini
    Relay --> Decide
```

#### 上游环境常量与路由映射（已核实）
源自公开默认运行时配置与 [TakuProxyRelay.java](../system/assistant/broker/org/agentos/lab/TakuProxyRelay.java)（统一公共 AI Gateway，经鉴权与计费后转发至上游模型服务）：
- **Supabase Auth URL**：`https://auth.taku.ai`
- **Publishable Key**：见 `TakuAccountClient.DEFAULT_PUBLISHABLE_KEY`（`sb_publishable_*` 公开 Key）
- **AI Gateway Base URL**：`https://worker.taku.ai/`
  - **Unified Model Catalog（默认 Responses / Messages 入口）**：
    - `http://127.0.0.1:3426/models/v1/responses` → 统一目录模型转发至 `https://worker.taku.ai/models/v1/responses`（对旧前缀别名 `deepseek/deepseek-v4-*`、`moonshotai/kimi-k2.7-code`、`minimax/minimax-m4` 在出站前将请求体 `model` 规范化为标准 ID，并按 `body.stream` 将出站 `Accept` 头对齐为 `text/event-stream` 或 `application/json` 以避免上游将非流式 JSON 标成 SSE），Legacy-only Responses 模型（`gpt-5.6-terra`、`glm-5.2`）自动分流至 `https://worker.taku.ai/openai/v1/responses`；不兼容协议的已知模型本地立即返回 `400 unsupported_api_for_model`，触发 Magpie 自动切换协议。
    - `http://127.0.0.1:3426/models/v1/messages` → Claude 5 系列转发至 `https://worker.taku.ai/models/v1/messages`，Legacy Claude 4.x 与 `glm-5.2` 自动分流至 `https://worker.taku.ai/claude/v1/messages`；`/models/v1/messages/count_tokens` 与 `/models/v1/models` 映射至 `/claude/v1/*`。
  - **Legacy Gemini Native**：`http://127.0.0.1:3426/gemini/v1beta/*` → `https://worker.taku.ai/gemini/v1beta/models/{model}:{generateContent,streamGenerateContent}`（入站接受 `x-goog-api-key` 或 `Bearer`，出站剥离 `x-goog-api-key` 并注入 `Authorization: Bearer <taku_access_token>`；注：上游 Gemini `:countTokens` 当前固定返回 `503 provider_unavailable`）
  - **Legacy 直连兼容路由**：`http://127.0.0.1:3426/openai/v1/*` → `https://worker.taku.ai/openai/v1/*`；`http://127.0.0.1:3426/claude/v1/*` → `https://worker.taku.ai/claude/v1/*`
- **Worker Origin（Jev Decision）**：`http://127.0.0.1:3426/decide/*` → `https://worker.taku.ai/typesafe/v1/models`、`https://worker.taku.ai/typesafe/v1/systemone`（注入 `Authorization: Bearer <taku_access_token>` 并透传 `Idempotency-Key` / `X-Request-Id`）

#### 环回安全隔离与凭据投影
1. **UID 级访问控制**：参照 [adapters/magpie-runtime/magpie](../adapters/magpie-runtime/magpie#L20-L28) 对 `:3425` 的保护方式，在 `iptables` 的 `taku_ai` 链补充 `--dport 3426` 规则，仅放行 `--uid-owner 0`（root，`taku_broker`）与 `--uid-owner 1000`（system），对其余应用 UID `REJECT --reject-with tcp-reset`。
2. **本地共享密钥校验**：`TakuProxyRelay` 校验请求携带的 `TAKU_PROXY_RELAY_TOKEN`，通过后剥离本地认证头并替换为真实 `Authorization: Bearer <taku_access_token>`（详见 **2.3 令牌体系与全链路验证规范**）。
3. **Magpie Provider 幂等注册**：在生产设备上，`taku-credits` Provider 注册必须写入权威配置源 `Settings.Global`（[MagpieSettings.java](../system/assistant/broker/org/agentos/lab/MagpieSettings.java#L71-L84) 中的 `taku_system_ai_config` 仅保留 `"credentialRef": "taku-credits"`）与 `/data/local/agentos/magpie/config/magpie/taku-credentials.json`（`0600`），通过 `MagpieSettings.sync()` 增量投影至 `providers.json`（与 [MagpieDecisions.java](../system/assistant/broker/org/agentos/lab/MagpieDecisions.java#L145-L148) 的生产路径一致），**绝不重置或删除用户已有 BYOK Provider 与 `connection.json` 配置**；`http://127.0.0.1:3430/api/provider/save` 与 `/api/provider/delete`（需 `web.key` 鉴权，见 [ByokProviders.java](../system/assistant/broker/org/agentos/lab/ByokProviders.java#L245-L266)）仅用于隔离 host fixture 测试路径。

### 2.3 令牌体系与全链路验证规范

v2 集成链路横跨“本机环回 → 跨进程 IPC → 登录签发 → 上游云端服务”4 道信任边界，各层令牌必须采用 **Fail-Closed（默认拒绝）** 与最小权限验证：

| 凭据 / 边界 | 签发方 | 存储与传输载体 | 验证方 | 验证方式与核心规则 | 轮换与吊销 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **本机环回令牌** `TAKU_PROXY_RELAY_TOKEN` | `TakuAuthManager` / `taku_broker`（登录激活时） | 存 `taku-credentials.json`（`0600`）+ 投影至私有 `providers.json`；传 `Bearer` 或 `x-api-key` | `iptables` + `TakuProxyRelay`（`:3426`） | `uid 0\|1000` 过滤 + 协议白名单取头 + `MessageDigest.isEqual` 常量时间比对 | `Logout` / `expired` / 重启重连即生成新随机值并清零旧内存 |
| **跨进程 IPC 通道**（`taku_broker` ↔ `TakuAuthManager`） | Linux 内核凭证 + `org.agentos.assistant` | 抽象域 `LocalServerSocket`；内存返回短期 `access_token` | `TakuAuthManager` Socket 服务端 | `SO_PEERCRED` 校验 `uid == 0 \|\| uid == 1000`，仅吐出短期 `access_token` | 进程随生命周期回收；永不向 Broker 暴露 `refresh_token` |
| **登录期凭据**（`sb_publishable_*` / PKCE `code_verifier`） | `auth.taku.ai` 配置 + `TakuAuthManager` | `apikey` Header，内存中仅保留当前尝试的 verifier，有效期 10 分钟 | `auth.taku.ai` + `TakuAuthManager` 深链回调入口 | 校验回调 scheme/host/path、`S256` PKCE 换取、`GET /auth/v1/user` 身份复核及保存前的尝试校验 | 成功、取消、过期或被替换时清除。拒绝和换取失败时保留，详见 2.3.3 |
| **云端会话令牌** `access_token` / `refresh_token` | `auth.taku.ai`（Supabase GoTrue） | `session.enc`（`AndroidKeyStore` AES-256-GCM 密文）；出站仅走 `Authorization: Bearer <access_token>` | `worker.taku.ai` 公共 AI Gateway | 以 GoTrue `GET /auth/v1/user` 为最终权威验证源（网关辅以 15s 缓存） | 单飞提前 5min 刷新 + `401` 强制重刷；仅 `400 invalid_grant` 吊销会话 |

#### 2.3.1 本机环回令牌 `TAKU_PROXY_RELAY_TOKEN`（Magpie `:3425` → `TakuProxyRelay :3426`）
1. **生成与格式**：每次登录成功注册 `taku-credits`（或 `taku_broker` 重启解锁激活本地会话）时，由 `SecureRandom` 生成 32 字节（256-bit）密码学随机数，编码为 `taku-relay-<64位小写hex>`（对齐 [magpie](../adapters/magpie-runtime/magpie#L41-L45) 中 `web.key` 32 字节随机密钥强度），**严禁使用类似 `"taku-android"` / `"taku-system-ai"` 的静态固定字符串**。
2. **投影与内存边界**：仅通过 `credentialRef: "taku-credits"` 写入 `taku-credentials.json`（`0600`）并投影至 Magpie 私有 `providers.json`（`0600`），`Settings.Global` 严禁包含密钥明文；`TakuProxyRelay` 仅在进程内存中持有当前活跃令牌的 `byte[]` 副本。
3. **三道入站验证（Fail-Closed）**：
   - **第一道（内核网络层）**：`iptables` `taku_ai` 链限制 `-o lo -p tcp --dport 3426` 仅 `--uid-owner 0` / `--uid-owner 1000` 可达，其余应用 UID 直接 `TCP RST`。
   - **第二道（协议头提取与冲突拒绝）**：
     - `/openai/v1/*`、`/models/v1/responses` 与 `/decide/*`：**仅接受** `Authorization: Bearer <token>`（`Bearer ` 后非空、无空白/控制字符，且拒绝附带 `x-api-key` / `x-goog-api-key`）。
     - `/claude/*` 与 `/models/v1/messages*`（含 `/models/v1/messages/count_tokens`、`/models/v1/models`）：接受 `x-api-key: <token>` **或** `Authorization: Bearer <token>`（拒绝附带 `x-goog-api-key`）。
     - `/gemini/v1beta/*`（适配 Magpie Gemini 客户端行为）：接受 `x-goog-api-key: <token>` **或** `Authorization: Bearer <token>`（拒绝附带 `x-api-key`）。
     - **Fail-Closed 拒绝条件**：缺少对应认证头、格式不合法、携带跨协议认证头、或请求**同时**携带两种允许头且令牌不一致时，一律返回 `401 Unauthorized`（响应体脱敏，绝不回显请求头内容）。
   - **第三道（常量时间比对与会话门禁）**：使用 `MessageDigest.isEqual(presentedBytes, activeBytes)` 做常量时间比较；若当前未登录、未解锁或处于 `expired` 态（`activeBytes` 为空），一律拒返 `401`。
4. **出站清头与令牌注入**：入站校验通过后、转发至上游前，强制剥离全部入站认证相关头（`Authorization`、`x-api-key`、`x-goog-api-key`、`Cookie`、`Proxy-Authorization`、`User-Agent`），再按上游要求统一注入 `Authorization: Bearer <taku_access_token>` 与固定 `User-Agent: taku-os-relay/1`（防止 Cloudflare Bot 规则以 `1010` 拦截非标准客户端 UA）；`/decide/*` 同步透传 `Idempotency-Key` 与 `X-Request-Id`。
5. **即时吊销与擦除**：触发 `Logout` 或 `400 invalid_grant` 迁入 `expired` 时，先在内存中 `Arrays.fill(activeBytes, (byte) 0)` 立即令旧令牌失效，随后移除 `taku_system_ai_config` 与 `taku-credentials.json` 中的 `taku-credits` 条目并调用 `MagpieSettings.sync()` 同步擦除投影。

#### 2.3.2 跨进程本机令牌通道（`taku_broker` ↔ `org.agentos.assistant`）
- 沿用 [AccountBridge.java](../system/assistant/broker/org/agentos/lab/AccountBridge.java#L10-L33) 模式建立受控抽象域 `LocalServerSocket`，每次 `accept()` 第一时间读取内核 `client.getPeerCredentials().getUid()`（`SO_PEERCRED`），非 `uid == 0 || uid == 1000` 直接断开，且严禁在异常或调试日志打印任何 payload。
- 请求协议支持只读拉取 `getAccessToken(forceRefresh: boolean)`：正常请求按 `forceRefresh=false` 获取（内部自动判断 5 分钟 TTL 缓冲），上游返回 `401` 时携带 `forceRefresh=true` 请求 `TakuAuthManager` 触发单飞刷新。
- **最小暴露面**：跨进程响应体**只允许返回短期 `access_token`、`expiresAtMs` 与 `email`**，`refresh_token` 与 `AndroidKeyStore` 加密密钥材料永远不离开 `org.agentos.assistant` 进程边界。

#### 2.3.3 登录期签发、PKCE 与回调验签（`auth.taku.ai`）
1. **Supabase Client 凭据绑定**：所有发往 `https://auth.taku.ai/auth/v1/*` 的请求（密码登录、PKCE 换 token、`/auth/v1/user`、`token?grant_type=refresh_token`）均携带固定 `apikey`（取自 `TakuAccountClient.DEFAULT_PUBLISHABLE_KEY`，符合上游仅认可 `sb_publishable_` 前缀与标准 anon JWT 的约束）。
2. **Google OAuth PKCE 校验链（回调绑定与一次登录尝试的生命周期）**：
   - **回调地址固定**：`redirect_to` 必须**恰好**是 `taku://auth/callback`。`auth.taku.ai` 的重定向白名单只收这一个地址：换成其他 scheme/路径，或在其后附加任何 query（包括 `state`），GoTrue 都会退回 `https://taku.ai`，登录永远回不到手机。因此回调 URL 不携带本次尝试的任何信息，**不使用 `state` 参数**；绑定改由 PKCE 完成。
   - **发起阶段**：每次发起生成 32 字节随机 `code_verifier`（派生 `S256` `code_challenge`），以 10 分钟 TTL 只保存在 `TakuAuthManager` 内存中，作为**唯一的当前尝试**；再次发起即替换旧尝试（旧 verifier 作废）。
   - **深链回调校验**：严格校验 URI `scheme`/`host`/`path` 与当前尝试的回调地址一致，`code` 只从 query 读取（**拒绝 fragment `#access_token=...` 隐式流**），再以当前尝试的 `code_verifier` 调 `POST /auth/v1/token?grant_type=pkce`。只有持有该 verifier 的本机能换到会话，伪造或过期的 `code` 换取失败。
   - **生命周期**（`TakuAuthManagerTest` 第 3 节逐项覆盖）：
     - **拒绝**：回调带 `error`（用户在 Google 处返回）报 `ERR_OAUTH_CANCELLED`，但**不结束**尝试，因为任何网页或应用都能打开这个链接，拒绝无法与伪造区分；尝试继续等待真正的 `code` 或用户的取消。
     - **换取失败**：`code` 与当前 verifier 不匹配（伪造、旧尝试的、已用过的）报 `ERR_OAUTH_EXCHANGE_FAILED`，尝试保持 `oauth_pending`，真正的 `code` 仍可完成登录。
     - **取消**：`cancel_oauth` 清除 verifier，回到 `signed_out`；之后的回调报 `ERR_OAUTH_STATE_INVALID`。
     - **过期**：超过 10 分钟的回调报 `ERR_OAUTH_EXPIRED` 并回到 `signed_out`。
     - **重叠与迟到结果**：换取与 `/auth/v1/user` 校验都在锁外进行，期间用户可取消或发起新尝试。结果只在与 `store.save` **同一把锁内**确认其尝试仍是当前尝试、仍为 `oauth_pending` 且未过期时才落盘；否则以 `ERR_OAUTH_STATE_INVALID` 丢弃，不改动更新后的状态（不保存会话、不清除新尝试、不激活 `taku-credits`）。
     - **重放**：成功登录在同一事务中清除当前尝试，同一 `code` 再次回调报 `ERR_OAUTH_STATE_INVALID`；GoTrue 也只接受每个 `code` 一次。
   - **真实服务验证待完成**：以上行为已在本机环回假服务上验证；对 `auth.taku.ai` 的真实 Google 登录（含白名单地址回跳）尚未在设备上执行，完成前记为未验证。
   - **邮箱验证码**：`/auth/v1/otp`（`create_user:false`，只给已有账号发码）与 `/auth/v1/verify`（`type:"email"`）在 `TakuAuthManager` 的单线程账号工作线程上执行，绝不占用 Binder 调用线程；调用立即返回带 `emailCode.state` 的账号状态，完成情况由 `status` 报告。同一地址在发送中、校验中或发码后 60 秒内不会重发。校验期间若退出登录、改用其他邮箱发码或开始 Google 登录，旧校验结果不得保存会话或清除新的登录尝试。`emailCode` 只出现在调用方读到的状态里，不写入所有应用可读的 `Settings.Global` 投影。
3. **落盘前会话校验**：无论是 Google PKCE 还是邮箱密码登录，收到新 `Session` 后均先校验 `access_token` 为合法三段式 JWT、`sub` 与 `exp` 非空，并以该 `access_token` 调一次 `GET /auth/v1/user` 确认与 `user.id` / `email` 一致，再加密写入 `session.enc` 并激活 `taku-credits`。

#### 2.3.4 上游服务端实际验证方式与客户端 `401`/`503` 裁决规则
结合上游两个服务端仓库的现网代码，客户端必须按各自不同的鉴权语义处理响应：

1. **公共入口 `https://worker.taku.ai`（统一公共 AI Gateway 模型路由）**：
   - 所有公开模型路由（含 `/models/v1/responses`、`/models/v1/messages`、`/openai/v1/chat/completions`、`/openai/v1/responses`、`/claude/v1/messages`、`/gemini/v1beta/*`）均经 `worker.taku.ai` 入口鉴权：**仅从 `Authorization: Bearer <token>` 读取 JWT**（不认 `x-api-key` 或 `x-goog-api-key`），`TakuProxyRelay` 同时固定出站 `User-Agent: taku-os-relay/1`。
   - **验证机制**：不采用本地 JWKS 离线验签，而是经网关 15s 短缓存 + Supabase `GET /auth/v1/user` 实时向 Supabase GoTrue 校验。
   - **错误返回分化**：仅当 GoTrue 返回 `400/401/403` 且 JSON `error_code` 为 `bad_jwt`、`no_authorization`、`user_not_found`、`session_not_found`、`user_banned` 时返回 `401 Unauthorized`；若上游执行器不可达返回 **`503 Service Unavailable`**（避免将上游故障误判为客户端凭证失效）。
2. **`https://worker.taku.ai/typesafe/v1/*`（Jev Decision 路由）**：
   - 从 `Authorization` 提取 Bearer token，经两级检查并校验法律访问策略：
     1. **本地结构与过期预筛**：Base64URL 解码 JWT payload 检查 `exp`，若已过期直接返回 `401 Unauthorized`（生产环境不接受未签名开发 JWT）。
     2. **15s 内存缓存 + 单飞去重 + GoTrue 校验**：以 token 哈希查询 15 秒短期缓存并合并并发查询；未命中时调用 GoTrue `getUser(token)` 验证真实用户身份。
   - **注意差异**：该路由在 `getUser(token)` 网络超时或上游异常时同样返回 **`401 Unauthorized`**（而非 `503`）。
3. **客户端统一 `401` / `503` 处理铁律（禁止绕过刷新态直落 `expired`）**：
   - `TakuProxyRelay` 收到上游返回 `503 Service Unavailable` 时，直接按上游瞬态不可用回传，**不刷新、不掉登录**。
   - 收到 `worker.taku.ai` 返回 `401 Unauthorized` 时，**严禁直接将状态置为 `expired`**（因为可能是本地时钟微偏、服务端提前吊销 session、或网关掩盖了 GoTrue 瞬态异常）：
     1. 触发 `TakuAuthManager.getAccessToken(forceRefresh = true)`（走单飞刷新通道，仅最多重放上游请求 **1 次**，防止无限 401 循环）。
     2. **最终裁决权仅在 `auth.taku.ai` 刷新端点**：只有 `/auth/v1/token?grant_type=refresh_token` 明确返回 `400 invalid_grant` / `refresh_token_already_used` 时才迁移至 `expired`（清除 `session.enc` 与 `taku-credits`）；若刷新因无网 / 超时 / `5xx` / `429` 失败，则标记 `transientOffline = true` 并**保留会话等待重连**。

### 2.4 Coexistence & Fallback 优先级落地约束
1. **模型选择与场景绑定**：
   - 当用户已配置 BYOK 或开启个人订阅（如 `ModelConnection.java` 切换至 `openai` 模式）时，现有场景绑定与默认组优先级保持第一，界面明确提示 `Taku Credits` 仅作回退渠道。
   - 仅当某个场景未绑定更高优先级模型、或用户主动在模型组中选择 `taku-credits/*` 时，流量才经过 `:3426` 消耗 Taku Credits。
2. **存量默认模型清理**：
   - [SystemAi.kt](../system/assistant/broker/org/agentos/lab/SystemAi.kt)、`SystemAiSettings.java` 与 `MemoryGen.java` 中的历史固定模型名需逐步统一迁移至 Magpie scene binding 或下方已验证的 legacy 兼容目录 ID。

---

## 3. `worker.taku.ai` 同步模型目录与协议矩阵（已核实）

`taku-credits` Provider 向 Magpie 注册 `responses`（`http://127.0.0.1:3426/models/v1`）、`anthropic`（`http://127.0.0.1:3426/models`）、`gemini`（`http://127.0.0.1:3426/gemini/v1beta`）与 `decide`（`http://127.0.0.1:3426/decide`）四组端点，省略旧 `chat` 端点以避免 Magpie 将统一目录模型打回 legacy Chat Completions 路径。所有已放行模型均无需 `Execution Policy v3` 头，仅需 `Authorization: Bearer <taku_access_token>`。

数据来源：`taku-workers` 统一模型目录（`MODEL_CATALOG`）、`taku-ai-proxy-go` Legacy 兼容目录与 `/typesafe/v1` 决策路由，共注册 **28** 个模型（见 [TakuCreditsCatalog.java](../system/assistant/broker/org/agentos/lab/TakuCreditsCatalog.java)）。

### 3.1 注册到 `taku-credits` 的模型与协议矩阵

| 类别 / 上游路由 | 注册模型 ID | 协议与兼容说明 | 是否可用于 Codex (`wire_api=responses`) |
| :--- | :--- | :--- | :--- |
| **Unified Catalog Responses**<br>(`POST /models/v1/responses`) | `glm-5.3`、`doubao-seed-turbo`、`doubao-seed-pro`、`gpt-5.6-luna`、`gpt-5.6-sol`、`deepseek-v4-pro`、`deepseek-v4-flash`、`kimi-k2.7-code`、`minimax-m4`、`muse-ember-1.1`、`deepseek-v4-flash-fast`、`inkling-2-small`、`gpt-6-luna` | 全员原生支持 Responses API；升级注册时自动迁移已有分组及 Provider fallback 中的旧 `taku-credits/*` 成员引用（保留顺序、`:effort` 后缀、权重与规则），且 `TakuProxyRelay` 在转发前将旧前缀别名的请求体 `model` 改写为标准 ID | **是** |
| **Unified Catalog Messages**<br>(`POST /models/v1/messages`) | `claude-opus-5`、`claude-sonnet-5`、`claude-haiku-5.5` | 必须走 `/models/v1/messages`（统一目录计费，不可回退 `/claude/v1/messages`）；Magpie 对非 Anthropic 客户端自动翻译 | 经 Magpie 翻译可用（原生 Messages） |
| **Legacy Responses**<br>(`POST /openai/v1/responses`) | `gpt-5.6-terra`、`glm-5.2` | `TakuProxyRelay` 在 `/models/v1/responses` 自动分流至 `/openai/v1/responses`；`glm-5.2` 在 `/models/v1/messages` 同步分流至 `/claude/v1/messages` | **是** |
| **Legacy Claude Messages**<br>(`POST /claude/v1/messages`) | `claude-opus-4-8`、`claude-opus-4-7`、`claude-opus-4-6`、`claude-sonnet-4-6`、`claude-opus-4-5-20251101`、`claude-sonnet-4-5-20250929`、`claude-haiku-4-5-20251001` | `TakuProxyRelay` 在 `/models/v1/messages` 自动分流至 `/claude/v1/messages`；Claude 4.5 必须使用带日期的精确 ID | 经 Magpie 翻译可用（原生 Messages） |
| **Legacy Gemini Native**<br>(`POST /gemini/v1beta/models/{model}:{action}`) | `gemini-3.1-pro-preview`、`gemini-3.5-flash` | 仅支持 Gemini 原生协议；若 Magpie 先探测 Responses/Messages，Relay 本地秒返 `400 unsupported_api_for_model` 触发 Magpie 记住并直切 Gemini 协议 | 经 Magpie 翻译可用（原生 Gemini） |
| **TypeSafe Decision (Jev)**<br>(`GET /typesafe/v1/models`, `POST /typesafe/v1/systemone`) | `jev-latest` | Magpie 将其暴露为决策模型 `taku-credits/jev-latest`（`kind: "decision"`），不会混入对话模型列表 | 不适用（仅 Jev 决策路由） |

### 3.2 明确不注册的模型
- `gpt-5.5`（上游 legacy 路径缺少零售定价条目，会回退至 `uniapi_fallback` 高价兜底；已有分组中的 `taku-credits/gpt-5.5` 在注册时自动迁移至 `taku-credits/gpt-5.6-luna`）
- `gpt-6.1-sol`（后端 `PENDING_MODEL_INTEGRATIONS`，调用必返 `model_unavailable`）
- `glm-latest`（需 Execution Policy v3，无策略头必被拒）
- 不带日期的旧写法 `claude-opus-4-5`、`claude-sonnet-4-5`（后端精确匹配拒绝，已修正为 `claude-opus-4-5-20251101` / `claude-sonnet-4-5-20250929`）

---

## 4. `TakuAuthManager` 持久化、加密与防掉登录设计

### 4.1 硬件级密钥封装与 CE 存储边界（对标 `JevCredentialStore.java`）

放弃 [SkillCredentials.java](../system/assistant/broker/org/agentos/lab/SkillCredentials.java) 的 `/data/local/agentos/private/` 明文文件做法，复用 [org.agentos.assistant](../system/assistant/AndroidManifest.xml)（`sharedUserId="android.uid.system"`、`allowBackup="false"`）内 [JevCredentialStore.java](../system/assistant/src/org/agentos/assistant/JevCredentialStore.java) 已验证的持久化规范：

1. **AndroidKeyStore AES-256-GCM**：
   - Master Key 存放在硬件 Keystore（不可导出），每次写入生成 12-byte 随机 IV 并拼接 128-bit GCM Tag。
   - **禁止使用 `setUnlockedDeviceRequired(true)` 导致锁屏无法后台刷新**：语义对齐 iOS `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`——只要首次解锁过（`USER_UNLOCKED`），即使随后息屏锁屏，`TakuProxyRelay` 的后台任务仍可在需要时解密使用会话。
2. **CE 存储 + `USER_UNLOCKED` 门禁**：
   - 密文固定落盘在 `org.agentos.assistant` 的 CE 私有目录（如 `files/taku_account/session.enc`）。
   - 系统冷启动未解锁前（`BOOT_COMPLETED` 早于 `USER_UNLOCKED`），状态机处于 `locked_boot`，**严格禁止尝试解密或暴露会话**；待 `MatterReceiver` 收到 `Intent.ACTION_USER_UNLOCKED` 后再解封 `session.enc` 并向 Magpie 同步注册 `taku-credits`。
3. **原子落盘与内存清理**：
   - 先写 `.tmp`（模式 `0600`）-> `FileDescriptor.sync()`（`fsync`）-> 原子重命名替换 `session.enc`；解密明文 `byte[]` 与临时 `refresh_token` 缓冲在使用完毕后立刻 `Arrays.fill(..., (byte) 0)` 清零。
4. **跨进程访问限制**：
   - `taku_broker` 不直接持久化 Taku 令牌；仅通过受 UID 限制（`uid 0 | 1000`）的本地 socket（复用 [AgentAccount.java](../system/assistant/broker/org/agentos/lab/AgentAccount.java) / `AccountBridge.java` 同款通道）按需向 `TakuAuthManager` 拉取当前短期 `access_token`。

### 4.2 严禁在瞬态故障下丢登录（解决 `taku-auth` 原型缺陷）

调研发现桌面端 `taku/packages/taku-auth/src/session-manager.ts` 在刷新失败或网络异常时会统一返回 `null`，若直接照搬到手机端，会导致地铁弱网或 Supabase 抖动后整机直接掉登。`taku-os` v2 强制区分两类错误语义：

1. **单飞并发锁（Single-Flight Refresh）**：
   - 仅 `TakuAuthManager` 拥有刷新权限；`TakuProxyRelay` 遇过期（提前 5 分钟缓冲）或上游 `401` 时均调用同一个 `refreshInFlight` `CompletableFuture`，防止并发消费一次性 `refresh_token` 引发误踢。
2. **错误分级处理**：
   - **瞬态错误（DNS 失败、超时、无网、HTTP `5xx`、HTTP `429`）**：**绝不清空 `session.enc`、绝不注销 `taku-credits` Provider**！保留当前 `refresh_token` 与账号展示（UI 标注“网络异常，待重试”），并在下一次请求触发、用户点击刷新或监听到网络恢复时自动重放刷新。
   - **永久失效（HTTP `400 invalid_grant` / `refresh_token_already_used`）**：确认令牌已被服务端吊销，执行确定性退场：擦除 `session.enc`、从 Magpie 注销 `taku-credits` Provider、UI 迁移到 `expired`（`凭证失效需重登`），提示用户一键重登。

---

## 5. 状态机形式化验证（TLA+ / TLC & Statechart）

状态机覆盖 6 个显示状态与核心登录/刷新/失效迁移边（`CancelOAuth` 取消回边在视觉渲染中简化，以保持主路径清晰）。

### 已验证成立的 7 条安全不变量（All Rules Hold）
1. `TypeOK`：状态集合与布尔标志始终处于合法域内。
2. `NoDecryptBeforeUserUnlocked`：`userUnlocked = FALSE` 时必为 `locked_boot` 且 `providerRegistered = FALSE`（FBE 未解锁绝不解封或暴露）。
3. `ProviderRequiresActiveSession`：`providerRegistered = TRUE` 时必处于 `signed_in` 或 `refreshing`、已解锁且持有刷新令牌。反向不成立：登录在会话落盘后即返回，注册在后台完成，因此 `signed_in` 而 `providerRegistered = FALSE` 是合法状态（Broker 确认前或不可用时）。
4. `TransientErrorNeverDropsSession`：发生离线或 `5xx` 瞬态错误后，`refresh_token` 与 `taku-credits` 注册状态绝不丢失。
5. `LogoutLeavesNoCredential`：登出及未登录态下，`providerRegistered`、`refreshTokenStored` 与 `transientOffline` 全清零。
6. `ExpiredDisablesProvider`：进入 `expired`（`400 invalid_grant`）时同步清除残留刷新令牌并注销 `taku-credits`。
7. `NoDeadlock`：全状态空间无死锁。

```mermaid
---
title: "Taku Account v2 认证与 Magpie Provider 状态机"
---
stateDiagram-v2
  state "Legend" as legend {
    lg0: 初始化与未登录
    lg1: 登录授权
    lg2: 已登录就绪
    lg3: 单飞刷新
    lg4: 凭证失效
  }
  class lg0 tan
  class lg1 blue
  class lg2 teal
  class lg3 yellow
  class lg4 orange
  s0: 重启待解锁
  s1: 未登录
  s2: 单飞刷新令牌中
  s3: 已登录 taku-credits 后台注册
  s4: 凭证失效需重登
  s5: Google 授权中
  [*] --> s0
  s0 --> s1: 解锁无本地会话
  s0 --> s2: 解锁且令牌过期需续期
  s0 --> s3: 解锁解密会话并注册 Provider
  s1 --> s3: 邮箱密码登录
  s1 --> s5: Google PKCE 登录
  s2 --> s3: 刷新成功更新密文 or 离线或 5xx 保留会话等待重试
  s2 --> s4: 400 invalid_grant 注销 Provider
  s3 --> s1: 登出清密文并注销 Provider
  s3 --> s2: 临期 5 分钟或遇 401
  s4 --> s1: 点击重新登录
  s5 --> s3: 回调验签写 Keystore
  class s0 tan
  class s1 tan
  class s2 yellow
  class s3 teal
  class s4 orange
  class s5 blue
```

---

## 6. 极简 UI 交互设计（`3. A+`）

入口位于 [system-ai.tsx](../system/agent-app/src/app/system-ai.tsx) 的「**Taku Credits**」（及原生兜底 [SystemAiActivity.kt](../system/assistant/src/org/agentos/assistant/SystemAiActivity.kt)），遵循 Taku Mobile Design System v0.8（无阴影 6dp 圆角 `Ink / Neutral` 按钮、无冗余说明文字）：

- **未登录态（Login-Only）**：
  - 主按钮（Ink `#1B1B1B`）：**使用 Google 登录**（拉起系统浏览器 Custom Tabs + PKCE，回调至本地应用深链完成交换）。
  - 次按钮（Neutral）：**使用邮箱登录**（展开邮箱 + 密码输入与 Ink **登录** 按钮，提交 Supabase `grant_type=password`；展开态下 **使用 Google 登录** 降级为 Neutral）。
  - 无注册入口、无忘记密码流程、无解释性段落。
- **已登录态**：
  - 展示已登录 **Email**、当前 **Taku Credits 余额**与状态圆点（`已启用` / `离线，联网后自动重试` / `同步中`）。
  - 操作按钮：**刷新**、**退出登录**（清空 Keystore `session.enc` + 注销 `taku-credits`，绝不触碰 BYOK 或订阅）。
- **失效态（`expired`）**：
  - 显示“登录已过期”与 Ink **重新登录** 按钮。

---

## 7. On-Device Agent 对等契约（遵循 `taku-os/AGENTS.md`）

依据仓库根目录 [AGENTS.md](../AGENTS.md)，系统级设定的全部状态发现与操作必须向机上 Agent 开放，与 GUI 共享同一份权威校验逻辑与数据源，**禁止以“防普通应用”为由阻断 Agent**。

### 7.1 非敏感状态可发现性（`Settings.Global`）
- Taku 账号仅将**非敏感状态摘要**投影至 `Settings.Global`（例如 `taku_account_state` JSON：`{"authState":"signed_in","email":"...","providerRegistered":true,"transientOffline":false,"creditsUpdatedAt":...}`）与 `taku_magpie_providers`（仅含 `taku-credits` 元数据及 `credentialRef`，无任何 JWT/密码）。
- Keystore 中的 `session.enc`、`access_token`、`refresh_token` 密码文本**永远不写入** Settings、属性或 `logcat`。

### 7.2 机上 Agent 接口（`AgentOpenAccessProvider` + CLI / `cmd` 封装）
通过 [AgentOpenAccessProvider.java](../system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java)（`content://org.agentos.assistant.open-access`）暴露 7 个权威操作（与 UI 共用 `TakuAuthManager` 同一套校验与状态机）。GUI 只有一个入口：React Native `Taku AI` 页的「账号与模型服务」子页（`/system-ai?section=account`）中的 Taku Credits 卡片，经 `AgentGatewayProvider` 的 `takuAccount*` 动作调用同一个 `TakuAuthManager`；密码经原生 `SecretField` 以文件描述符送达，不经过 JavaScript。

登录（`login_password`、`login_oauth_start`）与登出会改变本机消耗哪个账号的 Credits，因此与 `jev/connect` 一样只对可信调用方（root / system / shell / 平台签名）开放，与应用权限中心的授权无关。

| 操作名 | 参数 | 返回 / 行为 | 错误码 |
| :--- | :--- | :--- | :--- |
| `taku_account_status` | 无 | 返回 `authState`、`email`、`providerRegistered`、`transientOffline`、`creditsBalance`、会话代次 `relayGeneration`、余额刷新进度 `balanceRefresh`（`state`：`idle` / `pending` / `failed`，`error`）及与 BYOK/订阅的相对优先级；**脱敏返回，不含 Token** | 仅下述 Provider 错误码 |
| `taku_account_login_password` | `email`、`password`（或 shell/root 的 `passwordFile`，仅接受 ≤4096 字节的普通文件） | 触发校验并登录、写 Keystore 后立即返回；注册 `taku-credits` 与首次余额在后台完成，以 `taku_account_status` 为准 | `PERMISSION_DENIED`、`ERR_USER_LOCKED`、`ERR_INVALID_ARGUMENT`、`ERR_INVALID_CREDENTIALS`、`ERR_TRANSIENT_OFFLINE` |
| `taku_account_login_oauth_start` | 可选 `redirect_uri`、`launchBrowser` | 生成并启动 Google PKCE 授权 URL（供机上 Agent 或用户接管浏览器完成最后 OAuth 授权同意） | `PERMISSION_DENIED`、`ERR_USER_LOCKED`、`ERR_ALREADY_SIGNED_IN` |
| `taku_account_cancel_oauth` | 无 | 取消待完成的 Google 登录（`oauth_pending` → `signed_out`） | `ERR_USER_LOCKED` |
| `taku_account_refresh` | 无 | 把余额刷新（含单飞令牌健康检查）放到后台后立即返回，`balanceRefresh.state` 为 `pending`；记下返回的 `relayGeneration`，在其不变的前提下轮询 `taku_account_status` 至 `idle`（余额已更新）或 `failed`（见 `error`，保留上次余额），会话变化时立即停止等待（见下）。重复调用合并为至多一次待执行请求；期间登出或换了账号则作废，不影响新账号 | `ERR_USER_LOCKED`、`ERR_NOT_SIGNED_IN`、`ERR_TOKEN_EXPIRED`；`balanceRefresh.error`：`ERR_TRANSIENT_OFFLINE` |
| `taku_account_logout` | 无 | 清除 Keystore `session.enc`、注销 `taku-credits` Provider、置空状态 | `PERMISSION_DENIED`、`ERR_USER_LOCKED` |
| `taku_account_clear_expired` | 无 | 确认过期提示（`expired` → `signed_out`），以便重新登录 | `ERR_USER_LOCKED` |

以上操作都可能先被 Provider 拒绝：调用方或 Assistant 不属于 Android 主用户时返回 `USER_UNAVAILABLE`，主用户未解锁时返回 `USER_LOCKED`。这两项在权限检查之后、进入 `TakuAuthManager` 之前判定，不带 `ERR_` 前缀；`ERR_USER_LOCKED` 由 `TakuAuthManager` 在会话尚无法读取时返回，`taku_account_status` 遇到这种情况则返回 `authState: "locked_boot"`。

`relayGeneration` 标识一次登录会话：每次登录都换新值（同一账号重新登录也换），令牌刷新时不变，没有会话时为 `null`。`taku_account_refresh` 之后每次轮询都要先拿它与刷新返回的值比对，再看 `balanceRefresh`；值已变化，或 `authState` 为 `signed_out` / `expired` 时立即停止等待。此时原刷新已作废，看到的 `idle` 和余额属于新状态，不是原账号的刷新结果。

`taku-credits` 在 Broker 中的注册由 `TakuAuthManager` 按当前状态对齐：登录、登出、过期与首次解锁都会标记待同步；Broker 不可用时登出仍立即生效，注销在下次解锁或 Broker 每分钟拉起观察服务时重试。登录在会话落盘后立即返回，注册与首次余额查询在后台各自进行；首次余额与 `taku_account_refresh` 共用一个后台队列，至多一次执行、一次待执行，待执行者开始时才读取当前会话；GUI 的 `takuAccountRefresh` 等余额返回后才应答，期间会话已结束则报 `ERR_SESSION_REPLACED`、`ERR_NOT_SIGNED_IN` 或 `ERR_TOKEN_EXPIRED`；期间登出或换账号时，旧会话的在途结果一律丢弃，Broker 最终只对齐当前状态。一次在新登录之后才返回 `invalid_grant` 的旧刷新不会删除新会话或注销 Provider。

### 7.3 预置文档与隔离模拟器验证要求
1. **预置 Agent 文档同步**：随改动同步更新系统预置 Agent 文档，记录上述 7 个接口的真实调用格式、参数、错误码，并如实注明 *Google OAuth 同意页面依赖交互式浏览器完成外部身份授权*，而状态查询、邮箱密码登录、刷新与登出均具备 100% 机上对等能力。
2. **隔离模拟器验收**：功能落地时必须在隔离 ARM64 模拟器实机核对：
   - GUI 登录后 via `settings` / `content` 读取到完全一致的 `signed_in` 与 `taku_magpie_providers` 状态；
   - 通过 Agent CLI 执行 `login_password` / `refresh` / `logout` 后 GUI 实时同步变化；
   - 验证 `logcat`、`/data/local/agentos/private/` 与 `Settings.Global` 中**零明文 Token**；
   - 验证断网重试不掉登录、存在 BYOK 时优先走 BYOK 不切到 `taku-credits`。

---

## 8. 两阶段落地与验收清单

### Phase 1：核心认证 + `taku-credits` Provider + 极简登录 UI
1. **服务端运维确认**：确认 Supabase（`https://auth.taku.ai`）关闭 `Single session per user`。
2. **Android Keystore 认证核心（`org.agentos.assistant`）**：实现 `TakuAuthManager` 与 AES-GCM `session.enc` 存储、`MatterReceiver` 监听 `USER_UNLOCKED` 解封、单飞刷新与瞬态错误保留策略。
3. **Broker 环回代理（`taku_broker`）**：实现 `TakuProxyRelay`（`127.0.0.1:3426`）、扩展 `taku_ai` iptables UID 白名单、`TAKU_PROXY_RELAY_TOKEN` 校验与 `SO_PEERCRED` IPC，完成 `/openai/v1/*`、`/claude/v1/*`、`/models/v1/*` 至公共 AI Gateway `https://worker.taku.ai` 及 `/decide/*` 至 `https://worker.taku.ai/typesafe/v1/*` 转发。
4. **Magpie 增量注册与极简 UI**：仅注册表 3.1 核准的 `LegacyRequestIDs` 兼容模型；在 `Taku AI` 服务商页落地严格登录态（Google PKCE + 邮箱密码 + 刷新/登出，零注册零忘记密码，符合 Taku Mobile DS v0.8）。
5. **Agent 契约落地与文档更新**：接入 `AgentOpenAccessProvider` 7 个操作，更新预置 Agent 文档，完成隔离模拟器双路径一致性验证。

### Phase 2：健壮性增强与存量债务清理
1. **存量硬编码清理**：替换 [SystemAi.kt](../system/assistant/broker/org/agentos/lab/SystemAi.kt) 第 424 行、`SystemAiSettings.java` 与 `MemoryGen.java` 中的旧硬编码模型字串，统一收敛到 Magpie scene bindings 与 3.1 合法目录 ID。
2. **网络恢复自动重刷与优先级回归测试**：监听 `CONNECTIVITY_CHANGE` 自动重放 `transientOffline` 挂起刷新，并补齐「BYOK / ChatGPT 订阅优先于 `taku-credits`」及「断网不掉登 vs `invalid_grant` 退场」集成测试。
