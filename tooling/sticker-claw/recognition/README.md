# 从 WhatsApp 最近使用面板找回贴纸原图

选择顺序取自当前 WhatsApp 账号的「最近使用」面板，最多八种。这个顺序不能用来推断某个会话的发送次数。目录修改时间只用于缩小原图候选范围，标签、文件名、发送人和聊天文字都不参与匹配。识别器不访问网络，也不负责生成、计费或发布。

## 手机上如何调用

1. 在当前 Agent 会话用 `taku_phone.request_apps` 申请 `com.whatsapp`，用 `open_app` 和 `observe_background` 确认打开的是同一个工作屏。测试只进入「Message yourself」自聊。无须发送或转发任何消息。
2. 在输入框旁打开表情菜单，切到贴纸，点时钟图标切至最近使用，回到顶部。确认首格是创建贴纸的加号，当前面板有足够空间显示两排完整贴纸。不要点贴纸本身。
3. 保持这块工作屏由当前会话控制，运行预装技能的 `sh scripts/from-chat.sh`。它会从 Assistant APK 调用 `org.agentos.assistant.StickerRecents`，无需附图、传路径或指定人物。初次没有媒体权限时，让本人在「贴纸素材授权」点「选择贴纸目录」，在系统文件选择器中确认 WhatsApp Stickers 并允许。回到同一工作屏再次检查最近面板，再运行。选图结束即可释放工作屏。
4. 贴纸目录授权只读、可撤销，保留到本人撤销或系统清除授权为止。入口为 `ai.taku.lab.stickermedia/.GrantActivity`，可在「贴纸素材授权」点「撤销贴纸授权」。只允许主存储的 `Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers` 及其 Sent 子目录。不要选择父目录或授权聊天图片。该目录可能含来自不同聊天的贴纸。
5. 若只验证选图，可在同一受信 Agent 的工作目录执行下列命令。Agent 自动提供当前会话的 CODEX_THREAD_ID，不能通过手填其他线程 ID 代替授权。

```sh
S=/data/local/agentos/home/.codex/skills/taku-sticker-claw/scripts
umask 077
. "$S/runtime.sh"
claw_runtime StickerRecents
```

成功时标准输出仅有新建的私有 `/data/local/agentos/work/wa.XXXXXXXX` 目录。按面板次序生成 `1.png` 至 `N.png`，N 为 1–8。每张都是从授权原件渲染的 512 × 512 PNG。selection.tsv 每行依次为从 1 开始的编号、原文件 SHA-256、PNG SHA-256，字段由制表符分隔。ClawJobs 再次核对 PNG 文件摘要。工作屏截图、候选目录列表及聊天内容不写入这些文件。

## 版本与边界

- Assistant 需要向受信调用者提供 `workspaces/list`、`workspaces/inspectUi` 和 `workspaces/frame`，并在每次读取时验证工作屏权限。不支持 frame 的旧版系统 会返回 `UNKNOWN_WORKSPACE_ACTION` 并停止。识别器不会改用原始镜像套接字、前台截屏或其他会话。只接收同一线程、屏幕分配、代次、控制版本及 WhatsApp 窗口。超过 256 KiB 的工作屏响应仅允许跟随同一 Provider 生成的一次性 result URI。
- 版本码 3 及以上的媒体授权 APK 配合对应的 Assistant Provider 支持 `kind=stickers&recent=32`。读取最新 32 个文件，不受一小时窗口限制。仅旧 Provider 显式报告不支持时兼容 `latest=32`，后者受一小时限制。权限失败不会触发兼容回退。每个原件最多 8 MiB，合计最多 24 MiB。WebP、GIF 和 .was 动画在设备上离线解码，通过多个面板帧与稳定代表帧比对。
- 识别时先按内容摘要去重，按透明区域和前景颜色把面板格子同原件比对。若无障碍节点超出工作屏上限，只在 720 × 1280、240 dpi 的已知工作屏上用时钟和绿色创建按钮定位网格。匹配不确定时拒绝输出，不用候选文件顺序填补。
- 最近面板可能含很久以前下载或尚未保存到授权目录的原图。超过 32 个候选、动画相位无法对齐、版本布局变化、工作屏被接管等情况都可能导致无法确认。此时说明原因，保留用户当前授权和已生成的结果，不要发起付费任务。

| 返回码 | 处理方式 |
| --- | --- |
| THREAD_REQUIRED、NO_HELD_WHATSAPP、SCREEN_CHANGED | 回到同一会话，请求 WhatsApp 并复核工作屏。 |
| UNKNOWN_WORKSPACE_ACTION、PERMISSION_DENIED | 检查系统是否支持受信的 frame 调用及当前权限。 |
| OPEN_RECENT_STICKERS、RECENTS_TOP_REQUIRED、EXPAND_RECENTS_PANEL | 选择时钟标签，回到顶端并展开面板。 |
| USER_FOLDER_GRANT_REQUIRED | 由本人确认上面的只读贴纸目录授权。 |
| STICKER_HELPER_UNAVAILABLE | 检查独立媒体授权应用的安装、版本和签名。 |
| NO_CONFIDENT_MATCH_N、AMBIGUOUS_MATCH_N | 第 N 格没有可靠对应的授权原件。停止选择并说明未能自动核对。 |
| SOURCES_CHANGED、GRID_CHANGED | 等待面板和原件稳定后重新核对，不能复用失败选择。 |

## 版本码 4 的媒体授权接口

手机技能仍通过 `content://org.agentos.assistant.stickers` 获取原来的五列元数据和完整 PNG。新版 Assistant 也能读取版本码 2、3 的媒体授权应用，旧应用没有下述异步取消能力。升级时先更新 Assistant，再安装同签名的版本码 4 媒体授权应用。旧 Assistant 无法解析新版任务编号。

以下命令仅供受信调用者直接核对授权应用。首次查询返回一行 `job=<UUID>`，将 UUID 赋给 `JOB` 再查询进度。执行中仍返回同一个编号，完成后只可领取一次 `handle, modified_ms, source_bytes, source_sha256, extension`。用同一 UID 读取对应的 `HANDLE`，完成前可用 `cancel` 放弃任务。任务和素材句柄都不能跨调用者复用。

```sh
M=content://ai.taku.lab.stickermedia
content query --user 0 --uri "$M/grant"
content query --user 0 --uri "$M/media?kind=stickers&recent=32"
content query --user 0 --uri "$M/jobs/$JOB"
content read --user 0 --uri "$M/png/$HANDLE" > "$PRIVATE_OUTPUT"
# 仅在放弃尚未领取的任务时调用
content call --user 0 --uri "$M" --method cancel --arg "$JOB"
```

直读 PNG 返回只读管道，读取失败时丢弃不完整的输出。Assistant 不接收该文件描述符。它以系统 UID 调用 `pngPart`，首次传入素材句柄和 `offset=0` 获取任务编号，后续请求携带同一 `job`，并将 `offset` 设为已接收的字节数。完成后按顺序每次最多读取 32 KiB，并校验 PNG 大小、尺寸和各数据块的 CRC。

同一时刻最多各有一次目录扫描和一次解码。每个任务从受理起限时 25 秒，超时返回 `MEDIA_TIMEOUT`。取消、超时或撤销授权会通知文件提供方、关闭正在读取的资源并中断解码。迟到结果不再可用。已完成结果最多保留 30 秒，过期、取消、已领取或归属不符会返回 `MEDIA_JOB_EXPIRED`。若文件提供方持续不响应取消，线程达到上限后会返回 `QUERY_BUSY` 或 `RENDER_BUSY`，等存储恢复后重新查询。

## 构建与测试

在本目录执行下列命令。需要 JDK 17 或更高、Android SDK 36、build-tools 36.0.0、Node.js 和本地 Chromium。测试用的 org.json 可通过 TAKU_TEST_JSON_JAR 指定已缓存的 20240303 版本，脚本校验 SHA。运行时无需电脑或预建索引。

```bash
bash test.sh
bash build.sh /path/to/output
bash media/build.sh /path/to/output
```

test.sh 检查静态与动态贴纸、面板顺序、右到左语言、截断布局、模糊候选、授权范围、跨日候选、兼容回退和 Android API。主机测试还会在目录查询、游标翻页、打开文件及流读取时模拟阻塞，校验取消和超时后能继续查询、旧结果不会重新生效，以及线程满载时的拒绝与恢复。build.sh 输出测试专用 recognize.jar 与按摘要绑定该文件的 recognize.sh。测试与预装版本共用 [Assistant 源码](../../../system/assistant/src/org/agentos/assistant/)，技能通过 runtime.sh 加载。在新设备上应安装与系统证书固定值匹配的媒体授权 APK。media/build.sh 默认只输出未签名 APK，签名版本由拥有原签名材料的构建环境输出。更新保留相同包名和签名，不卸载旧版。
