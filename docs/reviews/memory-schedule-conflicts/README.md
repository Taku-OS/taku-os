# 首页日程冲突提醒

在记忆设置中选择用于比对的应用，按提示授予通知访问权限，再打开“首页日程冲突提醒”。在聊天中让 Taku 记住一个具体安排，核对起止时间和时区，确认允许使用。设置完成后，来自所选应用的新邀请才有机会在首页显示。

| 开关关闭 | 还没选应用 | 设置完成 |
| --- | --- | --- |
| ![关闭](off.png) | ![缺少来源](missing.png) | ![已就绪](on.png) |

截图来自 Android 16 隔离模拟器。Synthetic P0 invites 是发送合成通知的测试应用。设置页与受信命令 `invitationStatus.home` 使用同一判断。出现 `ready` 后，还需要一条可解析且有实际重叠的新邀请。[查看各状态和处理步骤](../../../system/assistant/assets/skills/taku-open-access/references/assistant.md#confirmed-plans-and-invitation-checks)

## 场景

安排 A 是 19:00 至 20:00，安排 B 是 19:45 至 20:15。邀请是同一时区的 19:30 至 20:30。一张卡显示 45 分钟重叠，首页隐藏安排原文。单独把 B 移至 22:10 后，原卡应更新为 30 分钟，旧的 B 引用失效。

“拟回复”在记忆应用内生成可编辑文字。“问 Taku”把带有时区的卡片摘要写入聊天草稿。两者都需要当前授权，都不会发送消息。在详情页忽略当前版本后，同一通知重发不恢复卡片。新版本可以重新判断。

## 隔离模拟器复现

使用项目的 Android SDK、JDK、Kotlin 编译器和开发签名。下面的命令要求显式指定模拟器序列号，并且该实例未安装正式 Home 或其他同名 Feed 提供程序。测试会写入测试包自己的数据目录。

```bash
: "${ANDROID_SERIAL:?Set the isolated emulator serial}"
bash system/memory/build.sh
adb -s "$ANDROID_SERIAL" install --no-incremental -r system/memory/out/TakuMemory.apk
TAKU_TEST_VECTORS=1 bash system/memory/build-tests.sh
adb -s "$ANDROID_SERIAL" install --no-incremental -r system/memory/out/tests/TakuMemoryTests.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e suite immediate org.agentos.memorytests/org.agentos.memory.StoreTests
bash system/memory/tests/home-conflicts/run.sh "$ANDROID_SERIAL" --live-feed
```

组合测试使用生产 Feed、Assistant 请求校验和草稿存储代码。它在新进程中读回草稿，检查内容、版本和待发送状态。测试控制会话创建与网关传输。完整桌面、在线模型和真实会话仍需配套环境。

配套安装 Assistant 并启动 Broker 后，按 [Memory 测试说明](../../../system/memory/README.md#已确认的日程与邀请冲突)验证普通应用权限。准备好上面的合成场景，确认 `invitationHome` 返回一张未置顶卡片，再执行下方命令。测试会先打开已有的记忆设置页，再从前台测试应用分别打开详情和草稿，通过 Android 窗口确认编辑器和返回路径。

```bash
adb -s "$ANDROID_SERIAL" shell am instrument -w -e mode pages org.agentos.memoryhomechecks/org.agentos.agent.home.feed.HomeChecks
```
