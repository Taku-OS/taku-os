# 经典 Claw Club（默认）

使用本轮已核验的工作区。复用内置机台和玩法，不复制其他作品、玩偶、链接或回执。用户明确要求从零写游戏时使用 [自由创作](custom-web.md)。

## 本机打开与分享

按主流程核对 finish 和数量后执行一次。已交付经典作品也用原工作区执行同一命令重开

    sh "$S/from-chat.sh" finish "$WORKSPACE"

脚本按原图、软胶图、任务和文件校验，压缩大模型的副本，生成含原图对照的网页并在手机打开。PACKAGE_UNAVAILABLE 时说明缺少配套 Claw Club 应用，保留作品，安装后仅重试打开。仅由系统校验签名和账号后打开本机作品，不用 am 或手动点击主屏。PREVIEW_PERMISSION_REQUIRED 时保留已生成作品，告知用户在 Taku AI 的应用权限中自行决定是否允许「表情娃娃机」调用 Taku 模块与 AI。此权限还允许调用其他 Taku 模块，不能代为开启。授权后只重试 finish。PREVIEW_UNTRUSTED 或 ACCOUNT_CHANGED 时停止并保留作品。仅在用户明确要求下载或用浏览器打开时执行 sh "$S/export.sh" "$WORKSPACE"，收到 ready 后使用返回的 media_uri 和授予一次读取权限的 VIEW 打开。不要把本地文件、预览会话或旧站点说成公网分享。

用户在游戏点分享后，由本人在手机授权 Publisher，选择本站目标并明确确认该次发布和是否上架。每次发布都要新确认。不得代替确认、外发、改站名、借用账号或覆盖其他站点。成功后以应用验证的本作品独立 HTTPS 地址为准。
