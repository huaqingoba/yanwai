# 关系报告生命周期修复验收

版本：2.11.2（106）。本次修改通知生命周期、微信内历史列表和报告失败分类。

## 通知与任务

关闭抽屉原本没有直接调用 `ReportJobs.cancel`、`ReportWorker.cancel` 或通知清理。原有问题是 `ReportWorker.doWork()` 的 `finally` 无条件清除所有通知：网络等待也会清除，成功时没有完成通知；清理函数还包含完成通知通道。

| 改造位置 | 行为 |
| --- | --- |
| [ReportWorker.kt:36](../app/src/main/java/dev/jev/wechatmood/report/ReportWorker.kt#L36) | 模块 App 内的 WorkManager 调用 `setForeground`，进度通知属于其 `dataSync` 前台服务。 |
| [ReportWorker.kt:55](../app/src/main/java/dev/jev/wechatmood/report/ReportWorker.kt#L55) | 网络等待改为同一 Worker 内的有界重试，保留前台服务；沿用最多三次、30/60 秒等待和五分钟无进展期限。 |
| [ReportLifecycle.kt:21](../app/src/main/java/dev/jev/wechatmood/report/ReportLifecycle.kt#L21)、[ReportJobs.kt:232](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L232) | attempt 清理读取持久化任务状态；ACTIVE 保留通知，终态才清除进度。兼容执行分支也复用此规则。 |
| [ReportNotifications.kt:98](../app/src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt#L98) | `clearProgress` 仅清理进度；完成通知不受 Worker 退出和应用启动时孤儿进度清理影响。 |
| [ReportJobs.kt:281](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L281)、[ReportNotifications.kt:61](../app/src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt#L61) | 完整报告落盘并提交未读标记后，清进度并发布「报告已生成」。点击打开对应报告，已读或删除清除该报告的完成通知。 |
| [ReportPanelSession.kt:9](../app/src/main/java/dev/jev/wechatmood/report/ReportPanelSession.kt#L9)、[ReportPanel.kt:157](../app/src/main/java/dev/jev/wechatmood/report/ReportPanel.kt#L157) | 关闭面板只销毁状态订阅和操作弹窗；提交协程及模块 Worker 不属于面板 scope。 |

Android 拒绝前台服务时沿用已有的降级进度通知；通知权限或通道被系统关闭时，任务磁盘状态仍为准。面板开关不参与这些决定。

2026-12-11 设备只读核查（设备本地时间）：ticket 1375731720 在 12:17:52 开始模型请求，12:17:58 报 `MODEL_OUTPUT`；继续生成的 ticket 1375731721 在 12:18:18 开始，12:18:24 再次报同类失败。没有关闭面板触发取消的日志。12:21 和 12:40 两次服务检查均无运行中的报告服务；`report-work` 仅保留两个输入快照，未出现批次或最终结果，`files/reports` 不存在。该次通知消失符合任务失败的生命周期，不能据此认定抽屉取消任务。旧版本已把解析异常统一转换为 `MODEL_OUTPUT`，无法从旧日志还原是语法错误还是字段缺失。

任务进行时，成功批次写入 `files/report-work/<draft>/batch-N.json`；完整报告发布时才写入 `files/reports/`。因此长任务中应同时观察 checkpoint 文件，而非要求最终报告目录持续增长。新增离线测试执行真实 `ReportWorker.doWork()`：关闭抽屉订阅后断言 Worker 仍运行、通知保留、清理和停止次数均为零，随后放行执行并验证最终报告落盘，结束才清理通知。

## 历史页方案

选择微信侧内嵌 Dialog。原路径启动 `ReportListActivity`，微信 Activity 暂停时 [MessageSniffer.kt:219](../app/src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt#L219) 会更新账号 epoch 并销毁整个宿主 UI。仅保存一个“曾打开抽屉”标记不足以安全还原旧账号、编辑内容和异步请求。

[ReplyHostUi.kt:226](../app/src/main/java/dev/jev/wechatmood/hook/ReplyHostUi.kt#L226) 现在打开 [ReportHistoryDialog.kt:45](../app/src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt#L45)，列表及报告详情均在微信子窗口中显示。返回列表、返回面板或系统返回都只关闭当前子窗口，原抽屉及其 talker、范围、生成状态、编辑内容保持在原实例中。报告详情支持保存 HTML，列表支持长按删除和刷新。

[ReportHistoryBridge.kt:58](../app/src/main/java/dev/jev/wechatmood/report/ReportHistoryBridge.kt#L58) 经现有 Provider/备用 Binder 的调用方校验，在模块进程读写报告。列表和 HTML 经文件描述符传输，避免 Binder 大字符串；报告编号还要匹配当前 talker。已读只在详情加载成功后提交。

## 失败分类和重试

[ReportAnalyzer.kt:108](../app/src/main/java/dev/jev/wechatmood/report/ReportAnalyzer.kt#L108) 区分响应信封、JSON 语法和报告契约校验；[ReportJson.kt:14](../app/src/main/java/dev/jev/wechatmood/report/ReportJson.kt#L14) 把未闭合字符串、对象、数组等读取到末尾的情况识别为截断。类型化异常通过 `ReplyHttpClient` 原样返回，不再被折叠为通用格式错误。

| 类型 | 触发条件和提示 |
| --- | --- |
| `REPORT_JSON` | 非法 JSON、重复键、尾随文本等；提示 JSON 语法解析失败。 |
| `REPORT_FIELDS` | 顶层或嵌套必需字段缺失；提示字段缺失，并附本地已知字段名，如 `summary`、`sternberg.commitment`。 |
| `TRUNCATED` | `finish_reason=length`，或严格 JSON 读取到末尾仍未完成；提示输出被截断。 |
| `REPORT_VALIDATION` | JSON 合法，但字段类型、评分范围、证据 ID 或空值理由不符合契约。 |
| `REPORT_RESPONSE` | `choices/message/content` 结构或结束原因不符合接口契约。 |
| `REPORT_REFUSED` | 明确 refusal 或 `content_filter`。 |

提示只包含本地文案和本地字段路径，不回显模型响应正文。

[ReportPanel.kt:142](../app/src/main/java/dev/jev/wechatmood/report/ReportPanel.kt#L142) 的失败/取消弹窗明确说明：

- **继续生成**：保留原聊天快照和成功批次，只重试未完成部分。`RESUME` 创建新 ticket，沿用原 draft；若模型或地址发生变化，沿用已有保护要求重新生成。
- **重新生成**：按当前选中范围重新读取聊天，创建新 draft，从第一批开始。

报告没有独立推进聊天消费水位线的写操作。进度依据 [ReportWork.kt:93](../app/src/main/java/dev/jev/wechatmood/report/ReportWork.kt#L93) 中已验证且原子落盘的批次；失败既不写失败批次，也不更新 `lastProgressAt`。成功批次保留，最终综合失败时也复用所有成功批次。已有整理水位线回归 `aFailedSeventhWindowHasTwoHttpAttemptsAndKeepsSixCommittedWindows` 同样通过。

## 回归用例与构建

新增测试：

- `ReportWorkerExecutionTest.closingDrawerOnlyCancelsStatusSubscriptionAndWorkerStillWritesReport`
- `ReportLifecycleTest.attemptCleanupRetainsActiveNotificationAndOnlyClearsFinishedTask`
- `ReportLifecycleTest.failedOutputDoesNotAdvanceProgressAndResumeKeepsDraftWhileRegenerateReplacesIt`
- `ReportBackgroundTest.malformedSecondBatchPreservesFirstCheckpointAndResumeSkipsItWhileRegenerateStartsAtFirst`
- `ReportTest.reportFailureDistinguishesJsonMissingFieldsValidationAndTruncationAcrossHttp`
- `ReportTest.strictReportJsonReportsIncompleteObjectsArraysAndStringsAsTruncated`
- `ReportHistoryDialogTest.historyEntryRoundTripKeepsExactReportIdentityAndVisibleMetadata`
- `ReportHistoryDialogTest.historyAndReportDetailStayInHostDialogsWithoutLaunchingActivityOrDismissingDrawer`
- `ReportHistoryDialogTest.completionNotificationSurvivesWorkerCleanupAndApplicationRecovery`

调整已有重试回归为 `ReportWorkerExecutionTest.doWorkKeepsForegroundDuringBackoffAndClearsOnlyAfterThirdNetworkFailure`，断言两次等待期间没有清通知，第三次失败后才清理。

最终执行：

```bash
JAVA_HOME=/workspace/jdk-17.0.13+11 PATH=/workspace/jdk-17.0.13+11/bin:$PATH \
  /workspace/gradle-8.13/bin/gradle --offline --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Pandroid.aapt2FromMavenOverride=/workspace/tools/aapt2 \
  :app:assembleDebug :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL`；117 个测试类，795 项测试，0 失败、0 错误、0 跳过。产物为 `app/build/outputs/apk/debug/app-debug.apk`。本次完成离线验证及设备只读核查，未安装 APK，未执行新版本的设备 UI 测试。构建结束后未发现遗留的 Gradle/Kotlin 编译或项目服务器进程。
