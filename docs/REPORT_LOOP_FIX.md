# 报告卡在 1/1：根因、修复与验收

本次指定的 `ReportWorker.kt`、`ReportJobs.kt`、`ReportJobService.kt`、`ReportSubmission.kt`、`ReportPanel.kt` 已全文读取，并追踪了桥接、抽屉、范围选择、通知、批次和 HTTP 调用。代码与测试在当前检出目录修改，没有提交、推送、修改版本或执行设备 UI 操作。

## 循环根因

修复前 `report/ReportJobs.kt:107` 在 `schedule()` 中打印：

```kotlin
MoodLog.i("REPORT_START stage=scheduled ticket=${run.id}")
progress(ctx, owner, run)
```

修复前同文件 `137–143` 行把状态查询当成恢复调度入口：

```kotlin
@Synchronized fun status(ctx: Context, owner: String): Bundle {
    cleanOrphans(ctx)
    val current = run(ctx, owner)
    if (current?.phase == ReportPhase.ACTIVE && !ReportJobService.isFallback(current.id)) {
        schedule(ctx, owner, current)
    }
    // ...
}
```

同文件原 `200–202` 行的 `progress()` 发通知并调用 `changed()`；原 `52–53` 行的 `changed()` 调用 `ContentResolver.notifyChange()`。`ReportPanel.watch()` 的 `35–36`、`51` 行收到观察事件后再次查询状态。因此闭环为：

```text
Panel 初次读状态 / 窗口获得焦点
  → ReportJobBridge.dispatch(REPORT_PROGRESS)
  → ReportJobs.status()
  → schedule() → enqueueUniqueWork(KEEP) → scheduled 日志
  → progress() → NotificationManager.notify() → changed() → notifyChange()
  → Panel ContentObserver → 再读状态 → 重复
```

`KEEP` 只约束 WorkManager 的执行记录，无法消除重复创建请求、日志、通知和观察者回调。`status()` 持有 `ReportJobs` 对象锁，密集读取还会争用 Worker 进入执行所需的同一把锁；源码没有公平性保证。这解释了毫秒级 `scheduled` 日志风暴和没有进入分析的现象，但现有日志不能单独证明系统调度是否也受其他条件限制。

这行日志不在 `doWork()`，也不是 `Result.retry()` 立即重试。原 `ReportWorker.kt:51` 已配置 30 秒指数退避；原 `29` 行的 `retry()` 只在执行返回网络延后时触发，不过确实没有次数上限。备用执行器原 `ReportJobService.kt:46–48` 也会无限递归重试。

微信侧原提交已有 `preparing` 和模块侧 ACTIVE 校验，重复提交会报错。此次发现的自动调度入口是模块侧 `status()`，不是口吻、档案、历史或范围按钮主动调用提交。**打开面板冒出通知也来自这条错误入口**：残留 ACTIVE 状态会在首次查询时触发 `schedule → progress`，即使 Worker 尚未执行也能显示“正在生成”。该入口已删除。

## 最终实现

- [ReportJobs.status](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L177) 只读任务、断点、未读标记和通知设置；不调度、不写状态、不发通知、不广播、不处理超时。
- [ReportLifecycle](../app/src/main/java/dev/jev/wechatmood/report/ReportLifecycle.kt) 在模块锁内处理幂等提交。同 owner、talker、范围（包含自定义条数）的 ACTIVE 请求直接返回原 ticket，不创建快照或 WorkRequest。其他范围不能替换运行任务。仅显式提交或继续生成才能调度。
- [ReportPanel](../app/src/main/java/dev/jev/wechatmood/report/ReportPanel.kt#L79) 状态读取失败时停止本次按钮操作；重复点击准备中的任务不再提交。生成入口携带已确认范围，未确认的重新生成须确认范围后才能提交。打开面板、切口吻/档案、历史、范围选择和刷新没有提交路径。
- [ReportWorker](../app/src/main/java/dev/jev/wechatmood/report/ReportWorker.kt) 校验 owner/ticket 和持久化状态后登记执行，开启通知，进入快照读取、模型校验、真实 LLM 调用、批次写入和归档。前台通知被系统拒绝时记录原因，尝试普通进度通知，继续执行。成功、失败、取消分别收尾；原先执行失败却返回 WorkManager success 的歧义已消除。
- WorkRequest 使用 ticket 级唯一名、`KEEP`、30 秒指数退避。网络失败至多执行 **3 次总尝试**（至多 2 次自动重试，间隔 30/60 秒），计数同时持久化，进程重建也不能从头无限重试。移除可能无限等待的 CONNECTED 约束，让执行阶段给出网络结果；连续无进展五分钟仍会失败。
- [ReportJobService](../app/src/main/java/dev/jev/wechatmood/report/ReportJobService.kt) 备用路径使用同样的三次总尝试和指数退避。退避期间保留 Job，取消可以阻止下一次尝试；取消旧 ticket 不会误伤新任务。
- [ReportProgressTimeout](../app/src/main/java/dev/jev/wechatmood/report/ReportProgressTimeout.kt) 和任务监控覆盖排队、执行、网络延后及恢复。只有成功写入校验后的批次/最终结果才推进 `lastProgressAt`，读状态、开始执行、日志和通知更新不会续期。连续五分钟无进展写入 FAILED 和明确原因，取消执行并清除通知，迟到结果不能继续写。进程不存活期间无法实时执行计时器；应用再次启动时按持久化时间立即处理过期状态。
- [ReportNotifications](../app/src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt) 只由实际执行创建进度通知。WorkManager 更新自己的前台通知，备用路径更新普通通知，避免同时创建两份。完成/失败/取消后清除无 tag 的前台通知、带 tag 的进度通知以及旧结果通知；不再发布完成/失败后的常驻结果通知。结果和失败原因保留在面板/历史。应用启动只监控已有任务、清理孤儿通知，不重新 enqueue、不创建通知。
- Manifest 补齐 `FOREGROUND_SERVICE_DATA_SYNC`、`SystemForegroundService` 的 `dataSync` 类型；`ForegroundInfo` 同时提供该类型，避免 target 35 下前台服务类型缺失。

## 日志规则

| 日志 | 打印时机 |
| --- | --- |
| `REPORT_START stage=confirmed` | 微信侧用户确认生成，且通过准备中去重后 |
| `REPORT_START stage=submit` | 模块侧真正创建新快照/ticket，重复提交不打印 |
| `REPORT_START stage=scheduled` | 显式新任务/继续生成入队时，每个 ticket 一次；当前在 `ReportJobs.kt:162` |
| `REPORT_RUN stage=analyzing` | 输入和模型配置验证成功、进入分析时；标记随 ticket 持久化，同 ticket 只打印一次 |
| `REPORT_LLM_CALL` | 每次实际进入模型生成流程；不足 10 条按已有规则生成不足说明 |
| `REPORT_RENDER` | 已验证的批次/最终结果写入及归档 |
| `REPORT_RETRY stage=network_deferred` | 允许延后重试时，携带 attempt 和 backoff_seconds，最多两次 |
| `REPORT_FAILED stage=retry_exhausted` | 达到三次总尝试上限，状态由 ACTIVE 转为 FAILED 时一次 |
| `REPORT_FAILED stage=timeout` | 连续五分钟无进展，状态由 ACTIVE 转为 FAILED 时一次 |
| `REPORT_DONE` | 报告归档和未读标记写入完成 |

状态轮询、窗口焦点和重复读取均不打印开始/调度/分析日志，也不会产生后续状态通知。`REPORT_FOREGROUND_UNAVAILABLE` 记录系统拒绝前台服务，`REPORT_EXECUTION_ERROR` 保留执行异常的诊断信息。

## 新增测试

`ReportLifecycleTest`：

- `duplicateSubmissionCreatesOnlyOneWorkRequestAndNoNotificationBeforeExecution`
- `statusPollingNeverEnqueuesWritesNotifiesOrExtendsDeadline`
- `openingPanelWithoutGenerateHasZeroEnqueuesAndZeroNotifications`
- `separateOwnersDoNotShareActiveSubmissionButAnotherRangeCannotReplaceRunningJob`
- `threeNetworkFailuresStopRetriesAndPersistExplicitFailure`
- `persistedAttemptsSurviveRecreatedLifecycleAndPreventFourthExecution`
- `timeoutFailsWithoutStatusPollingAndLateCheckpointCannotWrite`
- `onlySuccessfulCheckpointExtendsFiveMinuteDeadline`
- `cancelAndResumeRequireExplicitCommandsAndClearNotifications`
- `watchdogCancelsSuspendedExecutionAndRunsCleanup`
- `watchdogAllowsCompletedExecution`

`ReportWorkerExecutionTest` 直接调用真实 `doWork()`，替换 Android 调度/通知边界，模型使用本地 MockWebServer：

- `doWorkRetriesTwiceThenFailsOnThirdNetworkFailureAndClearsEveryNotification`
- `doWorkWithInvalidInputNeverStartsExecutionOrNotification`
- `doWorkClearsNotificationAndPersistsFailureWhenExecutionThrows`
- `doWorkClearsNotificationOnCancellation`
- `doWorkReadsFrozenSnapshotCallsLlmAndWritesResultForSixteenMessages`

`ReportWorkerTest`：

- `workRequestUsesThirtySecondExponentialBackoff`
- `workerResultKeepsFailureDistinctFromSuccessAndStopsAfterThreeAttempts`

“只打开面板”用例计数真实生命周期组件的 enqueue/通知边界，并检查 Panel watch 与状态适配器保持只读；未运行 Android UI 自动化或检查真实系统通知外观。

## 构建与全量验收

```bash
export JAVA_HOME=/workspace/jdk-17.0.13+11
export PATH="$JAVA_HOME/bin:$PATH"
/workspace/gradle-8.13/bin/gradle --offline --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Pandroid.aapt2FromMavenOverride=/workspace/tools/aapt2 \
  :app:assembleDebug :app:testDebugUnitTest
```

两项任务通过。JUnit XML 汇总：116 个测试类、786 项用例，0 失败、0 错误、0 跳过；报告相关 52 项通过，其中本次新增 18 项。已核对合并 Manifest 的 Application、前台服务类型与权限。`git diff --check` 通过，`version.properties` 无差异，预先存在的 `gradle/libs.versions.toml` 改动保留。构建进程已退出。

产物：[app-debug.apk](../app/build/outputs/apk/debug/app-debug.apk)，SHA-256：`25999250fa4ba5dd527778e77fb9a1bfb010b45bc5764a8db1c0ebb1bcee03f8`。本次未安装 APK，未使用真机调用在线模型。

## 用 logcat 复验

在手机端通过现有 `phone` 通道只读观察，不固定旧 PID（进程 PID 会变化）：

```bash
phone sh 'logcat -v threadtime -s WeChatMood:I'
```

1. 无运行任务时只打开“帮我回”抽屉，切换口吻/档案，打开历史、范围选择并刷新：不应出现新的 `confirmed`、`submit`、`scheduled`、`analyzing`；通知应为零。
2. 点“生成报告”并确认范围：同一新 ticket 只出现一条 `scheduled`，随后有一条 `REPORT_RUN stage=analyzing`、`REPORT_LLM_CALL`，再到 `REPORT_RENDER`、`REPORT_DONE`。反复读取进度不会再增加 `scheduled`。
3. 生成期间重复点击/提交同一范围：原 ticket 保持不变，不能出现新 WorkRequest 或新 scheduled 日志；进度通知最多一份。
4. 网络延后时最多看到两条 `REPORT_RETRY`（30/60 秒退避），第三次失败有 `stage=retry_exhausted`；连续五分钟没有新断点则有一条 `REPORT_FAILED stage=timeout` 和明确原因。两者均不能无限停在 ACTIVE 1/1。
5. 完成、失败、取消后进度通知消失。可用以下只读命令辅助核对系统记录：

```bash
phone sh 'dumpsys notification --noredact' > /workspace/shots/report-notifications.txt
phone sh 'dumpsys jobscheduler dev.jev.wechatmood' > /workspace/shots/report-jobs.txt
```

logcat 只能确认事件顺序；通知数量与实际显示需在设备上验收。打开已有运行任务的面板可以看到原任务进度，面板本身不能创建、续期或重调度它。
