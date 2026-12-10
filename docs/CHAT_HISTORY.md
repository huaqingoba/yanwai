# 聊天历史取数与验收

## 改动前的评估

| 项目 | 核实结果 |
| --- | --- |
| 数据库与范围 | 模块在微信主进程观察 WCDB 的查询，保留最近使用的最多 4 个 `EnMicroMsg.db` 句柄。可按 `talker` 对本机 `message` 表的所有消息计数、查询。原有整理已经用 `COUNT(*)` 与 `MAX(msgId)` 取得会话总数和分页上界。 |
| 解锁与权限 | 需要模块加载到微信主进程、微信已解锁并打开账号库、模块已观察到句柄。数据库路径只用于识别主库和计算账号标识。模块复用微信的读权限，常规查询无需另行申请 root、提供文件路径或密钥。代码没有独立打开 `message.db` 或离线解密数据库的路径。权限被拒时提示「需要 root 才能读取完整历史」。直接从文件读取加密库还需要有效的解锁条件。 |
| `replyAccount` | 每个候选句柄只按 `talker + msgId` 查一行，再比对类型、方向、时间和正文摘要。仅一个账号匹配时返回账号标识。 |
| `recall` 与普通回复 | `recall` 在进程内按账号、会话和可选焦点消息恢复上一次成功回复，最多保留 12 个账号与会话组合。普通回复另按配置读最近 1–100 条文字或语音，上限 48,000 字符。 |
| 原报告与可见页采集 | 报告枚举聊天适配器已加载的消息。用户看到的 12 条来自该次页面。可见页采集受口吻与档案开关和轨道规则控制，只将符合条件的文字加入整理队列。模块的记忆存储还保存整理结果、进度和回执。 |

源码依据见 [ReplyDatabaseHistory.kt:42](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L42)、[ReplyIdentity.kt:50](../app/src/main/java/dev/jev/wechatmood/reply/ReplyIdentity.kt#L50)、[ReplyHistory.kt:12](../app/src/main/java/dev/jev/wechatmood/reply/ReplyHistory.kt#L12)、[ReplyHistoryReader.kt:30](../app/src/main/java/dev/jev/wechatmood/reply/ReplyHistoryReader.kt#L30)、[VisibleChatCapture.kt:76](../app/src/main/java/dev/jev/wechatmood/memory/VisibleChatCapture.kt#L76)、[MemoryStorage.kt:15](../app/src/main/java/dev/jev/wechatmood/memory/MemoryStorage.kt#L15)。

## 方案 A 与取数链路

微信的本地库已涵盖从未滑到的历史。报告与整理直接使用这个来源，无需建立第二份聊天消息缓存。所有宿主数据库操作都是只读查询，读取结束时释放查询游标。

1. **报告范围**。在聊天界面取一条消息核对账号，在后台对该账号、该会话执行 `COUNT(*), MAX(msgId)`。即使选「最近 300 条」，选项也显示该会话全部消息的真实总数。[MessageSniffer.kt:370](../app/src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt#L370) · [ReplyDatabaseHistory.kt:107](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L107) · [ReportRangeDialog.kt:112](../app/src/main/java/dev/jev/wechatmood/report/ReportRangeDialog.kt#L112)
2. **报告生成**。弹窗和抽屉的一键生成共用同一查询。按时间和消息 ID 选最近 N 条，「全部聊天记录」覆盖统计上界内的所有行。随后按时间正序提交范围内的文字、引用回复和语音。图片等计入范围，报告另记实际分析条数。已有语音转写仅从相同账号库读取，无转写时保留未知标记。[ReportSubmission.kt:40](../app/src/main/java/dev/jev/wechatmood/report/ReportSubmission.kt#L40) · [ReportHistory.kt:16](../app/src/main/java/dev/jev/wechatmood/report/ReportHistory.kt#L16) · [ReplyDatabaseHistory.kt:183](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L183)
3. **手动整理**。数据库优先，其次为该账号会话的待整理队列，数据库不可读时由已核对的当前页补足队列。重叠消息按 ID 只选一次，队列回执保留。估算和正式取数使用同一来源顺序。设置页按联系人键向微信取数，该入口没有聊天页面。「全部待整理」仍明确选择队列。[TidyHistoryReader.kt:18](../app/src/main/java/dev/jev/wechatmood/memory/TidyHistoryReader.kt#L18) · [ReplyDatabaseHistory.kt:237](../app/src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt#L237) · [TidyEstimate.kt:27](../app/src/main/java/dev/jev/wechatmood/memory/TidyEstimate.kt#L27) · [ManualTidy.kt:102](../app/src/main/java/dev/jev/wechatmood/memory/ManualTidy.kt#L102) · [ContactLearning.kt:601](../app/src/main/java/dev/jev/wechatmood/memory/ContactLearning.kt#L601)

## 离线验收

SQLite 回归场景使用 12 条页面消息核对账号、6100 条本会话历史以及另一会话的数据。验证最近 300 条、自定义 5000 条、全部 6100 条的消息 ID 和顺序，并在选择范围后插入时间回溯的新消息，检查该消息留在本次范围以外。

| 新增测试 | 覆盖行为 |
| --- | --- |
| `twelveVisibleRowsResolveOnlyTheirAccountAndReadThreeHundredOrAll` | 跨屏历史、同名会话的账号隔离、范围上界 |
| `rawWindowCountsMediaAndKeepsQuotesAndExistingVoiceText` | 原始范围与可分析条数、引用、语音和截断的快照 |
| `emptyHistoryPermissionFailureAndChangedSnapshotStayDistinct` | 成功的空结果、权限错误、读取期间记录减少和协程取消 |
| `legacyAllPageDraftRetainsItsOriginalScopeOnResume` | 恢复旧版全屏草稿时保留原有范围名称 |
| `databaseThenQueueThenPageUseTheSameIdsForPreviewAndSubmission` | 整理来源顺序、去重、用量估算及队列回执 |
| `databaseWindowsFitWhenQueuedCopiesCarryObservedPredecessors` | 队列附带相邻消息信息时，数据库原文仍能完整放入预估批次 |

另更新整理菜单用例 `recentRangesTryHistoryAndTheExplicitQueueActionWorksWhileItLoads`，覆盖历史计数加载期间的队列入口和数据库不可读时的回退。
