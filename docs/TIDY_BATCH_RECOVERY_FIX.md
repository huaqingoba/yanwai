本次修复了档案整理因单批证据不合格而反复停在同一窗口的问题，并补上服务端错误自动重试、截断拆批、JSON 部分恢复和失败窗口补跑。排查基线为 `c28a7db`。已完整读取任务指定的六个文件；前置 `job_cc4cfdbe` 的退出码为 0。

根因与证据

原文案唯一生成点是基线 `app/src/main/java/dev/jev/wechatmood/memory/ConversationBatchProtocol.kt:218`。`firstUnconsumed()` 在第 221 行开始检查数量声明、来源完整性和未被证据校验接受的操作。下面的行号均指修复前的基线，可用 `git show c28a7db:<文件>` 核对。

| 失败情况 | 是否生成“档案证据或模型结果不完整” | 原分支 |
| --- | --- | --- |
| HTTP 非 2xx | 否，抛类型化 HTTP 错误 | `reply/ReplyHttpClient.kt:101` |
| `finish_reason=length` | 否，生成“模型输出被截断” | `reply/ReplyHttpClient.kt:103`、`memory/ConversationBatchProtocol.kt:175` |
| 整段 JSON 语法失败、缺少 `memory_changes` 数组 | 否，异常被转为 `MODEL_OUTPUT` | `reply/ReplyProtocol.kt:202`、`memory/ConversationBatchProtocol.kt:190`、`reply/ReplyHttpClient.kt:111` |
| 数组中的对象缺少必需字段、不是对象或引用错误 | 是，对象不进入 `consumed` | `memory/ConversationBatchProtocol.kt:226`、`memory/ConversationMemory.kt:257` |
| 声明的 `memory_changes_count` 大于返回项数 | 是，整批来源均不确认 | `memory/ConversationBatchProtocol.kt:224` |
| 来源消息不完整、ID 不在本批、发言人不符、原话/约定证据不合格 | 是 | `memory/ConversationBatchProtocol.kt:225`、`memory/ConversationMemory.kt:265` |
| 普通非 compact 请求返回超过 20 项操作 | 是，旧解析上限使后面的操作未被接受；compact 全窗口请求不受此上限影响 | `memory/ConversationBatchProtocol.kt:193` |

不存在“第 3 批”的特殊限制，也没有要求每条消息必须对应一条 fact。真正放大问题的是基线 `memory/ContactLearning.kt:750`：遇到 `insights.unfinished`，在入库前就把有效结果也转成异常；`FullTidy.attempt()` 原样重发一次后，在 `ContactLearning.kt:776` 暂停整个计划。下次仍提交同一个失败窗口，所以固定内容上的校验问题会反复出现。此前已完成的批次本来就逐批保存，但失败批次内部已经通过校验的档案会被这条异常路径丢弃。

截图能证明进入了数量/证据校验分支，无法进一步分辨第 3 批是哪条操作被拒绝，也不能据此认定是 `finish_reason=length`。本次没有该次服务端原响应或原始聊天文本，因此没有虚构具体失败 ID、实际请求字符数或服务端截断原因。服务端 503 截图对应独立的 HTTP 分支。

请求体与新预算

修复前已显式设置 `max_tokens=2400`，不是没有设置。`AnalysisThinking.apply()` 只添加/移除思考控制，不会扩大这个输出预算。当前批次使用全新的两条请求消息（system + user），不会重放前面批次的原始聊天或完整模型结果；只带入已落库的档案摘要，按最多 20 条、约 2400 字符筛选。输入在前几个批次可能因新增档案略增，但不会随批次无限累加。

代码基线的手动窗口实际上允许最多 2000 条/60000 字符，并非截图所述的 30 条；普通自动请求以 16000 字符限制。如此大的输入仍共用 2400 token 输出预算，事实密集时会增加输出截断、数量声明不符和漏项风险。

现在 `memory/TidyEstimate.kt:173` 为新档案手动窗口设定最多 20 条、按约 16000 字符提前分批（预留提示词、已有档案和协议开销）。依据是每条 fact 带操作、主题、结论和原话等多个字段，30 条以上的事实密集输入不应继续搭配固定小输出预算。口吻窗口保持既有策略；用户选择的自动触发阈值仍有效，默认值本来就是 20。

`memory/ConversationBatchProtocol.kt:161` 的预算为：

```text
max_tokens = min(8000, max(2000, ceil(文本字符数 / 1000) × 500, 本批消息数 × 200))
```

文本字符数包含 system 和 user 中的文字证据、已有档案及元数据，不把图片 base64 当作文字。旧版已经保存的窗口仍按原冻结成员提交，超过模型输出上限时才走明确的拆半恢复，不改动其成员校验或丢失原选择。

合成请求测量测试的实测结果：20 条当前消息、16 条被选中的已有档案，user 文本 4124 字符，system + user 共 5251 字符，`max_tokens=4000`。这组数来自测试夹具，不代表用户截图中的第 3 批。每次真实整理请求现记录 `TIDY_MODEL_REQUEST` 的消息数、`text_chars`、`max_tokens`；日志不记录聊天原文、图片或 Key。

恢复与持久化行为

- `memory/TidyBatchExtractor.kt:33`：发现 `length` 就按来源消息拆成两半，每半各执行一次模型输出尝试；不会递归无限拆分。分界处必要的上一条提问/提议只作上下文保留，避免答案失去证据。单条来源无法继续二分时保留为未完成。
- `memory/ProfileModelOutput.kt`：先解析响应外壳；JSON 尾部损坏时仅扫描根级 `memory_changes` 数组，按字符串转义和括号栈提取完整对象，丢弃最后未闭合对象。嵌套同名数组和字符串中的括号不会被误当作事实。恢复对象仍须通过字段、ID、发言人和证据校验，至少一条有效就能保存。
- 未知的尾部可能涉及任意来源，所以“保存有效 fact”与“确认整条消息已完整处理”分开。未完成来源不发处理回执；拆分后成功的一半使用精确 ID 集合确认，重试不会补跑已成功的另一半。同一来源可在补跑时补充另一个主题。
- 完整但不合格的档案输出会原批再尝试一次；`length` 使用拆半恢复替代原样重发。移除了原来包裹整个模型请求的通用重试，避免 HTTP 退避耗尽后又多跑一轮。
- `memory/FullTidy.kt:132`：失败窗口只保留未完成 ID 边界、所需历史文字和图片引用，继续后续窗口。档案变更、回执、剩余窗口及进度在同一联系人存储提交中保存。新面板、旧直接整理入口和手动补跑入口共用窗口机制。
- 所有窗口遍历结束仍有失败时才显示未完成状态，列出批号、条数和网络/截断/JSON/数量/证据原因；补跑只读取剩余窗口。多个不相邻失败窗口保留各自下边界，不会把中间成功区间重发。
- 图片清理会保留失败历史和缓冲区仍引用的文件。取消、清空轨道和关闭总开关都会清理相应缓冲区。

自动重试与界面

`memory/TidyModelRetry.kt:14` 使用可取消的协程延迟，首次请求之外最多重试 3 次，依次等待 5/15/45 秒。因此“三次重试均失败”的 HTTP 模拟包含 1 次初始失败 + 3 次失败重试，共 4 个 POST。每个 POST 禁用 OkHttp 隐式重发，每次尝试单独限制 120 秒，退避和拆批不再共用一个 120 秒总超时。

| 错误 | 行为 |
| --- | --- |
| 502 / 503 / 504 / 429、连接超时或中断 | 有界自动退避重试；耗尽后保留 HTTP 码并提示“已重试 3 次” |
| 403 + quota 错误码或明确额度不足说明 | “模型账户额度不足”，不重试 |
| 401 | “API Key 无效或模型权限不可用”，不重试 |
| 400 参数错误 | “请求参数错误”，不重试 |

重试阶段进度仍是 RUNNING，显示例如“第 2 批失败，正在重试（第 2/3 次）”，不发终态反馈或弹失败框。配置/额度错误会停止本次请求序列并保留计划，避免继续向后续批次发送无意义请求。最终失败时“重试未完成部分”使用主按钮样式，弹窗按钮使用主题强调色并适配夜间文字对比度。

验证与测试名

离线执行：

```bash
export JAVA_HOME=/workspace/jdk-17.0.13+11
export PATH="$JAVA_HOME/bin:$PATH"
/workspace/gradle-8.13/bin/gradle --offline --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Pandroid.aapt2FromMavenOverride=/workspace/tools/aapt2 \
  :app:assembleDebug :app:testDebugUnitTest
```

全套 843 个测试、121 个测试类通过，失败/错误/跳过均为 0；新增 `memory/TidyBatchRecoveryTest.kt` 中 18 个用例：

1. `lengthResponseAutomaticallySplitsIntoTwoOneShotRequests`
2. `truncatedJsonRecoversCompleteFactsButDoesNotAcknowledgeUnknownSources`
3. `recoveryRejectsNestedArraysIncompleteObjectsAndInvalidEvidence`
4. `two503ResponsesAutomaticallyRetryAndFinishWithoutFailureFeedback`
5. `threeFailed503RetriesStopWithExplicitRetryCount`
6. `authQuotaAndParameterErrorsNeverRetryAndDoNotExposeServerSecrets`
7. `gatewayAndRateLimitErrorsRetryButQuotaOn429DoesNot`
8. `connectionTimeoutUsesTheSameBoundedRetryPolicy`
9. `cancellationDuringBackoffDoesNotSendAnotherRequest`
10. `failedMiddleBatchPreservesPartialFactsAndContinuesLaterWindowsAcrossReopen`
11. `nonAdjacentFailedWindowsRetryOnlyTheirOwnRanges`
12. `budgetsScaleWithInputAndProfileWindowsStayWithinTwentyMessages`
13. `persistentInvalidOutputRetriesOnceRetainsFactsAndContinuesTheNextBatch`
14. `truncatedHalvesRetainRecoveredFactsWhenTheOtherHalfStillFails`
15. `splitRetainsAnAdjacentProposalAsContextForItsAnswer`
16. `originalHistoryAndImageTokensSurviveDeferredWorkAndCancelCleansBuffers`
17. `missingFieldsAndWrongFactCountHaveSpecificReasons`
18. `requestMeasurementsIncludeBoundedContextAndOnlyCurrentBatchMessages`

原有恢复、费用估计及错误分类测试同步更新，继续覆盖全部 18342 个消息 ID 的分批提交与回执、不重复记忆、轨道隔离和取消。测试使用本机模拟服务，退避用注入的等待函数记录准确的毫秒序列，不访问真实模型。

产物：`app/build/outputs/apk/debug/app-debug.apk`；测试报告：`app/build/reports/tests/testDebugUnitTest/index.html`。未执行设备 UI 测试。未新增依赖，未修改 `version.properties`，未 commit/push，未操作 Eta 生命周期。
