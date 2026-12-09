# 相对官方 2.6.9 的全部改动清单

整理时间：2026-12-09 22:50 (+08:00)
对照基线：官方 `YIRC99/yanwai` tag `2.6.9` ＝ commit `ddb420e`
对照终点：本地 `feat/emotion-cache` ＝ commit `807d880`（2.7.6 / versionCode 70）

> 官方 tag 序列为 `1.0.0 … 2.6.3 / 2.6.6 / 2.6.7 / 2.6.8 / 2.6.9 → 2.28.3 → 2.32.1 → 2.32.2 → 2.33.0`，**不存在 2.7.x**。
> 本仓库的 2.7.0~2.7.6 是本地续编的版本号，改动全部叠加在官方 2.6.9 之上，共 **6 个提交**。

## 一、版本演进

| 版本 / code | 提交 | 主题 | 规模 |
|---|---|---|---|
| 2.7.0 / 64 | `4a6e392` | 情绪概率环、思考强度、内容键控缓存 | 49 文件 +1526/−278 |
| 2.7.1 / 65 | `71b47c8` | 分析卡平滑更新与入场动画 | 13 文件 +568/−26 |
| 2.7.2 / 66 | — | 无独立提交，仅 `docs/OPAQUE_CARD_2.7.2.md` 未跟踪 | — |
| 2.7.3 / 67 | `d7e35ba` | 静态毛玻璃卡、快照定格、深色渐变 | 11 文件 +496/−68 |
| 2.7.4 / 68 | `5c59cf1` | 卡片不透明度可调（85–100%，默认 96%） | 18 文件 +286/−30 |
| 2.7.5 / 69 | `edbd591` | 浅色卡片、配色三选一、设置即时生效 | 19 文件 +300/−55 |
| 2.7.6 / 70 | `807d880` | 背景一致性、center-crop、移除不透明底衬 | 10 文件 +212/−34 |

合计：**76 个文件，+3267 / −370，无删除文件**。

## 二、功能改动

### 1. 情绪概率归一化（全新）

- 新增 `core/EmotionDistribution.kt`（140 行）：唯一归一化边界，统一输出十个规范标签的 `List<EmotionScore>`，整数百分比严格合计 100。
- 输入兼容：已有概率、0~1 小数、0~100 数字、百分比字符串、单一定性标签、中英文标签、Markdown 代码块、前后杂文、Chat Completions 包装。
- 兜底：无法解析时输出「不明确 100%」；单标签旧结果使用「主标签 70%，其余均分 30%」先验。
- `core/MoodStore.kt`、`core/EmotionIndicator.kt`：`Mood` 在构造与 `copy` 时集中生成规范分布，UI 只消费 `Mood.distribution`；颜色固定（平静绿、生气红、失落/委屈紫灰、缓和青、疲惫黄、不明确灰）。
- `analysis/LlmEmotionProtocol.kt`、`analysis/JevProtocol.kt`、`analysis/SignalAnalyzer.kt`：提示词要求返回与解析器一致的 `probabilities` JSON；脏响应保留兜底分布并标记可重试；JEV 完整概率保留原精度用于决策，显示前统一归一化。

### 2. 情绪概率圆环与浮层结构（上游已有 `EmotionRingSpan`，本地重写）

- `hook/EmotionRingSpan.kt`：统一用原生 `TextView` 的 `ReplacementSpan` + `Canvas.drawArc` 绘制整数百分比圆环，标签可在可用宽度内换行，不引入依赖。
- `hook/AnalysisCardText.kt`：所有线路统一走 span 渲染。
- `hook/AnalysisCardContent.kt`：浮层固定为五段结构——情绪概率环、`智能分析`、`意图解析`、`可能在意`、`情绪倾向`；缓存详情中的 `yanwai + 版本号`、`仅供参考`、旧式 `情绪：……（LLM 定性，非概率）` 不再进入浮层。
- `hook/BubbleDecorator.kt`：加载/未配置/超时/失败时也构造可显示兜底结果，始终保留「不明确 100%」概率环。
- 百分比变化而标签与正文不变时复用 `EmotionRingSpan`，只更新数据并 `invalidate()`，不 `setText`、不重新测量；百分比同步到无障碍描述。

### 3. 思考强度五档（全新）

- 新增 `reply/ThinkingEffort.kt`（17 行）：`OFF / MINIMAL / LOW / MEDIUM / HIGH`，默认 `MINIMAL`，持久化在 `wechatmood_config` 的 `reply_thinking_effort`（枚举名）；缺失或非法值回落 MINIMAL。
- 设置页「意图分析」新增「思考强度」下拉，说明为「越低越快越省钱，情绪概率分布通常不需要深度思考」。
- 档位统一作用于：独立 LLM 分析、复用回复模型的分析、回复建议、话题推荐；保存分析设置或保存并检测模型会落盘并同步到微信进程，下一次请求生效；切换模型配置保留档位。
- 多后端参数映射：
  - OpenAI 官方/兼容网关（gpt-5、gpt-6、o 数字系列）：`reasoning_effort = none / minimal / low / medium / high`
  - DashScope/百炼：`enable_thinking` + `thinking_budget = 1 / 1024 / 4096 / 16384`
  - Anthropic：`thinking = {"type":"disabled"}` 或 `budget_tokens = 1024 / 4096 / 16384`
  - Gemini：`generationConfig.thinkingConfig.thinkingBudget = 0 / 1024 / 4096 / 16384`
  - 火山方舟、DeepSeek、Moonshot/Kimi、BigModel/GLM、Z.ai、Xiaomi MiMo：关闭下发 `thinking={"type":"disabled"}`，LOW 及以上不下发、交服务默认
  - 其它自定义网关/中转：`reasoning_effort` + `thinking.disabled` 组合
- 降级重试：端点拒绝思考参数时移除 `reasoning_effort`/`thinking` 后重试一次，并把「该端点不支持」按完整规范化 URL 进程内缓存，后续请求不再下发。
- 档位进入 `SettingsSession` 的分析指纹，换档会撤销旧分析缓存与在途结果；`Diagnostics` 展示实际下发参数。

### 4. 内容键控分析缓存

- `core/AnalysisResultCache.kt`（55 行）：按内容键命中，同内容不同消息复用结果。
- `core/SqliteAnalysisCache.kt`：缓存格式升级为情绪分布版，保留 v2 键的读取与提升，避免已有结果因键计算错误重跑。
- 新增 `core/AnalysisCacheMemory.kt`（20 行）内存层；`core/AnalysisCacheProvider.kt` 接线。

### 5. 毛玻璃分析卡（上游 2.6.9 为 136 行基础版，本地扩到 374 行）

- `hook/FrostedAnalysisView.kt`（374 行）：卡片追加在微信原消息下方，不是 WindowManager 浮窗，不存在 `ensureWindow`／临时分析气泡／`bringToFront`。
- 新增 `hook/AnalysisCardBackdrop.kt`（122 行）：
  - 降采样比例 ≤ 1/12，位图 ≤ 160 × 280
  - radius 3、七抽头可分离均值模糊，横纵各两轮共四个方向；不使用 `RenderEffect`，不增加依赖
  - `centerCrop` 纯逻辑：`scale = max(tw/sw, th/sh)`，`dx = (tw - sw*scale)/2`，`dy = (th - sh*scale)/2`
  - 首次 attach 与首次 ENTER 请求在下一帧预绘制合并成一次快照；`lastCapture` 用 Choreographer 帧标识，只合并同一宿主窗口同一帧内的请求
  - 滚动、同消息重绑定、临时 detach/attach、CONTENT/RINGS/NONE/DIRECT 更新均不重拍；只有新的 ENTER 或显式 `refreshBackdrop()` 允许重拍一次
  - 采集异常返回空快照并结束本次请求，后续滚动不自动重试；空快照用全不透明渐变兜底
- 卡片宽度与 minWidth 300dp，左右 padding 各 12dp；Loading 用三行非零占位，首行「分析中…」。

### 6. 卡片不透明度

- 新增 `core/CardOpacity.kt`（13 行）。2.7.4 为 85–100% 默认 96%；2.7.5 放宽到 **60–100%，默认 88%**。
- `alpha = (percent * 255 + 50) / 100`；100% 跳过静态位图与底衬，仍绘制渐变、圆角与描边。
- 设置项为「更多 → 分析卡片显示 → 卡片不透明度」SeekBar，键 `card_opacity`（整数）。
- 拖动只更新表面状态并 `invalidate()`，不绑定内容、不请求布局、不触发动画或新快照、不改缓存键与在途请求。

### 7. 卡片配色三选一

- 新增 `core/CardPalette.kt`（19 行）：

| card_palette | 上端 RGB | 下端 RGB | 解析规则 |
|---|---|---|---|
| dark | 0x2B2D34 | 0x202229 | 默认；非法值回落此项 |
| light | 0xEEF1F5 | 0xE3E7ED | 固定浅色，非纯白 |
| auto | 由宿主 uiMode 决定 | 同左 | 夜间 dark，其余 light |

- 快照失败固定使用当前配色的 92% 渐变（alpha = 0xEB），保留圆角描边，不受滑块值影响。
- 文字、标签 span 与描边跟随配色；宿主 `uiMode` 变化也刷新颜色。

### 8. 动画与占位

- 新增 `hook/AnalysisCardMotion.kt`（42 行）、`hook/AnalysisPlaceholderSpan.kt`（17 行）。

| 动作 | 参数 |
|---|---|
| 首次展示 | alpha 0→1、scale 0.96→1、translationY 8dp→0，180ms，DecelerateInterpolator |
| 内容更新 | 文字/概率环 alpha 淡出 120ms → 原位更新 → 淡入 150ms；磨砂底板持续显示 |
| 高度变化 | ValueAnimator 180ms，DecelerateInterpolator，从当前高度单调过渡 |
| 缓存命中首次显示 | 直接显示，不播入场；相同数据重复刷新不触发动画 |
| 关闭 | 淡出 + scale→0.98，120ms 后移除 |

- 动画中途收到新结果会取消旧回调并接续当前 alpha/高度；关闭期间再次展示同一消息会取消移除回调并复用根视图。

### 9. 设置即时生效链路

`SettingsProvider.publish` → `ModulePrefs.applyLocalSettings` → `SettingsBridge.receive` / `SettingsSession.accept` → `onCardOpacityChanged` 回调 → 主线程 `BubbleDecorator.updateOpacity` 遍历已挂载卡片 → 每张卡 `FrostedAnalysisView.updateOpacity()` 改状态并 `invalidate()`。

不等待下一次 render、不触发分析任务、不改缓存标识。

### 10. 2.7.6 绘制一致性

- `FrostedAnalysisView.draw()` 不再先铺不透明 `drawColor`。
- 每帧从 `ModulePrefs.analysisSettings()` 读取一次共享 `RuntimeSettings`，同步 `cardOpacity` 与 `cardPalette`；共享设置为空时才用视图缓存。
- 绘制顺序：圆角裁剪 → 有效快照且透明度 < 100 时画 center-crop 模糊图 → 一次覆盖整个 bounds 的 top/bottom 线性渐变 → 按配色描边 → 内容。bounds 为 `(0, 0, width, max(height, 1))`，只有描边阶段缩进 bounds。

### 11. 测试与文档

- 改动测试文件 22 个；最终 75 个测试类、**460 项断言，0 失败 / 0 错误 / 0 跳过**。
- 新增文档：`docs/SMOOTH_CARD_2.7.1.md`、`FROSTED_CARD_2.7.3.md`、`CARD_OPACITY_2.7.4.md`、`GLASS_CARD_2.7.5.md`、`CONSISTENT_CARD_2.7.6.md`、两份 `ARTIFACT.txt`；`CHANGES.md`、`CHANGES-THINKING.md`、`CHANGES-CACHE.md`。

## 三、文件账目

- 生产代码 43 个文件；其中**纯新增 8 个**：
  - `core/EmotionDistribution.kt` 140 行
  - `hook/AnalysisCardBackdrop.kt` 122 行
  - `hook/AnalysisCardMotion.kt` 42 行
  - `core/AnalysisCacheMemory.kt` 20 行
  - `core/CardPalette.kt` 19 行
  - `reply/ThinkingEffort.kt` 17 行
  - `hook/AnalysisPlaceholderSpan.kt` 17 行
  - `core/CardOpacity.kt` 13 行
- 测试 22 个、文档与 CHANGES 9 个、`version.properties`。
- 上游 2.6.9 已有、本地大幅修改的：`FrostedAnalysisView.kt`（136 → 374）、`EmotionRingSpan.kt`、`AnalysisCardContent.kt`、`BubbleDecorator.kt`、`SqliteAnalysisCache.kt`、`AnalysisResultCache.kt`、`AnalysisThinking.kt`、`ReplyHttpClient.kt`。

## 四、与上游 2.33.0 的对照（后续移植点）

上游 2.6.9 → 2.33.0：64 个提交、274 文件、+21413 / −2451。以下本地定制在上游 2.33.0 中**已不存在**：

| 本地文件 | 行数 | 2.33.0 对应 |
|---|---|---|
| `hook/FrostedAnalysisView.kt` | 374 | `hook/InlineAnalysisCard.kt`(187) + `hook/AnalysisPopup.kt`(162) + `hook/BottomAnalysisNotice.kt`(98) |
| `hook/AnalysisCardBackdrop.kt` | 122 | 无（上游无毛玻璃快照实现） |
| `core/CardOpacity.kt` | 13 | 无（`core/CardDisplaySettings.kt` 只管显示哪几行） |
| `core/CardPalette.kt` | 19 | `hook/HostPalette.kt`(22) 不同职责 |
| `reply/ThinkingEffort.kt` | 17 | `analysis/AnalysisThinking.kt` 已存在，需比对档位实现 |

上游 2.33.0 自带且与本地重叠的：`hook/EmotionRingSpan.kt`（ReplacementSpan + drawArc）、`analysis/AnalysisThinking.kt`、`core/AnalysisResultCache.kt`(43)、`core/AnalysisCacheProvider.kt`、`core/SqliteAnalysisCache.kt`。

移植结论：需要重新做的是「卡片表面三参数（不透明度/配色/快照时机）」与「内容键控缓存、五档思考强度」的差异部分；情绪概率环与归一化在上游已有对应实现，应先比对再决定是否保留本地版本。

## 五、复现命令

```bash
cd /workspace/yanwai
git log --oneline ddb420e..HEAD                 # 6 个提交
git diff --stat ddb420e HEAD                    # 76 文件 +3267/-370
git diff --diff-filter=A --name-only ddb420e HEAD   # 新增文件清单
git diff --diff-filter=M --name-only ddb420e HEAD   # 修改文件清单
```
