# 贴纸娃娃机的本机网页与 Sites 打包

这里保留 Three.js 游戏源码、构建器和不含用户素材的测试。手机端的 [组装器](../../../system/assistant/assets/skills/taku-sticker-claw/scripts/game/assemble.sh) 和预装模板由系统技能读取，`pack.mjs` 随发布应用打包。打包器不访问 WhatsApp、账号、模型服务或网络。

## 构建

使用 Node.js 22.2 或更新版本。在本目录运行以下命令。

```sh
npm ci
npm run build
npm test
```

`npm run build` 从 `web/` 和锁定版本的 Three.js 重建空模板，核对预装的 `shell.html` 和 `assemble.sh` 内的摘要，再输出无需随包携带 npm 目录的 `pack.mjs`。本机入口 `web/offline.js` 及三层布局与 Vinyl-Mobile 模板的 SHA-256 `b527f8930e240464c628e1a7413053fd61ed3269f4132c9d3a09cd41be0e4c87` 一致。修改本机模板须明确检查新版本的安全性与兼容性，更新构建器的预期摘要并运行 `npm run shell`，一并审阅并提交模板和摘要变更。助手与发布应用应使用同一版本的模板。跨版本更新时已经发布的作品使用原先的页面和资源，不从当前模板重建。

## 独立网页入口

`CLAW_SYSTEM` 可指向另一个工作区中的同版 `system`。默认使用当前仓库。构建器检查双份 Three.js 字节一致，把系统 `web-preview/assets/claw.js`、Three 及许可文本与固定访客启动页打进 pack.mjs。生成的作品及素材只会在手机运行时加入。

```sh
node pack.mjs --input "$zip" --sha256 "$verified_digest" --web-owner "$expected_owner" --out "$new"
```

`--web-owner` 仅用于系统交接的 ZIP，与固定模板入口分开。按 ZIP 目录及本地头核对每个名字、长度和 CRC，不在文件系统展开路径。首项为 web.json，含 owner、project、version 和 files。files 按 ASCII 文件名升序，逐项给出 path、size、sha256。版本重算使用 Java DataOutputStream 的 writeUTF、writeInt 和完整文件字节，包含清单和所有素材。只接受 index.html、按需提供的 game.js、style.css、claw/manifest.json 及 1 至 8 对 claw/N.png、claw/N.glb。源码和清单共 2 MiB，每对素材的 PNG、GLB 上限分别为 4 MiB、15 MiB，全部素材共 96 MiB。配对清单、原图格式和 Rodin 模型会再次核对。私有 web.json、工作目录和任务回执不会作为站点文件导出。

访客启动页通过摘要索引读取同源、不可变的二进制对象。打包器逐只生成适合浏览器的 GLB，保留原贴纸和法线、底色、金属度与粗糙度三张 PBR 贴图的字节。仅简化发布副本的几何，保留原始输入及本机版本。运行库、源码和访客 GLB 再用 gzip 压缩，浏览器对压缩文件和解压后字节分别验算 SHA-256。原图走原有的永久公开素材路径。模型与源码按 Sites 代码对象计入 64 MiB 限额。

每只新模型通常以 9 万个三角面为目标。旧代码包已达 48 MiB 时，新模型改用 2.2 万面目标，允许合并法线分裂处的顶点，显式保护 UV 接缝。两者都保留折叠保护，用 UV 和法线参与计算，meshoptimizer 的相对误差上限为 0.0015。该误差反映加权简化代价，不能直接换算成像素偏差。实际面数可能因拓扑和误差约束高于目标。已足够小的模型直接保留，简化结果体积不降时同样保留输入。访客加载器使用分离的顶点属性，无需新增解码器或网络权限。

更新与旧模板相同地传 `--previous` 和 `--previous-sha256`，仅限同一账号和项目。旧报告、全部历史对象和每个文件的摘要均受核查。从上版同一输入的原始 GLB 摘要复用已归档的模型对象，与贴纸位置和名称无关。包括 v125 未简化的模型。既有页面、历史链接、站点根入口及对应资源全部保持原字节。打包器在本机逐对象计算去重后的实际增量，超出 64 MiB 报 ARTIFACT_TOO_LARGE 并丢弃临时构建。该检查发生在上传前，不替代发布时的在线账号配额核验。

report.json 的 web.version 和 pairDigest 指向手机原始版本。models 按序号记录 originalModel、siteModel、gzipSha256、实际三角面数和简化返回的 meshError。访客拿到的 claw/manifest.json 描述实际提供的模型摘要，对应报告的 sitePairDigest。用户编写的 HTML、JS、CSS 保持原字节。compactModels 是本次新增省空间模型数，复用上次模型不计入此数。addedCodeBytes 和 remainingCodeBytes 分别是相对旧归档的代码增量和 64 MiB 限额下的剩余字节。

网页在不具备 same-origin 权限的 sandbox iframe 内运行，页面 CSP 限制外部网络、跳转、表单、工作线程和嵌套页面。外层只向内传递固定的校验结果，不接受子页面返回的操作。支持内联 module、CSS、同目录 game.js、style.css 与以根路径引用的 /vendor/claw.js、/vendor/three.module.min.js。使用 loadToys() 返回的 scene 和 original。不要依赖 localStorage、Cookie、远端资源或原生桥。

以下命令用已有 PNG 与压缩模型运行本地模拟。测试文件夹内包含 1-input.png 至 8-input.png 或 1.glb 至 8.glb。可附加 `--handoff "$zip"` 验证配套的系统测试交接 ZIP。官方 CLI 只执行本地 validate 和 build。传输替身逐项核对真实字节，访客浏览器只从模拟接收端加载文件。

```sh
python3 -B test/web_guest.py --glb "$models" --png "$stickers" --skill "$sites_skill"
```

本机回归可用已授权的离线八只测试 ZIP 与独立触控诊断页。要求测试身份为 offline-fixture，系统预览、打包器与浏览器使用相同的运行库。除 Playwright 和本机 Chrome 外，以下测试还需 NumPy。输出目录须未存在。通过 --prior-packer 提供已归档的 v125 打包器，可另测已有大站的继承、换一、整批替换和超额拒绝。

```sh
python3 -Bu test/site_updates.py --handoff "$zip" --probe "$probe" --skill "$sites_skill" --prior-packer "$old_packer" --out "$new_result"
python3 -Bu test/mesh_quality.py --handoff "$zip" --assets "$CLAW_SYSTEM/web-preview/assets" --normal-report "$new_result/eight.json" --out "$new_quality"
```

## 英文版

网页发布与应用内预览共用英文游戏界面。构建 APK 时会运行 `node build.mjs --preview-dir 目录`，生成离线预览的页面头、尾和受支持的模板摘要。保留生成系统原版 shell 的源码和摘要，兼容现有设备。新站及新作品默认使用英文。已发布的中文页可追加英文版，作品输入摘要保持不变，新页面的路径标识由 `SHA-256("claw-en-v1/" + 输入摘要)` 确定。英文版只增加新页面，已有内容按字节复用。报告的 workPath 始终指向本次新增的页面。

## 组装与验证

`sh assemble.sh INPUT_DIR NEW_FILE.html` 读取 `pairs.txt` 及从 1 连续编号的同目录 PNG、GLB 原件。UTF-8 清单首行为 `claw-v1|表情娃娃机|CLAW CLUB|123`，末列是 1 至 N 的无重复排列。后续每行格式为 `编号|PNG_SHA256|GLB_SHA256|显示名|心情`，允许最后两列为空，使用 LF 换行并保留末行换行。摘要为小写十六进制。脚本核对独立文件、顺序、重复、容量和自包含 GLB 头，最多 8 对，每张 PNG 最多 4 MiB，每个 GLB 最多 48 MiB，素材总计最多 96 MiB。成功输出 `OK count=N sha256=…`。完整的下载导出还需通过 Assistant 的 ClawDocument 验证。

应用将经独立摘要确认的 HTML 作为输入，输出目录必须尚不存在。`web/main.js` 为正式分享页面的入口，复用本机的 Three.js 场景、三排布局和原图对照。打包器仅接受当前本机版本，或 `src/previous.json` 锁定的上个开发版本 `9e2898c4…`。每个版本分别检查随数量变化的文件头和固定文件尾。发布时只提取配置与素材，无论哪一版都不会执行输入文档中的脚本。首次打包和更新分别运行以下命令。

```sh
node pack.mjs --input "$html" --sha256 "$verified_digest" --out "$new"
node pack.mjs --input "$next_html" --sha256 "$next_digest" --out "$next" \
  --previous "$last_ready" --previous-sha256 "$saved_report_digest"
```

`last_ready` 必须是同一账号同一项目最后一次确认上线的完整输出目录。其 `report.json` 原始字节的 SHA-256 由应用在发布成功后独立保存。打包器按受信报告中的文件名单核对每一项的路径、摘要和大小，不复制未登记的文件。它始终在新目录构建并原子交付。历史摘要异常、文件丢失、复用路径对应不同内容或超限时停止，保留原站和既有归档。

打包器只提取符合固定模板、配对摘要和 Rodin PBR 单网格规范的自包含素材。GLB 通过 glTF Transform 与 meshoptimizer 处理，保留嵌入贴图。发布页面仅使用通用编号名。分享页优先预取前四个模型，仍只同时解析两个 GLB。本机模板保持不变。手机本地的自定义标签和聊天描述不进入公开页面。模板不接受外部模型 URI。

- `sites/` 是唯一用于官方 CLI 的项目。路径为 `/works/<输入摘要>/`，模型和原图使用各自内容摘要命名，重复字节只占一份资源。站点根页面保持指向首作。访客分享只接受正式 HTTPS 子域名并使用作品路径，不携带来访查询参数、片段或本机地址。
- `report.json` 保存本次作品的 `workPath`、`htmlSha256`、`models`，全站的 `works`、`files`、`materialCount`、`materialBytes`、`codeBytes`，以及相对上一归档新增的 `addedMaterialBytes`。新增字节是预检估算，最终配额以账号策略和服务端为准。
- 原图通过 `taku.assets.json` 使用按账号计量的永久公开素材。分享页只从清单绑定的同源地址读取原图，检查 MIME 类型和 SHA-256，同一页复用校验成功的图片。429、503 遵守 Retry-After，全页共用冷却时间。短时故障时收藏页显示 3D 缩略图，奖品仍可旋转。冷却后自动重试原图，持续不可用则保留手动重试。若平台一直返回 site_quota_unavailable，须核对 Dispatcher 与配额服务，前端不能自行恢复原图。模型未被冒充为图片或视频。当前 Sites 合约只支持图像、视频作为素材，GLB 仍占代码包。构建最多 1000 个代码资源和 1000 份素材，单个代码资源最多 25 MiB，Worker 与代码资源累计最多 64 MiB。达到上限返回 `ARTIFACT_TOO_LARGE`、`OBJECT_TOO_LARGE` 或 `MATERIAL_LIMIT`，不会丢弃旧作来发布新作。
- 所有成功打包结果都带 `published:false`。可选 `--skill <官方 taku-sites 技能目录>` 会在临时空 HOME 中从技能目录执行离线 `sites-validate`、`sites-build`，检查构建、素材清单与字节统计一致。它不会检查账号、授权或上线状态。实际发布须另行通过手机中的用户授权、目标和 Marketplace 选择。

## 回归

`npm test` 用临时生成的纹理和网格覆盖 1 到 8 款、模板和配对篡改、历史保留与容量限制。主机等价测试仅替换 Android 的工具路径、SHA-256 和 Base64 命令。设置 `CLAW_LOCAL_SKILL` 可同时要求官方离线校验。

安装 Python Playwright 和 Chrome 后执行以下命令。Chrome 的所有请求都在本地拦截，分享为模拟回调。覆盖素材服务 503 后自动重试和翻面，并检查每个模型只请求一次。可用 `--release <打包输出目录>` 附加一份真实玩偶的打包结果，`--proof <全新目录>` 保存游戏截图。测试还从 GameView.java 读取实际点击处理脚本，以浏览器模拟应用注入。顶部分享、收藏邀请和奖品分享都应只对可信点击触发应用的本地分享动作。此检查不代表 Android WebView、线上链接或真实消息验收。

```sh
npm run browser -- --all
```
