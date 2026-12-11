# 关系报告后台生成评审与验收

> 本文记录早期 JobScheduler 方案。当前 WorkManager 的调度、通知与超时规则，以及卡在 1/1 的修复和验收，见 [REPORT_LOOP_FIX.md](REPORT_LOOP_FIX.md)。

## 评审结论

| 原方案 | 判断与实施选择 |
| --- | --- |
| 进程级协程 | 能跨过抽屉销毁。微信暂停或切换聊天会更新界面会话标识，系统回收宿主时内存任务会丢失。微信只在用户选择的会话采集快照，经现有 UID 校验的桥交给言外。 |
| 微信内前台服务 | Android 根据已安装包的 Manifest、组件和 UID 识别服务。Hook 无法给微信的 Manifest 增加言外的服务。显式启动言外的组件，进程和前台优先级也属于言外。借用微信已有服务会耦合宿主的停止、保活与通知策略。 |
| FGS 类型与替代方案 | 本项目 targetSdk 35。若由言外在允许的前台启动窗口运行 FGS，上传与下载模型数据适用 `dataSync`，需要 `FOREGROUND_SERVICE` 和 `FOREGROUND_SERVICE_DATA_SYNC`。Android 15 对目标 35 的应用按类型共享每 24 小时累计六小时的后台配额。Android 14 的 `shortService` 约三分钟，多批请求可能超时。选择原生 JobScheduler，API 31+ 优先加急，系统拒绝加急申请时提交普通任务。API 28–30 直接排普通任务。WorkManager 也受系统调度约束，且需要新增依赖。 |
| 进度、成功与失败通知 | 可行。言外管理两个渠道，点击成功通知直达私有报告查看页。API 33+ 的授权属于言外。拒绝权限或关闭渠道时，面板仍可查询进度、取消及查看失败原因。 |
| 面板红点 | 可行。模块持久保存最新未读报告的编号，微信面板订阅变化。打开对应报告后清除红点，打开列表或较旧的报告会保留最新提示。 |
| 取消与批次 | 本次检出的 ReportAnalyzer 原本每份报告最多一次模型调用。现有 `lastBatchUpTo` 归属于口吻和档案的 FullTidy，其游标不能表达关系报告结论。大样本使用独立的报告批次，保存已验证结论，小样本沿用原流程。 |

微信在可见、用户主动操作且组件允许跨包访问时，可以向言外发起请求。系统只会把已注册、在时限内调用 `startForeground()` 并满足类型和通知要求的服务识别为前台服务。Android 12+ 对相关目标版本限制从后台启动 FGS，单次 Provider 调用本身不能保证言外取得启动资格。

系统调度持有执行期间的唤醒锁。切应用、关闭抽屉、普通锁屏后仍能工作。深度 Doze、断网、配额、用户限制后台或厂商电源管理都可能推迟执行。系统停止任务时可以重调度。远端已接收而本机尚未写入断点的在途请求，恢复后可能重新计费。模型明确返回的错误交给用户决定是否重试。

Android 平台依据见 [前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types)、[后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)、[FGS 超时](https://developer.android.com/develop/background-work/services/fgs/timeout)、[JobInfo.Builder](https://developer.android.com/reference/android/app/job/JobInfo.Builder)、[Doze](https://developer.android.com/training/monitoring-device-state/doze-standby) 和[通知权限](https://developer.android.com/develop/ui/views/notifications/notification-permission)。

## 任务、通知与断点

- 点面板「生成报告」时，在微信主线程固定一条用于核对账号的消息。范围弹窗从同一账号数据库统计会话总数。选定范围的查询、已有转写读取及快照传输在后台完成。快照交付后，即使微信进程被回收，言外也有执行所需的全部输入。若交付前宿主退出或连接失败，面板能核实是否受理。[聊天历史取数与验收](CHAT_HISTORY.md)
- 小于 10 条直接保存数据不足说明。10–300 条只发一次模型请求。超过 300 条按时间顺序均分为每批至多 300 条，最后一次请求综合各批经过校验的结论，综合阶段的证据 ID 必须出现在批次引用中。进度区分等待执行、第几批、综合和保存。
- 草稿位于言外私有的 `filesDir/report-work/<draft>/`。每个批次完成后原子写入 `batch-<序号>.json`，综合结果先写 `result.json`。系统中断后重新调度，用户取消或模型报错后可点「继续生成」。恢复使用原快照，从第一个缺失的批次开始。有最终结果时直接重试保存。面板「重新生成」可更换范围或模型并替换旧草稿。成功后清理输入和批次文件。
- 进度渠道 `relationship_report_progress` 使用 LOW 和持续通知，运行中提供「取消」。结果渠道 `relationship_report_results` 使用 DEFAULT，成功显示联系人、实际条数并直达对应报告，失败显示本地可读原因。两个渠道可以独立设置。选择 JobScheduler 后，Manifest 无需 FGS 类型、FGS 权限或应用唤醒锁权限。Android 14+ 对目标 34+ 应用使用网络约束的任务要求 `ACCESS_NETWORK_STATE`。
- 通知可在言外「关系报告 → 开启通知」授权或调整。权限弹窗在言外 Activity 中由用户触发。拒绝授权时仍受理任务，面板继续提供进度、取消、失败原因、续跑及成功红点。普通系统通知的可见性服从用户的权限、渠道和锁屏设置。
- 红点保存在言外私有 SharedPreferences **`relationship_report_jobs`**，键为 **`unread.<ownerHash>`**，值为 **`<talkerHash>/<stamp>`**。`ownerHash = digest(调用方 UID 字符串, digest(已核实账号或空字符串, talker))`，其中 `digest` 使用项目的长度编码和 SHA-256。未能核实账号时，同一微信 UID 下相同 talker 共用未核实会话的状态。只允许打开成功的报告或删除同一份报告清除相同编号。读历史列表、打开旧报告和处理迟到的旧取消按钮都不会覆盖新任务。

## 实施改动

| 改动 | 文件与行号 |
| --- | --- |
| 网络约束、通知权限、系统绑定的 JobService 和私有取消接收器 | [AndroidManifest.xml:4](../app/src/main/AndroidManifest.xml#L4)、[AndroidManifest.xml:32](../app/src/main/AndroidManifest.xml#L32) |
| 两个宿主入口共用后台任务，关闭抽屉只释放所附的界面和观察者 | [ReplyHostUi.kt:220](../app/src/main/java/dev/jev/wechatmood/hook/ReplyHostUi.kt#L220)、[ReportRangeDialog.kt:51](../app/src/main/java/dev/jev/wechatmood/report/ReportRangeDialog.kt#L51) |
| 一键生成固定原始聊天行，已有语音转写按原账号核对 | [MessageSniffer.kt:380](../app/src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt#L380)、[ReplyDatabaseHistory.kt:136](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L136) |
| 进程级提交协程、原会话快照、离开面板后仍可完成的提交和控制命令 | [ReportSubmission.kt:22](../app/src/main/java/dev/jev/wechatmood/report/ReportSubmission.kt#L22)、[ReportSubmission.kt:34](../app/src/main/java/dev/jev/wechatmood/report/ReportSubmission.kt#L34) |
| 复用 UID 校验和 Provider/绑定服务双通道，文件描述符传快照，用言外身份调度 | [SettingsProvider.kt:44](../app/src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt#L44)、[ReportJobBridge.kt:27](../app/src/main/java/dev/jev/wechatmood/report/ReportJobBridge.kt#L27)、[ReportJobBridge.kt:42](../app/src/main/java/dev/jev/wechatmood/report/ReportJobBridge.kt#L42) |
| 任务登记、代次校验、取消与续跑、成功归档和未读标记 | [ReportJobs.kt:67](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L67)、[ReportJobs.kt:111](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L111)、[ReportJobs.kt:148](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L148)、[ReportJobs.kt:193](../app/src/main/java/dev/jev/wechatmood/report/ReportJobs.kt#L193) |
| 系统执行窗口、停止回调和加急配额回退 | [ReportJobService.kt:28](../app/src/main/java/dev/jev/wechatmood/report/ReportJobService.kt#L28)、[ReportJobService.kt:55](../app/src/main/java/dev/jev/wechatmood/report/ReportJobService.kt#L55)、[ReportJobService.kt:86](../app/src/main/java/dev/jev/wechatmood/report/ReportJobService.kt#L86) |
| 可恢复的快照格式、原子批次文件和受证据约束的综合请求 | [ReportWork.kt:19](../app/src/main/java/dev/jev/wechatmood/report/ReportWork.kt#L19)、[ReportWork.kt:66](../app/src/main/java/dev/jev/wechatmood/report/ReportWork.kt#L66)、[ReportAnalyzer.kt:75](../app/src/main/java/dev/jev/wechatmood/report/ReportAnalyzer.kt#L75) |
| 进度与结果渠道、直达查看页的不可变凭据、通知取消 | [ReportNotifications.kt:31](../app/src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt#L31)、[ReportNotifications.kt:61](../app/src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt#L61)、[ReportNotifications.kt:88](../app/src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt#L88)、[ReportBridge.kt:49](../app/src/main/java/dev/jev/wechatmood/report/ReportBridge.kt#L49) |
| 标题栏按现有配色绘制 6dp 红点，显示进度、取消、失败原因和继续生成 | [ReplyReportHeading.kt:57](../app/src/main/java/dev/jev/wechatmood/hook/ReplyReportHeading.kt#L57)、[ReplyReportHeading.kt:70](../app/src/main/java/dev/jev/wechatmood/hook/ReplyReportHeading.kt#L70)、[ReportPanel.kt:28](../app/src/main/java/dev/jev/wechatmood/report/ReportPanel.kt#L28)、[ReportPanel.kt:67](../app/src/main/java/dev/jev/wechatmood/report/ReportPanel.kt#L67) |
| 查看成功后按报告编号清红点，报告列表提供通知授权并处理删除 | [ReportViewActivity.kt:137](../app/src/main/java/dev/jev/wechatmood/ui/ReportViewActivity.kt#L137)、[ReportListActivity.kt:53](../app/src/main/java/dev/jev/wechatmood/ui/ReportListActivity.kt#L53)、[ReportListActivity.kt:127](../app/src/main/java/dev/jev/wechatmood/ui/ReportListActivity.kt#L127) |

## 新增离线用例

| 用例 | 覆盖行为 |
| --- | --- |
| `snapshotRoundTripKeepsExactIdsAndOmitsRawVoiceAndCredentials` | 超过 1 MiB 的快照往返、64 位消息 ID、未转写语音和已转写语音。 [ReportBackgroundTest.kt:59](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L59) |
| `cancellingInFlightResumesOnlyTheUnfinishedBatchAndSynthesis` | 在第二批 HTTP 请求进行时取消。从磁盘重开，核对只重发中断批次，再综合，有最终结果时再次运行零请求。 [ReportBackgroundTest.kt:77](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L77) |
| `failedSynthesisRejectsUncitedIdsAndRetriesWithoutReplayingBatches` | 综合引用了真实但未被批次引用的 ID 时失败，手动重试只发综合请求。 [ReportBackgroundTest.kt:110](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L110) |
| `savedShortReportCanBePublishedTwiceWithoutNetworkOrDuplicateHistory` | 九条消息离线生成，模拟丢失保存回执，最终只有一条历史。 [ReportBackgroundTest.kt:132](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L132) |
| `handoffKeepsTheFrozenChatAfterTheHostActivityPauses` | 宿主接线回归检查。普通暂停会使 UI 会话失效，已冻结的提交独立于该标识，账号、talker 隔离。 [ReportBackgroundTest.kt:146](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L146) |
| `staleCancelCannotAffectAResumedOrReplacedRun` | 续跑可以复用原草稿，旧通知无法取消新的运行代次。 [ReportBackgroundTest.kt:161](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L161) |
| `openingAnOlderReportOrAnotherContactPreservesTheLatestUnreadMarker` | 打开旧报告或另一个联系人时保留新报告红点。 [ReportBackgroundTest.kt:173](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L173) |
| `expeditedQuotaFallsBackOnceAndPreAndroid12UsesOnlyRegularJobs` | 加急成功、配额拒绝、两次调度均被拒以及 API 28 普通调度。 [ReportBackgroundTest.kt:184](../app/src/test/java/dev/jev/wechatmood/report/ReportBackgroundTest.kt#L184) |

## 验收结果

在指定检出目录执行了以下命令。

```bash
export JAVA_HOME=/workspace/jdk-17.0.13+11
export PATH="$JAVA_HOME/bin:$PATH"
/workspace/gradle-8.13/bin/gradle --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Pandroid.aapt2FromMavenOverride=/workspace/tools/aapt2 \
  :app:assembleDebug :app:testDebugUnitTest
```

- 两项任务均通过，最终构建耗时 1 分 35 秒。JUnit XML 汇总为 109 个测试类、728 个用例、0 失败、0 错误、0 跳过。其中本次新增 8 个，原有 13 个报告用例和口吻整理的 5 个 TidySavings 用例均通过。
- 已用 AAPT2 读取产物内的二进制 Manifest。报告 JobService 运行于言外默认进程并由系统绑定权限保护，取消接收器和报告查看页均为私有组件。新增权限为网络状态和通知权限，APK 未声明 FGS 权限。[Debug APK](../app/build/outputs/apk/debug/app-debug.apk)
- 本次验收覆盖离线模型响应、实际进行中的本地 HTTP 取消、断点恢复、打包和组件声明。真机锁屏后的调度时延、厂商省电策略与通知栏外观未做设备 UI 实测。版本文件和依赖清单无差异，未提交或推送。
