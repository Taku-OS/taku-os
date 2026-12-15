# Memory 端侧意图分类

模型使用项目自带的 Bekko 384 维向量和词项特征。Java 在手机上做线性分类，每次只计算当前任务所需的分数。训练时用完整特征和去掉向量的特征拟合同一组岭回归系数，让原有的纯关键词检索模式也能使用。分数大于零时判为正类，分数不能直接解释为概率。模型权重约 74 KiB。没有新增模型服务、账号、权限或数据库迁移。

| 任务 | 正类含义 | 在哪里生效 |
|---|---|---|
| SHORT | 简短的事实、偏好、变更或完成信息 | ChatTurn 只为原本因长度被排除的用户短句增加一次判断。纯数字、纯符号和助手短回复不走此路径。长消息规则保持不变。 |
| REPLY | 用户在找 Taku 说过的内容或历史对话 | Recall 复用查询向量。显式传入 takuReplies 时完全服从调用者。SearchTerms 仅用于分词和关键词过滤。 |
| REQUEST | 通知中有请求、邀请或需要答复的问题 | Proactive 去掉重复的通知标题，再判断正文。FeedCards 直接使用结果选择按钮。已有相关性判断、间隔、模型复核仍然生效。 |

在模型运行前，ChatTurn 检查采集开关、敏感信息和记忆回传内容。入库前再次确认对话开关。原始文本不会发送给额外服务。短句分类与通知分类各自可能多做一次本地编码，不缓存被过滤的短消息。系统原有的模型分析、整理、主动提醒仍按各自设置执行。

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

以下命令仅在已选定的隔离 Android 16 模拟器执行。专项测试会清理测试包自己的合成数据。默认 StoreTests 仍保留对完整助手网关的依赖。

```bash
adb install -r out/tests/TakuMemoryTests.apk
adb shell am instrument -w -e suite intents org.agentos.memorytests/org.agentos.memory.StoreTests
```

本次主机对照使用与 APK 相同的 Java 分类、分词和编码代码及桌面 ONNX Runtime。模拟器专项通过 321 个断言，测试包走纯关键词路径。另外安装开发签名、关闭调试入口的独立 APK，直接用 Memory Provider 确认真正的端侧编码、短句入库、敏感内容排除、追问和显式开关。未运行完整助手联调、真机功耗或长期问答评测。
