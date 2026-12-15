# Memory 端侧意图分类

模型使用项目自带的 Bekko 384 维向量和词项特征。Java 在手机上做线性分类，每次只计算当前任务所需的分数。训练时用完整特征和去掉向量的特征拟合同一组岭回归系数，让原有的纯关键词检索模式也能使用。分数大于零时判为正类，分数不能直接解释为概率。模型权重约 74 KiB。没有新增模型服务、账号、权限或数据库迁移。

| 任务 | 正类含义 | 在哪里生效 |
|---|---|---|
| SHORT | 简短的事实、偏好、变更或完成信息 | ChatTurn 只为原本因长度被排除的用户短句增加一次判断。纯数字、纯符号和助手短回复不走此路径。长消息规则保持不变。 |
| REPLY | 用户在找 Taku 说过的内容或历史对话 | Recall 复用查询向量。显式传入 takuReplies 时完全服从调用者。SearchTerms 仅用于分词和关键词过滤。 |
| REQUEST | 通知中有请求、邀请或需要答复的问题 | Proactive 去掉重复的通知标题，再判断正文。FeedCards 直接使用结果选择按钮。已有相关性判断、间隔、模型复核仍然生效。 |

在模型运行前，ChatTurn 检查采集开关、敏感信息和记忆回传内容。入库前再次确认对话开关。原始文本不会发送给额外服务。短句分类与通知分类各自可能多做一次本地编码，不缓存被过滤的短消息。系统原有的模型分析、整理、主动提醒仍按各自设置执行。

单条输入编码抛出异常时，该次分类用同一组权重的词法特征计算。每个分类器只记录一次异常类型，不记录消息内容或异常正文。下一条仍会尝试向量编码。主机测试向两条短消息和两条通知注入连续故障，检查正反例和后续调用。

## 本次实验

旧版取自主线 `8407ca4`。对同一句输入运行旧版 Recall.asksTaku、Proactive.asks 或原有长度门槛。cases.tsv 和 holdout.tsv 的列依次为任务、期望标签、旧版实际输出、文本，1 表示正类。两组均为人工编写的中英文合成数据。测试只比较单项意图，不能推算真实使用时的准确率、最终回答或通知打扰率。

先用 120 条开发样例发现人称混淆等问题，初版从 74/120 提升至 109/120。补充对照训练样例后，同一开发集为 118/120。冻结训练数据后，用另一批 96 条样例单独比较。每项各含 16 个正例与 16 个反例。

| 留出样例 | 旧逻辑 | 仅词项 | 词项和向量 | 误报 | 漏判 |
|---|---:|---:|---:|---:|---:|
| REPLY | 19/32 | 31/32 | 31/32 | 0 | 1 |
| REQUEST | 23/32 | 27/32 | 28/32 | 2 | 2 |
| SHORT | 16/32 | 30/32 | 32/32 | 0 | 0 |
| 合计 | 58/96 | 88/96 | 91/96 | 2 | 3 |

漏判了索取旧摘要、晚上来家里坐坐、征求图标意见。误报是学校放假和包裹可取。样本较小，正负例比例也与真实通知流不同。后续若据此调参，应重新留出不同场景。训练和测试没有使用私人对话。短句被保存只说明原话可检索，绑定到正确事项、确认取消和同步更新看板仍需独立处理。

## 维护和复现

训练只读取 train.txt 与 contrast.txt，后者只在训练时展开主题和时间，共 1,506 条去重样例。增加样例时配上容易混淆的反例，例如“我告诉你的”与“你告诉我的”。分类权重由脚本生成，请勿直接编辑。改动分词时同步调整 train.py 的 features 和 MemoryIntents.score。更换嵌入模型时同步更新训练路径、模型标识、维度并重新训练。

以下命令从仓库根目录开始，要求 Java 17 或更高版本。Python 仅用于训练，复测已有权重可以跳过创建环境、安装包和训练三步。Android 构建使用仓库原有的 SDK 36 工具链。

```bash
python3 scripts/prepare-memory-vectors.py
cd system/memory
python3 -m venv out/intent-env
out/intent-env/bin/python -m pip install numpy==2.5.5 tokenizers==0.23.3 onnxruntime==1.32.0
out/intent-env/bin/python tools/intents/train.py
mkdir -p out/compare
curl -fsSL https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime/1.29.0/onnxruntime-1.29.0.jar -o out/compare/ort.jar
javac --release 17 -d out/compare -cp out/compare/ort.jar src/org/agentos/memory/{Bpe,Embedder,MemoryIntents}.java tools/intents/CompareIntents.java
java -cp out/compare:out/compare/ort.jar org.agentos.memory.CompareIntents tools/intents/holdout.tsv
bash test-host.sh
bash build.sh
bash build-tests.sh
```

## Android 回归

以下命令在 `system/memory` 下执行，目标为隔离的 Android 16 ARM64 模拟器。测试会重置测试包的合成数据。默认套件需要已安装配套的 Assistant 和 Memory，以验证不同签名的应用不能访问两个受保护的 Provider。先在仓库根目录构建 Assistant（`bash system/assistant/build-audio-client.sh` 和 `bash system/assistant/build.sh`）。

```bash
adb install -r ../assistant/out/AgentOSAssistant.apk
TAKU_DEBUG_HOOKS=1 bash build.sh
adb install -r out/TakuMemory.apk
TAKU_DEBUG_HOOKS=1 bash build-tests.sh
adb install -r out/tests/TakuMemoryTests.apk
adb shell am instrument -w org.agentos.memorytests/org.agentos.memory.StoreTests
adb shell am instrument -w -e suite intents org.agentos.memorytests/org.agentos.memory.StoreTests
TAKU_DEBUG_HOOKS=1 TAKU_TEST_VECTORS=1 bash build-tests.sh
adb install -r out/tests/TakuMemoryTests.apk
adb shell am instrument -w -e suite hybrid org.agentos.memorytests/org.agentos.memory.StoreTests
```

默认套件通过 494 项断言，纯词法意图专项通过 321 项。混合专项通过 13 项，使用随应用分发的 Bekko 和 ONNX Runtime。用当前权重只算词法时，“换明早”和 “Invite Mark to the meeting please” 均判为负类。混合专项先确认这两个对照结果，再验证前者入库、后者触发请求并生成起草回复按钮。这两个样例来自已有留出集，用于检查执行路径，不计作新增准确率样本。

在同一模拟器上，向编译出的 `task-broker.jar` 中的 `TakuChatMemory.taskTurn` 和 `event` 传入合成轮次。实际 `MemoryBridge` 调用已安装的 Memory Provider，保存“换明早”、助手回复和“已付款”，过滤“好的”。未运行完整聊天界面。

用相同的合成联系人和通知正文，在调试版 Memory 上调用 `proactive`（`deliver=true`、`card=true`、`run=false`）检查本地触发。关闭远程生成时该接口不会生成提醒文案，另用 `feedPreview` 和 `deliverNudge` 提供合成文案，再从测试包 `TakuHomeFeedStub.apk` 的 `feed/get` 读回发布的卡片。

| 通知正文 | request | wake | 预览和发布后的 go 按钮 |
|---|---|---|---|
| Invite Mark to the meeting please | true | true | Draft a reply |
| The package was delivered | false | false | Ask Taku |

第二条通知不会自行唤起提醒，按钮通过独立的调试投递验证。测试未覆盖系统事件服务、完整首页界面、远程生成、真机功耗或长期问答。
