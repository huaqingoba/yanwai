# 聊天历史取数评估与本轮验收

结论：采用方案 A。微信本机数据库能够提供超出当前页面的完整会话历史，因此报告与整理直接查库，不新增消息缓存。当前检出在本轮开始前已经包含数据库报告与整理的实现；本轮完整复核这些链路，补齐普通历史读取的权限提示，并新增四个回归用例。未覆盖、改写工作区原有的 `docs/CHAT_HISTORY.md` 与 `docs/REPORT_BACKGROUND.md` 改动。

**第一步评估**

已完整阅读要求的五份文件。指定的 `hook/VisibleChatCapture.kt` 在当前项目中实际位于 `memory/VisibleChatCapture.kt`。

| 核实项 | 当前代码实际能力与条件 |
| --- | --- |
| 能否读取微信消息库 | 可以查询微信主进程已经打开、解锁的 `EnMicroMsg.db` 中的 `message` 表。观察 WCDB 的 `rawQuery` / `rawQueryWithFactory`，最多保留四个最近使用的弱引用句柄。当前没有独立打开 `message.db` 或扫描、解密磁盘数据库的实现。[ReplyDatabaseHistory.kt:39](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L39) |
| 能读多少 | 可以按 `talker` 统计并读取本机库内该会话的全部记录，不受本屏消息数或之前是否滑到该处限制。报告的「全部聊天记录」没有 5,000 / 10,000 条业务上限。最近范围为 100 / 300 / 1,000 条，自定义为 1–5,000 条。整理历史按页读取，全量整理能够超过单次自定义 10,000 条上限。[ReportHistory.kt:16](../app/src/main/java/dev/jev/wechatmood/report/ReportHistory.kt#L16) · [TidyHistoryReader.kt:18](../app/src/main/java/dev/jev/wechatmood/memory/TidyHistoryReader.kt#L18) |
| 权限、路径与加密 | 前提是模块已加载到微信主进程，微信已打开账号库，模块已观察到句柄，并能用聊天中的真实消息唯一核对账号。查询复用微信已有的解锁状态与读权限，无需额外执行 `su`、提供路径或提取密钥。路径只用于识别主库及生成账号标识。模块不自行解锁离线加密库；真正遇到权限拒绝时显示「需要 root 才能读取完整历史」。句柄尚未就绪、账号未匹配等问题使用各自的错误信息，不一概归因于 root。[ReplyDatabaseHistory.kt:74](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L74) · [ReplyHistoryReader.kt:7](../app/src/main/java/dev/jev/wechatmood/reply/ReplyHistoryReader.kt#L7) |
| `replyAccount` 范围 | 仅在候选账号库按 `talker + msgId` 各查一行，对比类型、发送方向、时间和正文摘要；多个句柄属于同一个匹配账号可以接受，不同账号同时匹配时拒绝。它负责识别账号，不负责缓存或返回 N 条历史。[ReplyDatabaseHistory.kt:98](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L98) · [ReplyIdentity.kt:50](../app/src/main/java/dev/jev/wechatmood/reply/ReplyIdentity.kt#L50) |
| `recall` 范围 | 按账号和 talker 恢复最后一次成功的回复建议，可额外匹配焦点消息 ID；最多保留 12 个账号与会话组合，只在进程内存在。这不是「缓存 12 条消息」，也不是聊天历史库。普通回复另走数据库读取最近 1–100 条文字或语音，受 48,000 字符预算限制，不限制报告全量读取。[ReplyHistory.kt:12](../app/src/main/java/dev/jev/wechatmood/reply/ReplyHistory.kt#L12) · [ReplyContext.kt:39](../app/src/main/java/dev/jev/wechatmood/reply/ReplyContext.kt#L39) |
| 可见页采集和本地记忆 | `VisibleChatCapture` 受口吻与档案总开关和轨道规则控制，只采符合条件的纯文本，15 秒节流；已知 ID 是采集回执去重。`MemoryStorage` 保存队列、整理结果、回执和进度，关闭学习可能清除队列及任务。二者不能视作永久、完整的原始聊天消息缓存。[VisibleChatCapture.kt:76](../app/src/main/java/dev/jev/wechatmood/memory/VisibleChatCapture.kt#L76) · [MemoryStorage.kt:15](../app/src/main/java/dev/jev/wechatmood/memory/MemoryStorage.kt#L15) |

这里的「完整」指微信本机库中仍然存在的记录；不能恢复微信已经删除或尚未下载到本机的历史。报告范围统计包含各种消息类型，实际分析内容为可解析的文字、引用回复和语音已有转写，界面范围条数与可分析条数允许不同。语音没有转写时保留未知状态，不触发新的转写任务。

**方案 A 的取数优先级与实现位置**

| 链路 | 实现与优先级 |
| --- | --- |
| 报告范围统计 | 当前聊天的一条绑定消息仅用于账号核对：[MessageSniffer.kt:370](../app/src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt#L370) → [ReplyDatabaseHistory.kt:114](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L114) → `COUNT(*), MAX(msgId)`：[TidyHistoryReader.kt:11](../app/src/main/java/dev/jev/wechatmood/memory/TidyHistoryReader.kt#L11)。弹窗拿到真实总数后更新选项：[ReportRangeDialog.kt:112](../app/src/main/java/dev/jev/wechatmood/report/ReportRangeDialog.kt#L112) → [ReportResult.kt:18](../app/src/main/java/dev/jev/wechatmood/report/ReportResult.kt#L18)。例如「最近 300 条（聊天记录共 12037 条）」，不使用页面条数。 |
| 报告生成 | 弹窗与抽屉生成入口共用 [ReportSubmission.kt:40](../app/src/main/java/dev/jev/wechatmood/report/ReportSubmission.kt#L40) → [ReportHistory.kt:16](../app/src/main/java/dev/jev/wechatmood/report/ReportHistory.kt#L16)。只使用已核对账号的数据库；不可读时明确报错，不把当前页包装成全部历史。按 `createTime DESC, msgId DESC` 选择最近 N 条，全部则读取统计上界内的全部行，再按时间正序交付。统计时固定 `MAX(msgId)`，排除之后更大 ID 的消息；读取行数与选择数量不符时拒绝该结果。 |
| 聊天面板整理 | [ReplyHostUi.kt:361](../app/src/main/java/dev/jev/wechatmood/hook/ReplyHostUi.kt#L361) → [ReplyDatabaseHistory.kt:203](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L203)。先核对账号，优先读取数据库；查询失败后才提供同一已核对页面的候选记录：[ReplyDatabaseHistory.kt:221](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L221)。实际选择是**数据库 > 队列 > 当前页**：[ContactLearning.kt:470](../app/src/main/java/dev/jev/wechatmood/memory/ContactLearning.kt#L470) → [ManualTidy.kt:102](../app/src/main/java/dev/jev/wechatmood/memory/ManualTidy.kt#L102)。数据库可用时优先其记录，不足由队列补；不可用时队列优先，当前页补足。无法核对账号时不跨账号拼接页面内容。 |
| 整理估算与设置页 | 估算使用与提交一致的来源顺序：[TidyEstimate.kt:22](../app/src/main/java/dev/jev/wechatmood/memory/TidyEstimate.kt#L22)。设置页通过联系人键向微信请求分页历史：[SettingsTidyHistory.kt:44](../app/src/main/java/dev/jev/wechatmood/memory/SettingsTidyHistory.kt#L44)。全量任务逐批读取，队列可以补足冻结窗口：[ContactLearning.kt:582](../app/src/main/java/dev/jev/wechatmood/memory/ContactLearning.kt#L582) → [FullTidy.kt:47](../app/src/main/java/dev/jev/wechatmood/memory/FullTidy.kt#L47)。设置页没有当前聊天页面可供回退。「全部待整理」仍专门处理队列。 |
| 只读与转写 | 所有宿主数据库操作通过 `rawQuery` 执行 SELECT，仅关闭查询游标，不关闭微信句柄，不写库、不提取密钥。已有语音文字只查相同账号库内的 `VoiceTransText`：[ReplyDatabaseHistory.kt:183](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L183)。 |

未采用方案 B，因此没有新增 5,000 条消息缓存或淘汰策略。整理合并在已隔离的 UID / 账号 / talker 范围内按消息 ID 去重，重叠的数据库原文保留队列所需的采集证据与回执；这与建立一份原始消息缓存不同。

本轮新增的产品代码位于 [ReplyHistoryReader.kt:44](../app/src/main/java/dev/jev/wechatmood/reply/ReplyHistoryReader.kt#L44)：普通回复历史查询此前会吞掉权限失败的具体原因，现在在保留页面回退的同时返回明确的权限提示；若后续候选句柄可读，成功结果不带先前句柄的权限错误。没有修改聊天界面的布局、样式或渲染代码。

**新增回归用例**

| 用例名 | 验证内容 |
| --- | --- |
| `readOnlyDatabaseReopenKeepsUnseenHistoryAcrossReportSessions` | 将测试会话的 12,037 条消息和另一会话数据存入磁盘 SQLite；连续两次以只读方式重开连接，不提供页面或消息缓存，均能取最近 300 条与全部历史。检查数据库文件字节不变。[ReportHistoryTest.kt:109](../app/src/test/java/dev/jev/wechatmood/report/ReportHistoryTest.kt#L109) |
| `recentDatabaseWindowUsesTimeBeforeSparseMessageIds` | 消息 ID 稀疏且与时间顺序不同，最近范围仍先按时间选择，同一时间用 ID 排序，不混入其他 talker。[ReportHistoryTest.kt:134](../app/src/test/java/dev/jev/wechatmood/report/ReportHistoryTest.kt#L134) |
| `deniedHistoryKeepsThePageAndExplainsTheFullHistoryPermission` | 锚点查询和历史查询分别被直接、反射包装和文件权限错误拒绝时，保留页面消息并提示「需要 root 才能读取完整历史」。[ReplyHistoryReaderTest.kt:129](../app/src/test/java/dev/jev/wechatmood/reply/ReplyHistoryReaderTest.kt#L129) |
| `deniedStaleHandleDoesNotHideReadableCurrentHistory` | 一个候选句柄权限失败，另一个能核对当前聊天并读取 100 条历史时，采用成功结果。[ReplyHistoryReaderTest.kt:144](../app/src/test/java/dev/jev/wechatmood/reply/ReplyHistoryReaderTest.kt#L144) |

同时复跑当前检出已有的 `twelveVisibleRowsResolveOnlyTheirAccountAndReadThreeHundredOrAll`、`databaseThenQueueThenPageUseTheSameIdsForPreviewAndSubmission` 和 `fullHistoryPagesPast10000AndLoadsOnlyTheResumedIdRange` 等用例，覆盖页面只有 12 条时读取 6,100 条历史、整理来源优先级及超过 10,000 条的分页整理。

**验证范围与产物**

只读检查设备包信息：已安装言外为 2.10.5（99），当前源码为 2.10.7（101）。宿主日志已有 `REPLY_HISTORY_HOOKS count=6` 及多次 `handles=1 source=LOCAL_HISTORY count=100`，证明这台设备的 WCDB 历史通路确实工作过；这不是本轮新版 APK 的设备 UI 验收。源码与设备安装包的差异可以解释旧弹窗文案仍然存在。

最终构建与全量离线单测使用以下命令验证。

```bash
export JAVA_HOME=/workspace/jdk-17.0.13+11
export PATH="$JAVA_HOME/bin:$PATH"
/workspace/gradle-8.13/bin/gradle --offline --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Pandroid.aapt2FromMavenOverride=/workspace/tools/aapt2 \
  :app:assembleDebug :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL in 1m 24s`，`assembleDebug` 与 `testDebugUnitTest` 均通过。JUnit XML 汇总为 **112 个测试类、761 个用例，0 失败、0 错误、0 跳过**，上表四个新增用例和所列三个既有回归用例均已确认执行成功。[测试结果](../app/build/reports/tests/testDebugUnitTest/index.html)

Debug APK 位于 [app-debug.apk](../app/build/outputs/apk/debug/app-debug.apk)，版本仍为 2.10.7（101），SHA-256 为 `a3d67dfce86480df323ab22531ea7d79b3fe436034729e69f1b29bcbcf6b98f1`。`git diff --check` 通过，版本文件和依赖清单没有差异；构建结束后未发现 Gradle / Kotlin 编译进程或项目服务器残留。

本轮未安装 APK、未执行设备 UI 测试，未停止或重启 Eta，未运行 monkey；未改聊天视觉，未提交、推送。磁盘回归使用测试专用 SQLite 文件；真机只读取包信息和相关诊断日志，没有打开、写入或尝试离线解密实际微信数据库。
