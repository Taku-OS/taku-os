# WhatsApp 贴纸娃娃机

[手机技能](../../system/assistant/assets/skills/taku-sticker-claw/SKILL.md)默认使用经典 Claw Club 机台。新作重新选图、生成软胶公仔图和 3D 玩偶，只有用户明确要求从零编写游戏时才进入自编网页流程。打开、分享已有作品或恢复同一任务不会自动重投付费请求。

- [选图和目录授权](recognition/README.md)说明只读范围、动画处理和拒绝条件。普通请求取 WhatsApp 最近面板最多八张不重复的原图。指定某段聊天时按实际消息统计，目录本身没有发送者和使用次数。
- [网页和发布包](package/README.md)说明模板、模型处理、作品路径与站点容量。构建会检查经典 HTML 与系统内置模板逐字节相同，SHA-256 为 `b527f8930e240464c628e1a7413053fd61ed3269f4132c9d3a09cd41be0e4c87`。
- [预览与发布应用](app/README.md)说明账号、发布确认、访客核验及 WhatsApp 分享。系统预览、独立应用预览与访客页面使用各自的隔离环境。

## 构建和离线检查

在仓库根目录准备 JDK 17+、Android SDK 36、Build Tools 36.0.0、Node.js 22.2+、npm 和 Python 3。将 `ANDROID_HOME` 指向 SDK，`TAKU_SITES_SKILL` 指向官方标准版 taku-sites 0.4.2 技能目录。Sites 依赖只打包指定的发行文件，不继承电脑 Publisher 会话。首次准备依赖需要 npm、Three.js、Android ARM64 REA 运行库及 Maven 上的 org.json 20240303。可通过 `CLAW_NODEKIT`、`TAKU_TEST_JSON_JAR` 指定本地副本，构建仍校验摘要。

```sh
python3 scripts/prepare-image-assets.py --asset system/web-preview/assets/three.module.min.js --asset system/web-preview/assets/three.core.min.js
(cd tooling/sticker-claw/package && npm ci --ignore-scripts && npm test)
bash tooling/sticker-claw/recognition/test.sh
bash tooling/sticker-claw/app/test.sh
python3 -B tooling/sticker-claw/tests/host.py
python3 -B tooling/sticker-claw/tests/jobs.py
bash tooling/sticker-claw/recognition/media/build.sh out/sticker-claw
bash tooling/sticker-claw/app/build.sh
```

另装 Python Playwright 和 Chrome 可运行 `(cd tooling/sticker-claw/package && npm run browser -- --all)`。浏览器测试拦截网络请求。主机回归使用模拟回执和素材，不发生扣费、发布或外发。完整系统、任务服务和预览应用按仓库构建流程提供。

## 签名和安装

刷入系统不会自动安装这两个独立配套应用。上面的命令默认在 `out/sticker-claw` 输出 `StickerLab-unsigned.apk` 和 `ClawLab-unsigned.apk`。测试现有系统请向发布方获取两款已签名 APK，或在持有对应签名的构建环境中运行以下命令。密钥和口令保留在构建系统中，口令可由 `STICKER_KS_PASS`、`CLAW_STORE_PASS` 分别提供。

```sh
bash tooling/sticker-claw/recognition/media/build.sh out/sticker-claw "$media_keystore"
CLAW_KEYSTORE="$preview_keystore" bash tooling/sticker-claw/app/build.sh
```

校验脚本读取本次 Assistant 源码中的证书 SHA-256。媒体授权应用须匹配 [StickerMediaScope.CERT](../../system/assistant/src/org/agentos/assistant/StickerMediaScope.java)，Claw Club 须匹配 [ClawExportProvider.PREVIEW_CERT](../../system/assistant/src/org/agentos/assistant/ClawExportProvider.java)。请使用与目标镜像一致的源码。独立开发镜像如需自签包，在该开发分支将对应常量更新为自己的签名证书摘要并重建系统。不要跳过校验、提交私钥或卸载现有安装来处理签名冲突。

```sh
set -e
bash tooling/sticker-claw/verify-signature.sh out/sticker-claw/StickerLab.apk
bash tooling/sticker-claw/verify-signature.sh out/sticker-claw/ClawLab.apk
adb -s "$serial" install -r out/sticker-claw/StickerLab.apk
adb -s "$serial" install -r out/sticker-claw/ClawLab.apk
```

## 隔离模拟器验证目录授权

从仓库根目录运行。需要可启动的 AOSP API 36 userdebug 镜像、英文 DocumentsUI、默认网格布局、Python 3.10+ 和 Pillow（含 WebP）、Assistant 的 Kotlin 工具链及 `system/agent-app` 依赖。测试使用全新的空白 AVD，不安装 WhatsApp，不登录账号。仅在这个一次性 AVD 上操作。构建脚本用临时媒体密钥签名，只在 Assistant 的构建副本中替换 `StickerMediaScope.CERT`，调用常规验签和构建脚本，结束时删除临时密钥。Assistant 使用公开的 AOSP 开发平台证书。两个 APK 仅供这次模拟器测试。

下例使用 ARM64 SDK 和空闲的独立端口。将 SDK 的 emulator、platform-tools 和 cmdline-tools/latest/bin 加入 PATH。使用 Bash，先构建配套 APK，启动专用 AVD。

```bash
set -euo pipefail
mkdir -p out
run=$(mktemp -d "$PWD/out/grant-run.XXXXXXXX")
bash tooling/sticker-claw/tests/build-grant.sh "$run" | tee "$run/build.log"
pair=$(tail -1 "$run/build.log")
export ANDROID_AVD_HOME="$run/avd" ANDROID_USER_HOME="$run/android"
export ANDROID_ADB_SERVER_PORT=5147 ANDROID_SERIAL=emulator-5728
mkdir "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME"
unset ADB_SERVER_SOCKET
adb -P 5147 --one-device "$ANDROID_SERIAL" start-server
grant_adb() { adb -P 5147 -s "$ANDROID_SERIAL" "$@"; }
printf 'no\n' | avdmanager create avd -n StickerGrant36 -d pixel_7 -k 'system-images;android-36;default;arm64-v8a'
emulator -avd StickerGrant36 -port 5728 -writable-system -no-snapshot -no-window -no-audio -gpu host >"$run/avd.log" 2>&1 &
wait_grant_avd() {
  grant_adb wait-for-device
  until [ "$(grant_adb shell getprop sys.boot_completed)" = 1 ]; do sleep 2; done
  test "$(grant_adb shell getprop ro.kernel.qemu)" = 1
  test "$(grant_adb shell getprop ro.boot.qemu.avd_name)" = StickerGrant36
}
wait_grant_avd
```

在 AVD 的临时系统分区预置 Assistant 和权限清单。原生 SDK 没有 Taku 的 init 和 SELinux 类型，手动准备系统进程使用的临时目录，采用 SDK 的 `system_app_data_file` 标签。全程保持 SELinux Enforcing。安装后恢复普通 adb shell（UID 2000），运行自动化界面操作。脚本要求安装包摘要与本次构建一致，并拒绝已有 WhatsApp 目录。

```bash
grant_adb root
grant_adb wait-for-device
grant_adb remount
grant_adb reboot
wait_grant_avd
grant_adb root
grant_adb wait-for-device
grant_adb remount
grant_adb shell 'mkdir -p /system_ext/priv-app/TakuAssistant /system_ext/etc/permissions'
grant_adb push "$pair/AgentOSAssistant.apk" /system_ext/priv-app/TakuAssistant/TakuAssistant.apk
grant_adb push system/assistant/privapp-permissions.xml /system_ext/etc/permissions/TakuAssistant.xml
grant_adb shell 'chmod 0644 /system_ext/priv-app/TakuAssistant/TakuAssistant.apk /system_ext/etc/permissions/TakuAssistant.xml &&
  restorecon -R /system_ext/priv-app/TakuAssistant /system_ext/etc/permissions/TakuAssistant.xml &&
  mkdir /data/local/agentos && mkdir /data/local/agentos/tmp &&
  chown system:shell /data/local/agentos && chmod 0750 /data/local/agentos &&
  chown system:system /data/local/agentos/tmp && chmod 0700 /data/local/agentos/tmp &&
  chcon -R u:object_r:system_app_data_file:s0 /data/local/agentos'
grant_adb install --no-incremental "$pair/StickerLab.apk"
grant_adb reboot
wait_grant_avd
grant_adb unroot
grant_adb wait-for-device
grant_adb shell wm dismiss-keyguard
python3 -u tooling/sticker-claw/tests/grant.py --serial "$ANDROID_SERIAL" --port 5147 \
  --avd StickerGrant36 --pair "$pair" --out "$run/evidence" | tee "$run/result.log"
grant_adb emu kill
adb -P 5147 kill-server
```

检查 `$run/evidence` 中的合成原件、界面截图和控件树。授权页只显示授权状态，文件名及缩略图在系统文件选择器中核对。Assistant 用 `content://org.agentos.assistant.stickers/media?kind=stickers&recent=32` 查询，辅助应用用 `content://ai.taku.lab.stickermedia/media?kind=stickers&recent=32` 创建任务并通过同一 authority 的 `/jobs/<UUID>` 轮询。两端分别读取 `/png/<handle>`。测试停止在撤销目录授权，不验证正式 ROM 的 SELinux 策略、WhatsApp 最近面板、生成、付费或分享。

### 2026-12-17 实测通过

AOSP 16 ARM64 userdebug（13818094，SELinux Enforcing，WebView 133.0.6943.137），Assistant 83 以 UID 1000 运行，StickerLab 4 以普通 UID 10152 运行。使用 UID 2000 的 adb shell 调用两个真实 Provider。安装包与构建输出的 SHA-256 一致。本次开发签名样件摘要如下，每次重建会变化。

| APK | SHA-256 |
| --- | --- |
| AgentOSAssistant.apk | `3f17d03f68725e260999dc4e46c1aa883d8f0db0609006ed853db7b1c680eda5` |
| StickerLab.apk | `3f7e6b2edf0162cca6180aa5c785135cd6c190a39ffd5860d85a4ee3bf104308` |

系统文件选择器显示蓝三角 `blue.webp` 和红圆 `red.png`，修改时间相隔一天。授权应用重启后只保留贴纸目录读权限（`persisted=0x1`）。两个接口返回的顺序、时间、大小、扩展名和原始 SHA-256 均与样本相符。两张输出 PNG 分别为 9,580 和 68,201 字节，512×512 像素逐一相同。取消和重复领取均已验证。界面撤销后，未领取任务在自然过期前失效，两端新查询与四个旧句柄全部拒绝，原文件字节不变。

## 手机上验证

1. 在已授权测试账号的 WhatsApp 自聊打开贴纸最近面板，向 Taku 发送 “Make a claw machine using the stickers you use most often.”。首次使用由本人授权只读贴纸目录、核对费用并确认生成。
2. 核对本轮选图和模型配对、经典机台能抓取和翻面。若中断，使用已有工作区和任务编号恢复，核对已受理的 UUID，结果不明时先查状态。新任务不应将旧模型当作本轮新生成的模型。
3. 在预览中点 Share。首次使用由本人授权同一 Taku 账号、确认公开作品和上架范围。访客页面校验通过后，前台进入 WhatsApp 选择收件人，后台点提醒再选择收件人。应用不自动发送。用其他浏览器验证公开链接、抓取及原图翻面。
4. 再次分享同一作品应沿用已有链接。账号、归档或远端版本不符时停止，不覆盖其他账号的内容。发布中断保留回执和上传断点。超过站点或素材额度时保留本地作品和历史链接。

## 第三方代码

经典机台内嵌 [Three.js r180](https://github.com/mrdoob/three.js/tree/r180) 的构建结果。机台 HTML 保留 MIT 许可声明，另附[许可证全文](../../system/assistant/assets/skills/taku-sticker-claw/scripts/game/THREE-LICENSE.txt)。隔离预览使用[镜像清单](../../image/runtime-assets.lock.json)中同版的两个模块，保留[预览端许可证](../../system/web-preview/assets/three-LICENSE.txt)。贴纸解码使用 [lottie-web 5.13.0](https://github.com/airbnb/lottie-web/tree/5.13.0)，依赖版本、来源和 MIT 许可见[解码器锁文件](recognition/media/webview/package-lock.json)。
