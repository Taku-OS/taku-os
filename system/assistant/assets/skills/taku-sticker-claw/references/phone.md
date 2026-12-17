# Android 本地接口

系统服务仅对受信调用者开放，脚本不联网。WhatsApp 目录授权可随时在「贴纸素材授权」撤销。每个查询最多 32 个文件，单个原文件 8 MiB，合计 24 MiB，最近模式与显式时间模式二选一。

    P=content://org.agentos.assistant.stickers
    content query --user 0 --uri "$P/media?kind=stickers&recent=32"
    content query --user 0 --uri "$P/media?kind=stickers&latest=12"
    content query --user 0 --uri "$P/media?kind=images&from=$FROM_MS&before=$BEFORE_MS"
    content read --user 0 --uri "$P/png/$HANDLE" > "$PRIVATE_OUTPUT"

首选 collect.sh 或 recent.sh，它们处理查询、错误和文件校验。系统只提供 handle、modified_ms、source_bytes、source_sha256 与 extension。不提供联系人、发送者、消息时间或频率。授权目录只包括直接子文件和 Sent。句柄限同一调用者，最长 10 分钟，过期可重新查询同一范围。撤销授权立即生效。输出为 512×512 透明 PNG，动画取代表帧。候选目录的 candidates.tsv 依次为序号、文件修改毫秒、源文件 SHA-256、输出 PNG SHA-256、格式和源文件大小。只清理本次任务的无关候选，保留用户原件和待用工作区。

- NO_MATCH 表示本窗口无项。NARROW_TIME_RANGE 表示范围太大，需要缩小查询。
- USER_FOLDER_GRANT_REQUIRED 需要用户授予指定目录权限。STICKER_APP_UNAVAILABLE、PROVIDER_UNAVAILABLE、PROVIDER_CALL_DENIED、PROVIDER_TRANSACTION_FAILED 表示系统调用受阻。不要让用户重复授权或改用调试权限，可以接收用户明确选择的附件。
- 贴纸素材授权应用从版本码 4 起在后台读取和解码，单次任务限时 25 秒。仍通过上述系统接口取结果。QUERY_BUSY、RENDER_BUSY 或 MEDIA_TIMEOUT 时保留当前选择，等原任务结束后再查同一范围。用户取消或撤销授权后停止读取。
- HANDLE_EXPIRED 表示句柄失效。DECODE_FAILED、NOT_PNG、TRUNCATED_PNG 或 IMAGE_CHANGED 时停止使用该候选。不能把截图当成原图。
- BAD_RECEIPT_MAP、INCOMPLETE_RECEIPTS、RECEIPT_CONFLICT 要求核对真实回执。MODEL_NOT_READY 或 AMBIGUOUS_MODEL 需要核实下载目录和实际下载结果。不能随意改名、跳过缺失项或再次付费。

本地网页导出由 export.sh 调用。只导出工作区内校验过的 game.html。ID 是新建的 16 位小写十六进制标识，保存在 export.id。目录参数仅为 claw. 加八位随机字符，SHA 是 artifact.sha256 中的小写摘要。

    A=content://org.agentos.assistant.claw
    content call --user 0 --uri "$A" --method export --arg "$ID" --extra "folder:s:$FOLDER_NAME" --extra "sha256:s:$SHA"
    content query --user 0 --uri "$A/status/$ID"

pending 表示处理中。ready 时核对实际文件名、media_id、字节数和 SHA 后再打开。failed 时检查返回的错误原因，包括 INVALID_HTML、SIZE_LIMIT、TIMEOUT、SAVE_FAILED。EXPORT_STATUS_TIMEOUT 后可再次运行 export.sh 只查询同一 ID。EXPORT_MISMATCH 或 OUTPUT_CHANGED 时禁止打开不一致的文件。不要直接修改媒体库、绕开系统保护或删除其他下载。

## 娃娃机灵动岛

生成和发布沿用手机灵动岛开关。用 `cmd statusbar island list` 找到 claw-model 或 claw-share 项，再用 `cmd statusbar island get '通知键'` 查看当前卡片，用 `cmd statusbar island tap '通知键'` 执行对应的轻触。生成时按已核验的公仔图、已受理的建模任务和已下载的模型计数，进度环统计已完成的图片与模型文件，含缓存。上传进度按当前阶段成功的文件数计算，部署及访客验证没有上游百分比。灵动岛关闭或不可用时仍可在游戏内查看发布进度。

仅已授权并验签的娃娃机客户端上报发布状态。访客校验通过后，前台进入 WhatsApp，后台点「点此分享」回到原账号的作品，由用户选择收件人。不会自动发送消息。可用 `content call --uri content://ai.taku.lab.claw.works --method list` 查看作品及状态。无账号或无权限时先恢复原账号和应用权限，不重做发布。

受信的系统生成任务通过 `content call --uri content://org.agentos.assistant.claw --method modelProgress --arg 'RUN:F:S:M:N'` 更新展示，RUN 是八位小写十六进制任务标识，F 为图数，S 为已提交数，M 为模型数，0 ≤ M ≤ S ≤ F ≤ N ≤ 8，N 至少是 1。任务中断使用 `RUN:clear` 清除。此接口只镜像计数，不会实际生成、授权或发布。不要用它模拟用户任务进度。无效计数返回 INVALID_MODEL_PROGRESS 或 INVALID_MODEL_COUNTS。

## 手机创作和版本绑定

有新增付费项时，原生确认通过后、发出第一笔请求前，系统按当前登录身份读取与设置界面相同的可用积分。最低建模额度为本轮新增模型数 × 108 Credits，另有按实际计价的公仔图和可能由同一余额支付的对话费用。该检查不预留额度。若余额低于最低建模额度（INSUFFICIENT_CREDITS），或无法核实（BALANCE_UNAVAILABLE），本次不发出新的付费请求。历史受理编号的免费取回不依赖此预检。主模型自身若返回 402，当前回合可能在写入完整任务表前终止，不能据此认为从未受理。保留原工作区、原图、公仔图和本轮回执。核对时使用原 workspace 与 jobId，不依据提交顺序推算编号。混合回执不可跳过原生确认，恢复卡明确新增 0 张和 0 个模型时只取回已核验任务。部分完成仍为 blocked，不能视为 finish，也不可重发已拒绝或结果未知的请求。

在 work 下调用脚本。from-chat.sh 默认按最近使用取最多 8 张不同原图并新建 all 批次。显式 reuse 返回 NEW_SELECTION_REQUIRES_REMAKE，不主动改为付费请求。game.sh prepare 与 select.sh --game 从已核实的图片新建 all 批次，REMAKE_REQUIRED 时停止，不回退到旧模型。from-chat.sh resume 恢复指定工作区，from-chat.sh all|models 加原工作区路径才从旧选图另建批次。claw_start 只接收 workspace，claw_status 接收 workspace、jobId 和必填 wait_seconds（0 到 45 的整数），均由原生工具核实身份。开始授权不包含公开权限。status 只读，不能授权或重新提交。running.retrying 中的 index、reason、after_seconds、extension 分别为模型序号、等待原因、退避秒数和额外尝试次数。系统只在受理回执、任务 UUID 和当前账号一致时调用免费的 /download。正常等待窗口结束后按 15、30、60 秒退避最多再取三次。持续轮询同一任务即可。paused + DOWNLOAD_RETRY_LIMIT 停止自动续取。受理未知、回执冲突、取消或换号不得自动重投。

新确认的模型占用名额直到本项 GLB 已核验。原有待取任务先排队，下载等待期间继续出图。claw_status 的 issues 在建模返回 400 时可含 phase=rodin、httpStatus=400 及 reason，list_receipts 可含 rodinReason。上传前核对暂存 PNG 数据块、CRC、压缩数据及扫描行。INVALID_FIGURE_DATA 表示本机检查失败，该项未发建模请求。仅首次本地单图损坏或严格匹配 IMAGE 的单图错误码可隔离该项。INCOMPLETE 提示上游报告数据不完整，UNSPECIFIED 表示原因未知，两者都停止新增付费。CAPACITY、CREDIT、REQUEST、AMBIGUOUS 分别提示容量、额度、请求参数或结果不明。遇到这些提示、第二次 400 或下载状态不明时停止后续付费，继续处理已受理的免费取回。NOT_STARTED 表示本轮未开始该步骤，不能据此授权新扣费。任何 400 都不能自动重投。

## 仅自由创作和已有自编项目

以下 web.sh 专用于自编游戏。经典 Claw Club 直接按主流程执行 from-chat.sh finish。

### Draft and recovery on the phone

Run each command with `sh "$S/web.sh"` using the installed scripts directory from SKILL.md. Substitute the actual absolute paths again in every shell. Keep all IDs, paths and diagnostics local. No command below submits a model request.

- `prepare WORKSPACE JOB PROJECT` checks the original jobId against the workspace and current owner. It returns project, draft (for screenshots and scratch files), source (CODE, initially empty) and files (committed names and byte counts). Run it once before starting generation. Repeat with identical arguments to resume without erasing work. Never start a new batch to repair a file.
- `write CODE NAME` replaces just one of index.html, game.js or style.css. Feed the complete UTF-8 source on stdin through a quoted here-document. Put CLAW_END alone on a fresh line immediately before the closing delimiter. That marker is stripped. Expect file and bytes. On INCOMPLETE_SOURCE, EMPTY_SOURCE or INVALID_SOURCE, correct and retry just this file. On SOURCE_WRITE_FAILED, check the writable location and free space without deleting user data. For DRAFT_REQUIRED or BAD_WORKSPACE, check the actual path with prepare. JOB_MISMATCH, DRAFT_MISMATCH, ACCOUNT_CHANGED and UNSAFE_FILE require checking the original task and paths. Do not transplant files between batches.
- `check-source CODE` validates the entry and dependencies while generation runs. MISSING_ENTRY, GAME_JS_REQUIRED and STYLE_CSS_REQUIRED mean write the missing file or correct its reference. MODULE_REQUIRED and CLAW_LOADER_REQUIRED mean fix the module script and the two local imports. Keep the combined source below 2 MiB including room for the manifest. SOURCE_TOO_LARGE means reduce source, never omit assets. After sourceReady=true, wait for this job to finish, save, and actually play the game.
- `deliver PROJECT REV` reads the latest cached test from the isolated host before requesting delivery. Run miss, reset or double-tap tests **before** the final successful capture. Every preview reloads the game. End with a fresh plan that moves the claw, drops it and shows a won sticker, all in one run. Check the JPEG against the matching original. Use one string per console.info at real transitions, in order, e.g. `claw:ready:8`, `claw:move`, `claw:drop`, `claw:win:3` for eight loaded pairs and a win of item three. Use actual counts and IDs, never hard-code those examples. Keep logs short and within the first 24 entries.
- On EVIDENCE_UNAVAILABLE, PREVIEW_MISMATCH or TOUCH_PREVIEW_REQUIRED, check history and rerun the gesture plan on the exact saved revision. For CLAW_MODELS_NOT_READY check the loader, full pair count and preview errors. On GAMEPLAY_PREVIEW_REQUIRED inspect the latest logs, aim and timing. A miss alone cannot complete the final test. Fix code if needed, save against the current revision, then retest. Do not issue a receipt for an unverified game. Only a successful deliver command returns the final Chat receipt. No second user prompt is needed for these repairs.

### 同版交付和分享

web.sh save 工作区 项目 NEW或当前版本 源码目录，只接收 index.html 和可选的 game.js、style.css。模型单个上限 15 MiB，PNG 单个 4 MiB，合计 96 MiB，项目按摘要去重后 256 MiB。web.sh edit 项目 版本 新目录只取回源码，返回原 workspace。web.sh deliver 项目 版本复核绑定并交付已测试版本。web.sh receipt 项目 版本核对当前账号和本地回执。交付成功后受信脚本调用 bindWeb 绑定当前账号，Chat 点击时预装的预览应用通过 webAccess 只读检查这份回执是否仍可打开。web.sh share 项目 版本校验已交付回执，从隔离预览取回原版本再交给已验签的 ClawLab v5 及以上。只有系统受信调用者能调用 previewWeb，参数是包摘要与 owner、port、channel，由脚本生成。普通网页不能发起此操作。旧模板的 export.sh 不适用于网页作品。

用户也可在预览栏点 Share。系统预览应用用已绑定的项目和版本调用 content://org.agentos.assistant.claw 的 shareWeb，参数 project@revision，无 extras。仅来自该系统应用同用户 UID 的请求可用。Assistant 从只读版本重新生成相同归档，校验完再移交 ClawLab v6。OK 表示已移交，公开和发送均须另行确认。ACCOUNT_CHANGED 需回原账号，UNTRUSTED 需匹配客户端，PERMISSION_REQUIRED 需本人决定是否授权，BUSY 等本次移交完成，UNAVAILABLE 保留本地作品。Agent 用 web.sh share 走已有审核入口，不模拟用户点击。打包时只简化新模型的访客副本，保留所有历史链接及其原文件。如果增加新文件超过站点配额则停止该次更新，不清理历史或自动换站。

MODEL_NOT_READY 先查同一任务。COMPACT_CHANGED、SNAPSHOT_CHANGED、UNBOUND_CLAW_VERSION 需核对原文件或版本，禁止拼配。UNSUPPORTED_SOURCE_FILE 只保留允许的源码。REVISION_CONFLICT 重新检查当前版本，NOT_DELIVERED 和 TOUCH_PREVIEW_REQUIRED 需实际预览验证。站点包和历史作品受服务配额约束，超限保留本地版本，不删除旧作品。
