# 记忆优化批 3：SQLite 迁移方案与验证报告

## 实施前迁移方案（2026-12-11，先于代码改动记录）

### 现有数据

`MemoryStorage.FILE = conversation_memory_v1`，对应模块私有目录
`shared_prefs/conversation_memory_v1.xml`。每个 `book.<hash>` preference 是一份完整、单行的联系人 JSON；
hash 沿用 UID + 账号 + talker 的现有散列规则，不改变账号/联系人隔离。

联系人字段包括：`talker`、`account`、`name`、`alias`、`updated`，旧 `captureSince`、
`profileCaptureSince`、`styleCaptureSince`；`book` 是再次序列化的 JSON 字符串，包含
`facts`、`retired`、待确认冲突 `pending`，旧版本还可能把 `seen` / `seenRecent` 和处理水位放在 book 内。
每条 fact 包含 `topic`、`text`、`quote`、`speaker`、`id`、`time`、`manual`、`support`、
`supportIds`，以及可选 `proposal` / `question` 证据。

外层还包括 `processedUpTo`、`seenRecent`、`olderProcessedIds`、`processedCountLowerBound`、
`styleProcessed`、`ownStyle`、`ownSamples`；两轨分别有 `learning` / `styleLearning` 队列、
`profileTidyHistory*` / `styleTidyHistory*` 历史、缓冲、计划、进度、结果、断点和跳过数，
以及 `lastOrganized` / `styleLastOrganized`、`lastNotice` / `styleLastNotice`、`profileTidyPreview`。
保留未知字段，避免整理恢复协议因迁移丢失状态。

按字段长度估算，30 条含中文内容和引用的 fact 通常约 12–30 KiB/联系人，100 人约 1.2–3 MiB；
双轨积累队列、2048 条近期 ID 缓存、历史缓冲和待确认预览还会增大单行体积。
这不是读取机主个人数据得到的测量；验证阶段将用合成数据补充实际字节数。
总开关、阈值、通用口吻等非 `book.*` 设置继续保存在原 prefs。

### SQLite 结构

新文件为 `yanwai_memory.db`，使用已有平台 `SQLiteOpenHelper`，不新增依赖。

| 表 | 数据及约束 |
| --- | --- |
| `contact` | `talkerHash` 唯一（沿用完整 `book.<hash>` 键）、`name`、`captureSince`、`styleCaptureSince`、`profileCaptureSince`、`processedUpTo`、`lastBatchUpTo`、`lastBatchAt`，另存账号、talker、别名及列表排序/条数摘要 |
| `fact` | `contact`、`factKey` 联合主键；`topic`、`text`、`manual`、`time`、`messageId`、`support`；完整保留 quote、speaker、supportIds、proposal、question 和原顺序 |
| `style` | `contact` 主键、`ownStyle`、`updatedAt` |
| `retired` | `contact`、删除键联合主键，保留时间与顺序；含按主题和来源消息计算的删除标记 |
| `contact_state` | 每联系人的剩余协议状态与 book 模板；fact / retired 已拆出，`seenRecent`、归档 ID、双轨队列、待确认冲突、预览、未知字段完整保留 |
| `contact_index` | 每联系人/轨道一行标量摘要：待整理数、有无补充、最近整理时间、状态、提示、预览 ID、口吻字数和短预览；不存完整 fact/队列 |
| `memory_meta` | 持久迁移完成时间及备份清理状态 |

索引：唯一 `contact(talkerHash)`，`fact(contact,time)`，`fact(contact,topic)`，
以及联系人列表排序索引；子表使用联系人外键。
所有联系人数据的读取、写入、索引维护和迁移均在事务内完成。
fact 写入比较现有行，只更新变化条目，不为单条修改重写整个联系人的 fact 集合。

### 迁移时机、保留和幂等

1. `MemoryStorage.migrateIfNeeded(ctx)` 在首次存储访问调用，同一模块进程使用现有存储锁。
2. 数据库未有完成标记时读取全部旧 `book.*` 数据，逐联系人解析并导入；不删 prefs，不丢弃损坏联系人后假装成功。
3. 全部联系人及摘要索引成功写入后，在同一个事务最后记录迁移时间。任一失败导致整批回滚。
4. 已有完成标记时不重导保留的备份；唯一键和事务完成标记保证连续调用或进程中断后重试不产生重复行。
5. 从成功导入起至少保留旧数据 7×24 小时。到期后的下一次访问确认 SQLite 可用，再只清理旧 `book.*`；不清空 prefs 文件、不删除设置。
6. 回退期间产生的旧存储写入与待同步键原子提交；下一次成功打开时仅同步这些键，防止回退后的编辑被旧迁移标记忽略，并重新开始保留期。

### 失败回退及 API 兼容

数据库打开或迁移失败，关闭该数据库连接并记录 `MEMORY_SQLITE_FALLBACK`（只记异常类型，不记聊天内容），
本进程固定使用原 SharedPreferences 读写；旧数据不清理，后续正常启动可重试。
数据库已经选为本进程后端后，普通操作失败会如实报错，不静默改读过期备份。

`MemoryStorage` 现有方法参数、返回类型、联系人键、锁和 Provider Bundle 协议保持不变；
`contacts()` 保留完整联系人语义。为列表新增摘要查询，`VoiceProfileUi` 使用摘要，查看时再加载单个联系人。
恢复任务枚举通过存储层读取当前后端的键，避免误把保留的旧 prefs 当作当前数据。

## 实施与验证结果

### 实现与数据一致性

已按上述方案实现 `MemoryDatabase.kt`（平台 helper、WAL、外键与建表）、
`SqliteMemoryStore.kt`（事务、拆分行、摘要查询）和 `MemoryBackend.kt`（迁移、回退和备份保留）。
SQLite 使用兼容 Android 9 / SQLite 3.22 的语法，联系人更新用 `INSERT OR IGNORE` + `UPDATE`，
避免对父表使用 REPLACE 导致子表被外键级联删除。

迁移逐一验证联系人及全部 fact；中途失败会回滚该次导入的全部联系人，不写完成标记。
迁移不会执行压缩、过期清理或重放模型结果，原有 30 条 fact 不会因当前自动档案上限而被裁剪。
每条 fact 的完整原 JSON 保存在该 fact 的 `payload` 中，未知字段和证据结构随行保留；
协议状态中的未知字段、内层旧版处理状态和数组顺序亦保留。
删除键、删除来源键及其时间写入 `retired`；`seenRecent` 顺序、归档 ID、处理水位和 lower-bound 状态保留，
包括旧 book 内 `seen` 的读取兼容。

列表只执行一次 `contact` JOIN `contact_index` 的标量字段查询。
不会查询 `fact.payload`、`contact_state`、完整 `style`，也不会解析 book、队列或预览；
条数、整理时间、状态、预览 ID 和 48 字口吻短预览在联系人写事务内同步维护。
查看、纠正和整理操作仍按需读取单个联系人。`ContactLearning` 的恢复枚举已改为通过当前存储层取键。

待确认预览的并发保护仍有效：比较前规范化内嵌 book JSON，
防止拆表重建 JSON 造成的空白差异使迁移前已有的预览无法确认；实质内容冲突仍由原有测试覆盖。

7 天保留的是迁移时的旧数据快照，SQLite 模式不会持续双写旧 prefs。
迁移/首次选择后端失败时使用旧存储；已选定 SQLite 的进程中，普通 SQL 操作失败会向调用方报错，
不会静默读取旧快照。备份到期清理失败会记录日志、继续使用 SQLite，并在后续访问中重试。

### API 兼容性确认

`MemoryStorage` 原有方法的参数和返回类型全部保留，包括 `prefs`、`enabled`、`enable`、
`row`、`save`、`contacts`、`Contact`、`correct`、`clear`、`styleRead`、`dispatch`、`dispatchEdit` 和
`dispatchClear`；原 `contacts()` 仍返回完整 `MemoryBook`，不以空档案冒充摘要。
新增 `migrateIfNeeded(ctx)`、内部键枚举与摘要接口。
`VoiceProfileUi` 显式改用摘要类型，现有行内容和查看/整理/清空入口保留。
原 `SettingsTidyHistory.sizes(Contact, …)` 重载亦保留。

`SettingsProvider` 无需改动。`memory_read`、`memory_edit_get`、`memory_style_save`、
`memory_facts_save`、`memory_flush`、`memory_tidy_progress`、`memory_clear`、
`memory_threshold_get/put` 及关联的 style/capture/collect 通道 Bundle 协议未变。
全量现有调用方编译通过。

### 最终索引清单

| 索引 | 字段与用途 |
| --- | --- |
| `sqlite_autoindex_contact_1` | 唯一 `contact(talkerHash)`，联系人和账号隔离键查找 |
| `fact_contact_time` | `fact(contact,time)`，按联系人和时间定位 |
| `fact_contact_topic` | `fact(contact,topic)`，按联系人和主题定位 |
| `contact_list_order` | `contact(visible,sortAt DESC,talkerHash)`，列表筛选、排序 |
| `sqlite_autoindex_fact_1` | 唯一 `fact(contact,factKey)`，更新单个档案 |
| `sqlite_autoindex_contact_index_1` | 唯一 `contact_index(contact,track)`，列表摘要连接 |

`style`、`retired`、`contact_state` 和 `memory_meta` 另有对应主键索引。
测试用真实 SQLite 的 `PRAGMA index_list/index_info` 核对唯一联系人索引，
并用 `EXPLAIN QUERY PLAN` 验证列表命中 `contact_list_order`，不生成临时排序 B-tree。

### 新增离线测试

`app/src/test/java/dev/jev/wechatmood/memory/MemoryDatabaseTest.kt` 中新增 13 项。
直接测试生产迁移/存储逻辑及真实 `PreferenceMemoryStore`，通过 JDK 代理构造 SharedPreferences，
SQL 使用项目原有 sqlite-jdbc 在真实磁盘数据库上执行，无新增测试依赖。

| 用例名 | 验证内容 |
| --- | --- |
| `migratesLegacyPreferencesAndPreservesRetiredAndSeenRecent` | 旧 prefs → 表数据及重建内容一致，retired、2200 个处理 ID、证据/支持数/未知字段保留，删除来源改名重放不复活 |
| `repeatedMigrationAndReopenNeverImportBackupTwice` | 连续迁移和关闭重开都不重复导入，不覆盖 SQLite 内的新编辑 |
| `sqliteOpenFailureFallsBackToUsablePreferencesAndLogsOnce` | 模拟打开失败，旧存储仍可读、纠正、写入、查询列表，并只记录一次回退日志 |
| `importFailureRollsBackEveryContactAndRetriesWithoutDuplicates` | 第二联系人插入失败导致整批回滚，旧 prefs 不变，下次可重新导入 |
| `backupIsRetainedForSevenDaysAndOnlyBookPreferencesAreCleaned` | 第 7 天前保留，第 7 天起后续访问只清旧 book 数据，设置和 SQLite 内容不丢 |
| `fallbackEditsAfterMigrationAreReconciledBeforeSelectingSqlite` | 回退期间修改和新增的联系人随后重新同步，避免脏键被完成标记跳过 |
| `failedBackupCleanupKeepsLiveDataAndCanRetry` | 模拟 prefs 清理失败，SQLite 可继续读取，稍后可重试 |
| `malformedContactAbortsMigrationAndKeepsEveryLegacyPreference` | 损坏联系人不被悄悄跳过，不残留成功标记或部分导入 |
| `listQueriesOnlyScalarIndexFieldsAndDoesNotReadPreferencesAgain` | 一次事务、一次标量查询，列表不读大字段或再次扫描 prefs |
| `pendingPreviewRemainsConfirmableAfterJsonIsReconstructed` | 迁移前旧格式预览可查询并确认，不受 JSON 空白影响 |
| `legacyBookLocalProcessedStateAndIndependentTracksSurviveMigration` | 内层旧版 seen、双轨开关、只清一条轨道的语义保留 |
| `oneFactEditWritesOneFactAndFailureRollsBackFactAndIndex` | 30 条中修改 1 条只写 1 个 fact；摘要更新失败时档案和索引一起回滚 |
| `hundredContactsThirtyFactsHaveIndexedListAndBoundedWriteWork` | 100×30 数据、索引/查询计划、列表和写入性能记录 |

### 性能依据

合成数据为 100 联系人 × 30 fact，每条含中文正文、引用、proposal/question、supportIds。
旧 JSON 合计 2,318,584 字节，每联系人 23,184–23,188 字节（约 22.6 KiB），符合实施前体积估算。
测试在本机 Debian chroot 的 JDK 17 / SQLite JDBC 磁盘库中运行，开启 WAL；没有安装 APK 或操作设备 UI。

最终验收运行测得（10 次列表预热后记录 30 次列表、30 次单条编辑；写入无额外预热）：

| 操作 | P50 | P95 | 最慢 |
| --- | ---: | ---: | ---: |
| 列表摘要查询 + 构建 100 个摘要 | 0.799 ms | 0.938 ms | 1.067 ms |
| 单条档案写入（含序列化和事务提交） | 2.042 ms | 7.855 ms | 7.949 ms |
| 单条档案完整读取、修改、写入 | 3.706 ms | 9.483 ms | 9.686 ms |

首次迁移 100 人 / 3000 条 fact：262.703 ms；迁移后第一次列表查询：1.260 ms。
这次测得的列表存储开销 <100ms、单条写入 <10ms；首次迁移单独计时。
列表计时含查询和摘要对象构建，单次写入计时含 book 序列化、兼容字段规范化、差异比较和完整提交；
总耗时还包括兼容 API 读取、JSON 解码和编辑。
一次 fact 修改只重写该 fact 行和对应联系人状态/摘要，不重写全部 3000 个 fact，也不改写 prefs XML。

首轮测得完整读改写最慢 10.422 ms，随后移除了重复的 JSON 编解码；第二轮完整读改写最慢 13.219 ms，
最终运行如上。因此这里报告实测分布，不承诺每一次调度条件下都能硬性满足 <10ms。
最终原始记录：

```text
MEMORY_BENCH contacts=100 facts=3000 legacy_bytes=2318584 contact_bytes=23184..23188 import_ms=262.702864 first_list_ms=1.260417 list_p50_ms=0.799375 list_p95_ms=0.93776 list_max_ms=1.066979 save_p50_ms=2.042031 save_p95_ms=7.854948 save_max_ms=7.949375 write_p50_ms=3.705782 write_p95_ms=9.483281 write_max_ms=9.686459
```

整页 Android View 创建、ART/平台 SQLite 路径、冷启动及首次迁移不等同于上述 JVM 存储层计时。
本批没有进行设备 UI 验证，因此不把 JVM 查询时间声称为整页打开时间；
列表 <100ms 的代码依据是单次索引查询、无全量 JSON 解码，真实整页时延需由设备 UI 验证。
共享设备的调度和磁盘会产生尾部波动，性能测试记录结果而不设置脆弱的墙钟断言。

### 构建验收

使用机主指定的 JDK、Gradle、aapt2 和参数，并添加 `--offline`：

```bash
export JAVA_HOME=/workspace/jdk-17.0.13+11
export PATH="$JAVA_HOME/bin:$PATH"
/workspace/gradle-8.13/bin/gradle --offline --no-daemon --max-workers=2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Pandroid.aapt2FromMavenOverride=/workspace/tools/aapt2 \
  :app:assembleDebug :app:testDebugUnitTest
```

最终命令成功（`BUILD SUCCESSFUL in 1m 40s`）：`assembleDebug` 与 `testDebugUnitTest` 均通过，
127 个测试类、885 项测试，0 失败、0 错误、0 跳过。此前两轮完整构建和单测亦通过。
APK：`app/build/outputs/apk/debug/app-debug.apk`。
JUnit XML：`app/build/test-results/testDebugUnitTest/`。
`git diff --check` 通过；构建结束后确认未留下本任务的 Gradle、Kotlin、aapt2 或项目服务进程。

未改 `version.properties`、依赖或模型配置，未 commit/push，未操作 Eta 的停止/退出/重启，未运行 monkey。
