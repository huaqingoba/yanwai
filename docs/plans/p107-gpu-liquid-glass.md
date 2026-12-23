# p107 GPU Liquid Glass 技术实施规划

基线是 `p107-plan` 的 `90d78cd`（3.1.3，versionCode 215，微信 8.0.78，`dev.jev.wechatmood`）。本文件只描述实施方案；p107 规划阶段不改业务源代码、`version.properties` 或 `local.properties`，不运行 Gradle，不安装 APK，不操作 Eta 进程。

## 1. 目标与非目标

### 目标

1. 在现有原生 Android View/Canvas 体系中增加一个 `RenderNode + RenderEffect` 玻璃后端。API 31（Android 12）及以上硬件画布启用；API 33 及以上再启用 AGSL RuntimeShader 折射与 vibrancy。RenderNode 记录的是宿主 View 的绘制命令，模糊和 shader 由 HWUI/RenderThread 执行。
2. 回复抽屉、朋友圈赞/评论 PopupWindow、聊天分析卡片三个宿主玻璃面使用同一个 GPU 后端。绘制范围只覆盖目标区域外扩 24dp 的局部区域，最终仍由目标自己的圆角 clip、tint、内阴影和 rim 完成。
3. API 28–30、软件 Canvas、JVM/`RendererHarness` 等无法使用 RenderNode/RenderEffect 的环境继续使用现有 `GlassBackdrop` CPU 抓图与三遍盒式模糊。GPU 在运行时失败时保留最后成功帧，并切到对应 CPU fallback；不因为一次失败破坏面板可读性。
4. 彻底撤掉朋友圈 PopupWindow 和回复抽屉的系统跨窗口模糊。面板仍保留原有 dim、颜色、开关、文案、日志语义和首帧防黑闪流程；朋友圈背景模糊只存在于菜单圆角区域。
5. 保留 `GlassLensShader.SOURCE` 的圆角 SDF、`circleMap`、24dp 折射和 1.5 倍 vibrancy；不要再复制第二份 AGSL 字符串。

### 非目标

- 不全面迁移 Compose。WeKit 的 `ViewBackdrop.kt` 依赖 Compose `GraphicsLayer` 录制，且 WeChat 的实际内容是原生 View；本项目三个目标面都已经是注入到 WeChat 原生窗口的 View/Drawable。引入 Compose 会增加注入类加载、依赖和窗口边界风险，不能解决原生 View 的跨窗口采样问题。本计划只移植 WeKit 的录制坐标、RenderEffect 链和 AGSL 数学。
- 不引入 `miuix-blur`、miuix 或其他新依赖。
- 不改变 p101–p106 已交付的业务功能、设置开关、文案、主题色、分析结果、朋友圈原生赞/评论行为、`MomentsNativeMenuVisibility` 的 hide/show 防黑闪、报告全屏行为。
- 不改 `GlassScene` 的其他静态 App 页面；普通工具栏、设置卡片和对话框继续使用现有 CPU/静态玻璃路径，只有本计划明确的三个宿主玻璃面接入 GPU。
- 不移植 WeKit 的设备姿态高光、动画、chromatic dispersion 或 Compose layer downscale；本次只做固定几何、固定参数的 GPU 后端。

## 2. 问题与证据

### 现有 CPU 路径

- `app/src/main/java/dev/jev/wechatmood/glass/GlassMaterial.kt:7-16` 定义 `CAPTURE_WIDTH=720`、`CAPTURE_HEIGHT=1400`、`BLUR_SIGMA_DP=8f`、`SAMPLE_BLEED_DP=24`。`GlassBackdrop.kt:102-190` 在 UI 线程计算坐标、创建软件 Bitmap、调用 `source.draw(canvas)`；`GlassBackdrop.Capture.prepare()` 再读取像素并在后台执行 `GlassBlur.pyramid` 的三遍盒式模糊。
- `GlassBackdrop.kt:134-154` 用 `getLocationOnScreen` 计算目标相对 source 的位置，区域向外扩 24dp 后裁剪，并把区域转成 target-local 坐标；`GlassBackdrop.kt:174-180` 临时把 target alpha 设为 0 排除自己。这套逻辑要保留作为 fallback，但它会产生最多 720×1400 的 CPU 位图、像素数组、三层 Bitmap 和后台线程生命周期。
- `LiveGlassBackdropBinding.kt:15-29,106-165` 每个 live 面板持有 Handler、轮询器和单线程 `ThreadPoolExecutor`，UI 线程 snapshot、后台 worker blur、主线程发布。`LiveBackdropPoller.kt:4` 默认间隔是 300ms。p101 旧实现的 live 轮询基线是 120ms；p107 不删除旧调用方仍需保留该历史参数语义，但新 GPU 路径不轮询。
- `AnalysisCardBackdropCapture.kt:16-24,91-160` 当前分析卡使用 `AnalysisCardRefreshState(intervalMs=500L)`；`ScrollIdleGate.kt:4` 要求停止滚动 350ms 后才抓图。抓图时设置 `FrostedAnalysisView.capturing=true`，调用 `GlassBackdrop.snapshot(root, card, excludeTarget=true)`，再由 `YanwaiAnalysisGlassBlur` worker 模糊。

### 现有玻璃绘制与 AGSL

- `LiquidGlassDrawable.kt:24-87` 保存 `frozen/frame/BitmapShader`，`setSystemBlurActive` 会让 `sample()` 返回 null，但继续画 tint、内阴影和边缘；`LiquidGlassDrawable.kt:149-196` 通过 BitmapShader local matrix 对齐 `GlassBackdrop.area`。
- `LiquidGlassDrawable.kt:199-252` 的 draw 顺序是圆角 clip → backdrop/sample → frost → tint gradient → `drawInnerShadow` → border/rim。`drawInnerShadow`（255-266）是 `0x26000000`，高度 `min(24dp, height/4)`；`GlassShape.kt:79-102` 的液态 rim 使用白色渐变、`2.4dp` 内线和 `0x1AFFFFFF`。
- `GlassLens.kt:15-87` 只在 API 33 构造 `RuntimeShader`，统一设置 `size`、四个 `cornerRadii`、`refractionHeight=24dp*density`、`refractionAmount=-24dp*density`、`depthEffect=0`；`SOURCE`（100-162）含 rounded-rect SDF、`circleMap` 和 `vibrant()` 的 luma 权重与饱和度 1.5。这份 `SOURCE` 是 GPU RenderEffect 的唯一 AGSL 来源。

### 系统窗口模糊造成的实际问题

- 回复抽屉 `ReplyDrawerController.kt:121-145` 创建 `blurWindowManager`、listener 和 `lastWindowBlurEnabled`；`1923-1983` 的 `applyWindowBlur` 在 API 31+ 设置 `FLAG_BLUR_BEHIND`、`setBackgroundBlurRadius(30dp)`、`attributes.blurBehindRadius`，active 时 dim 为 0.18，失败时才回到 0.32。`open()`（2288-2330）和全屏切换（423-434）反复调用这些方法。
- 朋友圈 `MomentsActionCard.kt:79-84` 保存 `popupSystemBlurRequested/popupSystemBlurFailed/lastSystemBlurActive` 和 `WindowManager`；`applyPopupWindowBlur`（468-522）把 24dp 乘 density 后写入 PopupWindow 的 `FLAG_BLUR_BEHIND`/`blurBehindRadius`。`MomentsMenuPopup.kt:239-255` 在每次 `PopupWindow.update` 或几何修正后再次调用它。
- 设备日志已证明问题不是推测：`/data/user/0/com.tencent.mm/files/mood.log` 在 2026-12-23 07:41 附近记录了多次 `MOMENTS_GLASS_SYSTEM_BLUR enabled=true radiusPx=82 kind=IMPROVE`（例如日志行 1844、1875、1915、1953）；同一时段菜单打开时整屏背景被系统模糊，而非只模糊菜单圆角区域。回复抽屉记录 `GLASS_SYSTEM_BLUR enabled=true radiusPx=103 api=37 dim=0.18`（日志行 2057、2065、2160、2166）。
- 系统 blur 是 WindowManager 的跨窗口 behind effect，作用边界是窗口而不是菜单 Drawable 的圆角 path；因此 PopupWindow 的 82px radius 会把整个屏幕后景糊掉。GPU 方案必须把采样和 blur 放进目标 Drawable 的局部 RenderNode，系统窗口参数不再参与。

## 3. 核心设计：GPU 玻璃后端

### 3.1 文件、类和职责

新增以下两个文件：

- `app/src/main/java/dev/jev/wechatmood/glass/GpuGlassGeometry.kt`：纯 Kotlin、无 Android 类型的几何函数，便于 JVM 单测。
  - `data class Geometry(val targetLeftInSource: Float, val targetTopInSource: Float, val region: RectFLike, val drawX: Float, val drawY: Float)`；实际生产可用 `android.graphics.RectF`，测试用 `GpuGlassGeometry.Rect` 或直接返回四个 Float。
  - `fun compute(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int, targetLeftInSource: Float, targetTopInSource: Float, bleedPx: Float): Geometry?`。
  - 计算非有限数、零尺寸、交集为空时返回 null；所有边界以 Float 计算，最终 Node 尺寸用 `ceil` 后 `coerceAtLeast(1)`。
- `app/src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt`：持有 View 弱引用、RenderNode、RenderEffect 和 VTO 生命周期。
  - `class GpuGlassBackdrop(target: View, source: View, radiusPx: Float, density: Float, excludeTarget: Boolean, scaleFactor: Float = 1f, onFallback: ((String) -> Unit)? = null) : AutoCloseable`。
  - 必须提供 `fun attach()`, `fun close()`, `fun requestRecord()`, `fun draw(canvas: Canvas): Boolean`, `fun invalidate()`, `fun updateVisibility()`, `fun isGpuAvailable(): Boolean`。
  - `isGpuAvailable()` 只返回 `Build.VERSION.SDK_INT >= 31`、target/source 已 attach、两者尺寸非零、可见且 `target.isHardwareAccelerated && source.isHardwareAccelerated` 均成立的结果；真正 draw 时仍检查 `canvas.isHardwareAccelerated`。
  - 字段包括 `WeakReference<View>`、`RenderNode?`、`ViewTreeObserver?`、pre-draw/layout/attach/scroll listener、`region/drawX/drawY`、`lastSourceOrigin/lastTargetOrigin/lastSize/lastRadius`、`geometryDirty`、`recording`、`closed`、`gpuDisabledReason` 和限频日志时间戳。不得强引用 Activity、Window、Drawable 或线程。
  - API 33 的 `RuntimeShader` 必须放在 `@RequiresApi(33)` 的嵌套实现中，API 31/32 类加载和构造路径不得触碰 `RuntimeShader`。所有 RenderNode/RenderEffect/RuntimeShader 操作捕获 `Throwable` 与 `OutOfMemoryError`。

`LiquidGlassDrawable` 增加 `fun setGpuBackdrop(backdrop: GpuGlassBackdrop?)` 和 `private var gpuBackdrop`。GPU 绘制成功时跳过 BitmapShader `sample()`；GPU 首帧尚未记录时画 `backdropExpected` 的 tint/frost/rim，不能画黑色。GPU 失败时调用 owner 的 fallback 回调，清掉 GPU 引用并交给宿主创建 CPU binding。现有 `setBackdrop`, `setBackdropExpected`, tint、内阴影、边缘和 `GlassLensShader` CPU fallback 保留。

`LiquidGlass` 增加一个唯一工厂：

```kotlin
fun gpuBackdrop(
    target: View,
    source: View,
    drawable: LiquidGlassDrawable,
    excludeTarget: Boolean = false,
    intervalMs: Long = 0L,
    onFallback: ((String) -> Unit)? = null,
): GpuGlassBackdrop?
```

API 31 以下直接返回 null；返回非 null 后立即 `attach()`，由宿主在 `isGpuAvailable()` 为 false 时选择 CPU binding。`intervalMs` 不用于 GPU 轮询，保留参数只为让接入点统一声明 fallback 间隔，不能在 GPU 模式启动 Handler 轮询。

### 3.2 坐标与区域计算（必须按此公式编码）

1. source 和 target 必须使用同一坐标空间。生产实现优先同时调用 `getLocationOnScreen(sourceOrigin)` 与 `getLocationOnScreen(targetOrigin)`；如果某个 ROM 只能提供 window 坐标，则两个 View 一起改用 `getLocationInWindow`，严禁混用 screen/window 坐标。
2. 目标左上角在 source 坐标系中的位置为：

   ```text
   targetLeftInSource = targetOrigin[0] - sourceOrigin[0]
   targetTopInSource  = targetOrigin[1] - sourceOrigin[1]
   ```

3. `BLEED_DP = 24f`，`bleedPx = BLEED_DP * density`。初始区域为：

   ```text
   requested = RectF(
       targetLeftInSource - bleedPx,
       targetTopInSource - bleedPx,
       targetLeftInSource + target.width + bleedPx,
       targetTopInSource + target.height + bleedPx,
   )
   region = requested ∩ RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
   ```

   `region` 保留在 source 坐标系；交集为空或宽高小于 1px 时不录制。
4. 目标本地绘制偏移为：

   ```text
   drawX = region.left - targetLeftInSource
drawY = region.top  - targetTopInSource
   ```

   正常情况下约为 `-bleedPx`；屏幕边缘被裁剪时可为 0 或其他非正值。该偏移必须记录到 `GLASS_GPU_READY`，不得用屏幕坐标直接当 Drawable 坐标。
5. 每次 geometry dirty 时调用：

   ```kotlin
   node.setPosition(0, 0, regionWidth, regionHeight)
   val recordingCanvas = node.beginRecording(regionWidth, regionHeight)
   recordingCanvas.translate(-region.left, -region.top)
   source.draw(recordingCanvas)
   node.endRecording()
   ```

   `regionWidth/regionHeight` 是向上取整后的 Node 像素尺寸。开始录制前设置 `recording=true`；`finally` 中无论成功与否都调用 `endRecording`（若 beginRecording 尚未成功则不调用），恢复 `recording=false`。
6. `draw(canvas)` 在 target 本地坐标、调用方已完成圆角 clip 的前提下执行：

   ```kotlin
   canvas.save()
   canvas.translate(drawX, drawY)
   canvas.drawRenderNode(node)
   canvas.restore()
   ```

   不在 GpuGlassBackdrop 内重新画 target 的 tint/rim；这些仍由 `LiquidGlassDrawable.draw` 完成。
7. target 处在 source 子树内时，录制前设置 `FrostedAnalysisView.capturing=true`，source.draw 完成后在 `finally` 恢复。`FrostedAnalysisView.draw` 在该标志为 true 时立即 return，因此所有分析卡片（当前卡和同 root 下的其他卡）都被排除。回复 Dialog 和 PopupWindow 的 source 是 Activity decor，target 是独立窗口，按 `target.windowToken !== source.windowToken` 判定无需排除；若 ROM 把 detail 菜单挂回同一 decor，则改用同样的 exclusion callback，不能允许递归采样。

### 3.3 RenderEffect 链和 uniforms

- API 31–32：

  ```kotlin
  val blur = RenderEffect.createBlurEffect(
      8f * density,
      8f * density,
      Shader.TileMode.CLAMP,
  )
  node.setRenderEffect(blur)
  ```

  这里的参数是 HWUI RenderEffect 使用的像素 blur radius；它不是 `GlassBlur.radius()` 的三遍 box 半径，也不是 CPU 的数学 sigma。数值直接对应 WeKit `FloatingBottomBar.kt:487-489` 的 `liquidGlassBlurRadius.toPx()` 方案，并固定为 8dp。
- API 33+：创建 `RuntimeShader(GlassLensShader.SOURCE)`，设置 input shader name 为 `content`，再构造：

  ```kotlin
  val lens = RenderEffect.createRuntimeShaderEffect(runtimeShader, "content")
  val blur = RenderEffect.createBlurEffect(8f * density, 8f * density, Shader.TileMode.CLAMP)
  node.setRenderEffect(RenderEffect.createChainEffect(lens, blur))
  ```

  `createChainEffect(lens, blur)` 明确表示把 blur 结果送入 lens；这样先获得 8dp 的柔化背景，再在圆角边缘取样折射。若实际设备渲染顺序验证发现 API 文档/ROM 的 outer-inner 定义相反，不能悄悄改调用顺序，必须以单测的链选择断言和装机截图共同确认。
- RuntimeShader uniforms 必须在每次 target 尺寸、位置或 radius 改变时更新：

  ```text
  size            = (target.width.toFloat(), target.height.toFloat())
  offset          = (drawX, drawY)
  cornerRadii     = (radiusPx, radiusPx, radiusPx, radiusPx)
  refractionHeight= 24f * density
  refractionAmount= -(24f * density)
  depthEffect     = 0f
  ```

  `offset=drawX,drawY` 的符号要保持现有 `GlassLensShader.SOURCE` 约定：node 的 `(0,0)` 在 source `region.left/top`，target 左上在 node 的 `-drawX/-drawY`，AGSL 的 `(coord + offset)` 才回到 target-local 坐标。WeKit `Lens.kt:62-67` 的调用方传正 24dp，内部把 uniform 写为负值；本项目的 GpuGlassBackdrop 直接写负值，但 `GlassLensShader` CPU 路径继续保持现有实现。
- `cornerRadii` 使用 target 实际 radius（先按宽高用 `GlassMaterial.radius` clamp），四角相同；`vibrant()` 保持 luma `(0.2126,0.7152,0.0722)` 和 saturation 1.5。API 31/32 不构造 RuntimeShader，只有 blur。

### 3.4 录制触发、生命周期和防重入

- `attach()` 注册 target 的 attach listener、target/source 的 layout listener、source 的 `ViewTreeObserver.OnPreDrawListener` 和 source/target 的 scroll listener。注册前保存 observer；每次 callback 先检查 `observer.isAlive`，失效时从当前 `viewTreeObserver` 重新注册，避免 Android attach 后 VTO 替换导致停止刷新。
- pre-draw listener 的逻辑固定为：source/target 可见、已 attach 且尺寸非零时，若 `source.isDirty`、`geometryDirty`、source/target 位置/尺寸变化或收到 `requestRecord()`，调用 `recordSource()`，成功后 `target.invalidate()`。不在每个 idle frame 盲目录制；WeKit `ViewBackdrop.kt:71-77` 的 `sourceView.isDirty` gate 是依据。
- `requestRecord()` 是立即重录语义，供 `refreshBackdrop()` 和首次 attach 使用；如果当前 `recording` 为 true，只置 `geometryDirty=true`，不递归调用。`draw()` 发现尺寸/位置/radius 改变时只标记 dirty 并使用最后成功 node，下一次 pre-draw 完成更新。
- `updateVisibility()` 必须同时检查 `target.isShown`、`source.isShown`、`target.windowVisibility == View.VISIBLE`、`source.windowVisibility == View.VISIBLE`、两者 attach 和尺寸。隐藏时停止监听触发的录制、清理 RenderEffect 或保留 node 但不 draw；再次可见时 requestRecord。close 时移除所有 listener、清除 `RenderNode.setRenderEffect(null)`、释放 RuntimeShader 引用并清空弱引用。
- source 可能被替换（例如 PopupWindow 重建 decor）；宿主必须 close 旧对象、以新 target/source 创建对象，不得修改旧对象的弱引用后继续持有旧 VTO。Dialog/Pupup/卡片 detach 和主题切换都调用 close/重新绑定。

### 3.5 线程、性能和内存预算

- `source.draw`、`RenderNode.beginRecording/endRecording`、uniform 更新全部在 UI 线程；它们只录制 HWUI display-list 命令，不在 UI 线程做 CPU 光栅。RenderEffect 的 blur/AGSL 执行由 RenderThread/GPU 完成。
- 默认 `scaleFactor=1f`，先以局部区域保证文字和细线清晰。实现必须保留 scale 参数以便后续测量：当设置为 `s`（允许值只有 `0.5f` 或 `1f`）时，Node 录制尺寸为 `ceil(region.width*s)`/`ceil(region.height*s)`，录制 canvas 先 `scale(s,s)` 后 `translate(-region.left,-region.top)`；绘制时在 `translate(drawX,drawY)` 后 `scale(1/s,1/s)` 再 drawRenderNode；`size/offset/cornerRadii/refractionHeight/refractionAmount/blurRadius` 均先乘 `s`。初始实现和验收固定为 `s=1f`，只有性能数据证明必要时才切换 0.5，不能在未测量时默认降采样。
- 每个目标只保留一个 RenderNode 和一个 RuntimeShader，避免每帧重编译；只在 geometry/uniform 变化时调用 setter。局部 Node 不再分配 `Bitmap`、像素数组或后台 blur worker，预期减少 GC、CPU 峰值和电量消耗。代价是每个可见分析卡可能各自重录一段 decor 命令，多个卡同时 dirty 时仍有 UI 线程录制成本；日志和 Perfetto/帧时间必须验证这一成本没有超过 CPU 方案。
- RenderNode display list 的 GPU 内存与 region 面积成正比，通常远小于 720×1400 CPU 位图+三层 pyramid；Popup/Drawer 只记录菜单/抽屉外扩区域，分析卡只记录卡片外扩区域。不得为了省内存改成全屏 RenderNode。

### 3.6 容错、回退和诊断

- 回退条件：`api31-`、`!canvas.isHardwareAccelerated`、source/target detached、visibility/size 为 0、屏幕坐标获取异常、`RuntimeShader`/`RenderEffect` 构造异常、`beginRecording/endRecording` 抛出任意 `Throwable` 或 `OutOfMemoryError`。失败时保留最后一次成功 RenderNode（若仍可 draw），连续失败才触发宿主 CPU binding；不能清掉可读 tint。
- 每一种 reason 只在首次或至少 10 秒间隔记录：
  - `GLASS_GPU_READY api=<api> lens=<true|false> w=<targetW> h=<targetH> region=<l>,<t>,<r>,<b> draw=<drawX>,<drawY> scale=<s>`。
  - `GLASS_GPU_RECORD_FAILED stage=<geometry|record|effect|draw> reason=<ExceptionSimpleName>`，限频。
  - `GLASS_GPU_FALLBACK reason=api31-|software|detached|zero-size|effect-error|record-error|oom`，限频。
  - `MOMENTS_GLASS_GPU mode=gpu|cpu reason=<...> w=<...> h=<...>`。
  - `ANALYSIS_CARD_GPU mode=gpu|cpu reason=<...> w=<...> h=<...> region=<...>`。
- `GLASS_SYSTEM_BLUR`、`MOMENTS_GLASS_SYSTEM_BLUR`、`MOMENTS_GLASS_SYSTEM_BLUR_FAILED` 在 p107 生产代码和接线测试中都必须消失；不保留“仅日志兼容”分支，以免装机后误以为系统 blur 仍然工作。

## 4. 三个接入点的逐项改造

### A. 回复抽屉

**文件和调用**

- `ReplyDrawerView.kt:93-139`：把 `bodyBackdrop: LiveGlassBackdropBinding?` 拆成 `gpuBackdrop: GpuGlassBackdrop?` 与 `cpuBackdrop: LiveGlassBackdropBinding?`。创建 body 的 `LiquidGlass.surface(... radiusDp=24f, fill=theme.dialogSurface, tintAlpha=PanelOpacity.fraction(ModulePrefs.panelOpacity), border=theme.border, liquidLens=true)` 保持不变；随后尝试 `LiquidGlass.gpuBackdrop(body, activity.window.decorView, glass, onFallback=...)`。
- GPU 可用并成功 attach 时调用 `glass.setGpuBackdrop(gpuBackdrop)`，不创建 CPU worker；API/画布不可用时创建 `LiquidGlass.liveBackdrop(body, activity.window.decorView, glass, intervalMs=300L)`。fallback 仍使用 `excludeTarget=false`，因为 Dialog 是独立窗口；如果检查发现 ROM 把 body 画入 source，则切到 exclusion callback。
- `onVisibilityChanged`, `onWindowVisibilityChanged`, `onAttachedToWindow`, `onDetachedFromWindow` 必须转发到 GPU `updateVisibility()/close()` 和 CPU binding `updateVisibility()/close()`；关闭时 `glass.setGpuBackdrop(null)`、`glass.setBackdrop(null)`，防止重开抽屉复用旧 RenderNode。
- 删除 `setSystemBlurActive(active)` 及其 `systemBlurActive` 字段；用 `setGpuBackdropEnabled(enabled: Boolean)` 或内部 `refreshBackdropVisibility()` 表达“GPU 外部背景已绑定/暂停”，不要再以 system blur 命名。GPU active 时 Drawable 跳过 CPU `sample()`；GPU 不可用时 CPU binding 才运行。

**Controller 清理**

- `ReplyDrawerController.kt:121-145` 删除 `blurWindowManager`、`windowBlurListener`、`lastWindowBlurEnabled` 和 `Consumer` import。
- 删除 `currentWindowBlurEnabled`, `applyWindowBlur`, `startWindowBlurListener`, `stopWindowBlurListener`（1923-1983）以及所有调用点：`setReportFullscreen`（423-434）、`open`（2307、2329-2330）、`dismiss`、`close`、Dialog `onDetachedFromWindow`。
- `open()` 的 Window 参数保留 `FLAG_DIM_BEHIND`，固定 `setDimAmount(0.32f)`（当前 2305 的 fallback 值）；不得设置 `FLAG_BLUR_BEHIND`、`setBackgroundBlurRadius`、`blurBehindRadius` 或跨窗口 blur listener。`ReplyReportFullscreenWindow` 进入全屏时 dim 为 0，恢复普通抽屉时再显式设置 0.32；全屏报告内容自身仍不采样 GPU。
- `setReportFullscreenContent` 结束全屏后调用 `refreshBackdropVisibility()`，而不是旧的 `setSystemBlurActive(systemBlurActive)`。切换全屏期间关闭 GPU/CPU 背景 binding，恢复后 GPU 优先、CPU fallback 次之。

**保留行为与验收**

- 保留 PanelOpacity 的 0–100、5 步进、默认 45；玻璃半径、tint、border、liquid lens、输入框、页面高度、报告导航和日志均不变。
- API 33+ 硬件画布：抽屉圆角区域采样 Activity decor 的局部 RenderNode，8dp blur+24dp lens；Activity 背景只在抽屉目标外扩区域改变。API 31/32 只有 blur；API 28–30/软件画布使用 300ms CPU live fallback。
- 验收：正常抽屉 dim 为 0.32；全屏报告 dim 为 0；日志有 `GLASS_GPU_READY` 或明确 `GLASS_GPU_FALLBACK`，没有任何 `GLASS_SYSTEM_BLUR`；抽屉打开、切页、隐藏、重开、主题切换、关闭后都无黑帧、无旧帧泄漏。

### B. 朋友圈赞/评论 PopupWindow

**文件和调用**

- `MomentsActionCard.kt:79-84` 删除 `popupSystemBlurRequested`, `popupSystemBlurFailed`, `lastSystemBlurActive` 和 `popupWindowManager`；删除相关 `Build.VERSION`/`WindowManager` import（仍被其他几何代码使用的 import 只保留必要项）。
- `geometryListener`（154-157）、首绘门（208-242）、`show()`（255-280）和 `restorePopupGlass()` 中所有 `applyPopupWindowBlur()` 改为 `applyPopupBackdrop()`。
- `applyPopupGlass()`（428-466）继续创建 `LiquidGlass.surface(popupDecor, radiusDp=18f, fill=MomentsGlassPalette.fill(dark), tintAlpha=.45f, border=..., liquidLens=true)` 和 `MomentsMenuGlassDrawable`；创建后绑定 `GpuGlassBackdrop(popupDecor, activity.window.decorView, glass)`。GPU 失败时才创建 `LiquidGlass.liveBackdrop(popupDecor, activity.window.decorView, glass, 150L)`。使用 `glass.setBackdropExpected(true)` 维持首帧可读 frost/tint。
- 新的 `internal fun applyPopupBackdrop()` 只负责检查 dismissed/visibility、更新 GPU 几何和 CPU fallback，不再修改 `WindowManager.LayoutParams`。删除 `updatePopupBlurParams`, `logSystemBlur`, `popupSystemBlur*`, `lastSystemBlurActive` 和全部 `FLAG_BLUR_BEHIND/blurBehindRadius`。
- `restorePopupGlass()`（527-543）先 `restoreNativePopupVisibility`，再 close GPU/CPU binding、`glass.setGpuBackdrop(null)`、`glass.setBackdropExpected(false)`、`glass.setBackdrop(null)`，恢复原始背景、clip/elevation。不得调用任何 window blur 清理。
- `MomentsMenuPopup.kt:239-255` 的 resize/retry 继续修正 popup 几何，但调用 `card.applyPopupBackdrop()` 只让 GPU 重新计算 region；`resizePopupDecor()` 内不写 blur flags/radius。`MomentsGlassPalette.WINDOW_BLUR_RADIUS_DP` 常量删除；`LIVE_BACKDROP_INTERVAL_MS=150L` 保留为 CPU fallback 唯一间隔。

**保留行为与验收**

- p106 的白菜单 45% 染色（`GLASS_TINT_ALPHA=.45f`）、`liquidLens=true`、palette/frost、native foreground/icon tint、原生菜单 hide/show 和 `POPUP_REVEAL_TIMEOUT_MS=500L` 全部保留。
- PopupWindow 是独立窗口时不排除 target；如果 detail overlay 被挂回 Activity decor，`GpuGlassBackdrop` 按 target/source windowToken 检查并启用 exclusion callback，不能采样自身。
- 验收：菜单圆角区域能看到实时、局部模糊和 API 33 折射；屏幕其他区域保持原始清晰度，日志没有 `MOMENTS_GLASS_SYSTEM_BLUR`；首次打开不露出黑色原生菜单，`MOMENTS_NATIVE_HIDDEN`/`MOMENTS_NATIVE_SHOWN` 配对；重用 PopupWindow、`PopupWindow.update`、横竖屏/主题切换和关闭都不残留 RenderNode 或 CPU worker。

### C. 聊天分析卡片

**GPU 路径**

- `FrostedAnalysisView.kt:29-47` 增加 `private var gpuBackdrop: GpuGlassBackdrop?` 和 `gpuBackdropDrawn` 状态。`momentsSurface=true` 仍然不创建 backdrop、不采样背景，朋友圈内联分析卡保持当前渐变路径。
- `onAttachedToWindow()`（316-323）对聊天卡以 `rootView` 为 source 创建 GPU binding，target 为当前卡，`excludeTarget=true`；如果 API/硬件画布不可用，才创建现有 `AnalysisCardBackdropCapture` CPU scheduler。`onDetachedFromWindow()`（325-335）按相反顺序关闭 GPU/CPU 并释放已有 snapshot。
- `AnalysisCardBackdropCapture` 改为拥有一个 `GpuGlassBackdrop?` 或由 View 注入；`updateVisibility` 在 GPU 模式只转发 visibility，`refresh()` 直接调用 `gpu.requestRecord()` 并 `card.invalidate()`，`close()` 移除监听。只有 `gpu == null` 时才执行 `AnalysisCardRefreshState(intervalMs=500L)`、`ScrollIdleGate(350L)`、worker 和 `GlassBackdrop.snapshot`。
- `FrostedAnalysisView.draw`（388-454）保留最前面的 `if (capturing) return`。聊天卡优先调用 `gpuBackdrop.draw(canvas)`；成功时按现有顺序画 tint gradient、stroke、`GlassEdges`、super text。GPU 未成功时继续走现有 `Snapshot/BitmapShader/GlassLensShader` CPU 代码。GPU 不改变 `AnalysisCardBackdrop` 的 opacity、palette、文本透明度和动画。
- source root 的 pre-draw dirty gate 记录局部卡片区域；同一 root 的所有 `FrostedAnalysisView` 在 recording 期间都因静态 `capturing` 标志跳过，因此不会把其他分析卡或自己画进背景。`refreshBackdrop()` 语义保持“立即重录”：GPU 调 `requestRecord()`，CPU 调现有 `state.refresh()`。

**刷新策略、性能和限制**

- GPU 模式不再等待 500ms，也不再要求滚停 350ms；RecyclerView 滚动、root invalidate 或 root `isDirty` 触发 pre-draw 录制，录制完成后只 invalidate card。这样滚动时由 HWUI 合成 RenderEffect，不产生 CPU Bitmap/worker；CPU fallback 继续保留 500ms cadence + 350ms idle gate，避免旧机滚动抖动。
- 由于每张卡都记录 root 的局部命令，需在 Perfetto/帧时间中核对多卡同时 dirty 的 UI 线程开销；默认 scale=1，只有数据证明必要时才改 0.5 并同步所有 uniforms。
- `SurfaceView`/`TextureView`/视频等硬件 surface 不会被 `View.draw()` 记录，背景可能为空或保持 frost；GPU 和 CPU 均记录 `GLASS_GPU_RECORD_FAILED`/`GLASS_GPU_FALLBACK` 后保留可读色块。此限制要在装机验收中明确记录，不伪装成已支持。
- 验收：聊天卡 API31+ 硬件画布有 `ANALYSIS_CARD_GPU mode=gpu`，滚动中不再产生 `YanwaiAnalysisGlassBlur` worker；API28–30、软件画布和 JVM harness 仍有 CPU snapshot；卡片复用、detach、低内存 trim、主题切换和 opacity 0/88/100 均保持现有结果。

## 5. 常量与参数总表

| 参数 | 固定值/来源 | p107 处理 |
|---|---:|---|
| GPU/RenderEffect blur radius | `8dp * density` | 新 GPU 固定；与 CPU `BLUR_SIGMA_DP` 数值相同但语义不同 |
| AGSL refractionHeight | `24dp * density` | 保留 `GlassLensShader`/WeKit 值 |
| AGSL refractionAmount | `-(24dp * density)` | 保留 WeKit inward bend；CPU 与 GPU 都不得改成正值 |
| AGSL vibrancy | `1.5` | 保留 `vibrant()` luma 与饱和度 |
| GPU sample bleed | `BLEED_DP=24dp` | geometry region 向外扩后与 source bounds 求交 |
| CPU sample bleed | `GlassMaterial.SAMPLE_BLEED_DP=24` | 不改 |
| CPU texture bounds | `CAPTURE_WIDTH=720`, `CAPTURE_HEIGHT=1400` | 不改，仅 fallback |
| Panel opacity | `PanelOpacity.DEFAULT=45`, MIN 0, MAX 100, STEP 5 | 不改；抽屉 tint 继续从 Build/Prefs 读 |
| Card opacity | `CardOpacity.DEFAULT=88`, MIN/MAX 0/100 | 不改 |
| Moments tint | `MomentsGlassPalette.GLASS_TINT_ALPHA=.45f` | 不改，p106 视觉契约 |
| Moments panel radius | `PANEL_RADIUS_DP=18f` | 不改 |
| Moments palette | light fill `#F8FFFC`, top `#FCFEFC`, ink `#182B24`, accent `#20685C`, border `#D1DDD5`; dark fill `#192A24`, top `#20312B`, ink `#E1EEE6`, accent `#8CD7C0`, border `#394B40` | 不改 |
| Moments frost | light `0x70FFFFFF/0x66FFFFFF`; dark `0x80000000/0x75000000` | 不改 |
| inner shadow | `0x26000000`, height `min(24dp, h/4)` | 不改 |
| liquid rim | white gradient `0xD9FFFFFF,0x40FFFFFF,0x73FFFFFF`; inner stroke `2.4dp`, color `0x1AFFFFFF` | 不改 |
| 旧 live poll interval | p101 历史 120ms | 仅旧调用方兼容；GPU 不轮询 |
| Reply CPU fallback | `300L`（`LiquidGlass.liveBackdrop`/`LiveBackdropPoller` 当前默认） | 仅 GPU 不可用时 |
| Moments CPU fallback | `LIVE_BACKDROP_INTERVAL_MS=150L` | 仅 GPU 不可用时 |
| Analysis CPU fallback | `AnalysisCardRefreshState=500L` + `ScrollIdleGate=350L` | 仅 GPU 不可用时 |
| Popup reveal watchdog | `POPUP_REVEAL_TIMEOUT_MS=500L` | 防黑闪保留，不是 backdrop interval |
| RenderNode scale | 初始 `1f`；可验证的降采样值只有 `0.5f` | 初始不降采样 |
| system blur radius/dim | Popup 旧 24dp/约 82px；Drawer 旧 30dp/约 103px、active dim 0.18 | 全部删除；普通 Drawer 固定 dim 0.32，fullscreen 0 |

## 6. 兼容与回退矩阵

| Android/画布 | Reply Dialog | Moments PopupWindow | 同窗口聊天分析卡 |
|---|---|---|---|
| API 28–30 硬件 | 无 RenderEffect；CPU `liveBackdrop(300ms)` | 无系统 blur；CPU `liveBackdrop(150ms)` | CPU 500ms + 滚停 350ms |
| API 28–30 软件/JVM | CPU/可读 tint；JVM 不创建 Android GPU 对象 | CPU/可读 tint；JVM harness 只走静态/CPU断言 | `RendererHarness` 明确 `gpu=false`，走 snapshot/渐变替身 |
| API 31–32 硬件 | RenderNode + 8dp blur；lens=false；失败切 CPU 300ms | RenderNode + 8dp blur；无系统窗口 blur；失败切 CPU 150ms | RenderNode + 8dp blur；排除全部分析卡；失败切 CPU |
| API 31–32 软件 | 同 API28–30 CPU fallback | 同 API28–30 CPU fallback | 同 CPU fallback |
| API 33+ 硬件 | RenderNode + blur + AGSL lens/vibrancy | RenderNode + blur + AGSL lens/vibrancy | RenderNode + blur + AGSL lens/vibrancy |
| API 33+ 软件 | CPU fallback | CPU fallback | CPU fallback |

Dialog 与 PopupWindow 的 source/target 是不同 Window 时用 screen 坐标相减，GPU Node 只记录 Activity decor 的目标局部区域；Window 自身仍负责 dim。聊天卡 source/target 同 Window，必须开启 `FrostedAnalysisView.capturing` 排除自身和全部同类卡。任何场景遇到 `SurfaceView/TextureView`、ROM RenderEffect 异常或 attach/size 不满足，直接使用该行的 CPU fallback。

## 7. 风险与缓解

1. **每张卡重复录制 decor 造成 UI 线程峰值。** 通过 `source.isDirty`、geometry dirty、单帧防重入、局部 clip 和默认 scale=1 控制；在装机前后记录 Choreographer 帧耗时，滚动 10 秒对比 CPU worker 方案。若明确超预算，只能按 0.5 scale 方案同步缩放 Node、uniform 和 draw，不得扩大采样区域。
2. **RuntimeShader/RenderEffect 在某些 GPU 驱动编译失败。** `Throwable`/`LinkageError`/`OutOfMemoryError` 全捕获；一次错误限频日志并切 CPU；`GLASS_GPU_RECORD_FAILED stage=effect` 必须带异常类型。API31/32 绝不构造 RuntimeShader。
3. **screen/window 坐标混用导致背景平移。** geometry 单测覆盖正偏移、负偏移、屏幕边缘裁剪和独立窗口；装机日志核对 `region`、`draw` 与菜单 screen 坐标；代码只允许成对使用 screen 或 window API。
4. **AGSL offset 符号/scale 错误导致折射边缘错位。** 单测锁定 `offset=(drawX,drawY)` 和 `refractionAmount<0`；用纯色四角和带明显边缘的测试背景在 API33 设备截图检查。
5. **Popup/方便窗口层级和 dim 叠加。** 删除所有 system blur flags/listener；保留 Drawer `FLAG_DIM_BEHIND + 0.32`，fullscreen 0；Popup 不添加 dim/blur。源码反向断言 `FLAG_BLUR_BEHIND`、`blurBehindRadius`、跨窗口 listener 全部消失。
6. **跨窗口录制一帧延迟。** pre-draw 只在 source dirty 时记录，首次使用 requestRecord；日志记录 READY/record time，验收时滚动和打开菜单观察最多一帧延迟。最后成功 Node 继续显示，避免黑闪。
7. **SurfaceView/TextureView 空白。** 文档和诊断明确这是 View.draw 限制；捕获失败保留 frost/tint，并用 CPU fallback 复核，不能把空白当成系统 blur 成功。
8. **JVM/源码字符串测试脆弱。** RenderNode 本体不在 JVM 实例化；把 region/policy/uniform 选择抽成纯函数测试。源码断言使用明确片段；所有 Kotlin `Regex("...")` 继续通过 ICU brace scan，新增 regex 不得有未转义字面 `{}`。
9. **代码清理残留。** 先 `rg` 再测试，必须清除生产和测试中的 `applyWindowBlur/currentWindowBlurEnabled/applyPopupWindowBlur/updatePopupBlurParams/FLAG_BLUR_BEHIND/setBackgroundBlurRadius/blurBehindRadius/add/removeCrossWindowBlurEnabledListener/MOMENTS_GLASS_SYSTEM_BLUR/GLASS_SYSTEM_BLUR`；保留 CPU `GlassBackdrop`、`LiveGlassBackdropBinding`、`GlassLensShader`，不能误删 fallback。
10. **电量与温升。** 对比 GPU 录制次数、RenderThread 时间、CPU worker 时间和电流；隐藏窗口停止 listeners/record，低内存沿用现有 `trimMemory` 清理 CPU snapshot，GPU close 时清理 effect 引用。

## 8. 测试计划

### 新增纯单测

新增 `app/src/test/java/dev/jev/wechatmood/glass/GpuGlassGeometryTest.kt` 和 `GpuGlassPolicyTest.kt`：

- region 公式：target/source 偏移为 `(100,200)`、bleed=24 时 region 为 `(76,176)-(targetRight+24,targetBottom+24)`；负坐标和 source 边缘裁剪后验证 `drawX=region.left-targetLeftInSource`、`drawY`，空交集/零尺寸返回 null。
- `scaleFactor=1` 与 `0.5` 的 node 尺寸、draw inverse scale、blur/lens radius 同步规则；禁止其他 scale 值。
- API 28/30 选择 CPU；31/32 选择 blur-only；33+ 选择 blur+lens；software/JVM 选择 CPU。
- uniforms 精确断言 `size=(targetW,targetH)`、`offset=(drawX,drawY)`、四个 radius、height 24dp、amount -24dp、depth 0；链选择断言 API33 调用 `createChainEffect(lens, blur)`，API31 不构造 lens。
- 只测纯函数和策略，不在 JVM 伪造真正 RenderNode/RenderThread；真正硬件效果留给设备验收。

### 现有测试逐一更新

- `GlassMaterialTest`：保留 CPU capture size/三遍 box/rim/内阴影断言；增加 GPU capability/常量和 `GpuGlassGeometry` 断言；原有 `setSystemBlurActive` 断言改为 `setGpuBackdrop`/CPU fallback。
- `GlassLensShaderTest`：继续断言 `GlassLensShader.SOURCE` 的 SDF、circleMap、vibrancy 1.5、API33 gate、负 `refractionAmount`；增加 GPU RuntimeShader effect 入口和 uniforms 断言，禁止复制第二份 SOURCE。
- `LiveBackdropPollerTest`：明确它只验证 CPU fallback 的 300ms/旧 120ms 兼容；增加 GPU 模式不启动 poller 的源码接线断言。
- `ReplyAppearanceWeatherWiringTest`：第 78 个 system blur 测试反转为“Drawer 不包含 `setBackgroundBlurRadius`、`FLAG_BLUR_BEHIND`、`isCrossWindowBlurEnabled`、`setBlurBehindRadius`、add/remove listener、`GLASS_SYSTEM_BLUR`”；断言 `GpuGlassBackdrop`、fallback 300L、普通 dim 0.32、fullscreen dim 0、`liquidLens=true` 和 PanelOpacity 流程仍存在。
- `MomentsMenuPresentationTest`：删除当前 232-279 对 `applyPopupWindowBlur`、`FLAG_BLUR_BEHIND`、`blurBehindRadius`、`MOMENTS_GLASS_SYSTEM_BLUR` 的正断言，改为反向断言这些字符串/方法不存在；正断言 `applyPopupBackdrop`、`LiquidGlass.gpuBackdrop`、`LiquidGlass.liveBackdrop(...150L)`、`.setBackdropExpected(true)`、`restoreNativePopupVisibility`、native hide/show 和 45%/lens。
- `MomentsGlassPaletteTest`：保留所有 palette、contrast、rim/frost 和 `.45f` 断言；删除 `WINDOW_BLUR_RADIUS_DP` 断言，新增 `LIVE_BACKDROP_INTERVAL_MS == 150L` 和 system blur token 不存在。
- `AnalysisCardSnapshotTest`、`AnalysisCardBackdropTest`：把 500ms/350ms 测试标记为 CPU fallback policy；增加 GPU mode 选择、`refreshBackdrop()` 立即 requestRecord、`capturing` 排除和 GPU failure 不清掉最后 CPU frame 的接线断言。
- `AnalysisCardSurfaceTest`、`AnalysisCardOpacityTest`、`AnalysisCardDrawingCacheTest`、`AnalysisCardCenterCropTest`、`AnalysisCardConsistencyTest`、`AnalysisCardConfigurationTest`、`AnalysisCardContentTest`、`AnalysisCardAnimationWiringTest`：保持 opacity/palette/文本/动画/center-crop 结果；增加“momentsSurface=true 不创建 GPU/不采样背景”与 chat GPU 不改变 content alpha 的反向断言。
- `ScrollIdleGateTest`：保持 350ms gate 的纯策略测试，并说明它只在 CPU fallback 调用；GPU 分支不得依赖 gate。
- `GlassIntegrationTest`：增加 `LiquidGlass.gpuBackdrop` 接线存在、API/软件 fallback 可读；不引入 Compose 或 miuix import。
- `RendererHarness.kt`：显式让 RenderView `isHardwareAccelerated=false`，验证 JVM 走 CPU/渐变替身而不会加载 RenderNode/RuntimeShader；不要为硬件 API 写虚假的 JVM RenderNode。
- `SettingsLayoutTest`、Panel/Card opacity tests：设置 UI 与默认值不变，只验证新增 GPU 不是一个用户可见开关。
- `IcuRegexCompatTest`：全量跑新增源码；任何新增正则字面量的 `{}` 必须转义或使用合法量词。

### 全量构建验收命令

手机链使用（实施方执行，本规划阶段不执行）：

```bash
ANDROID_HOME=/workspace/android-sdk \
ANDROID_SDK_ROOT=/workspace/android-sdk \
/workspace/tools/gradle-lock.sh <worktree> \
:app:testDebugUnitTest --offline --no-daemon \
-Pkotlin.compiler.execution.strategy=in-process

ANDROID_HOME=/workspace/android-sdk \
ANDROID_SDK_ROOT=/workspace/android-sdk \
/workspace/tools/gradle-lock.sh <worktree> \
:app:assembleDebug --offline --no-daemon \
-Pkotlin.compiler.execution.strategy=in-process
```

PC 端用同等 `./gradlew`/项目 wrapper 命令适配路径，必须保留 `--offline --no-daemon -Pkotlin.compiler.execution.strategy=in-process`。先跑受影响的 glass/hook unit tests，再跑全量 testDebugUnitTest 和 assembleDebug；不把 JVM 测试当成设备 GPU 验收替代品。构建结束检查没有 Gradle/测试后台进程残留，运行 `git diff --check`，最后由机主自行决定设备操作。

## 9. 分步实施顺序（供电脑端 Codex 执行）

### Step 1：GPU core + tests

- 文件：新增 `GpuGlassGeometry.kt`、`GpuGlassBackdrop.kt`；修改 `LiquidGlassDrawable.kt`、`LiquidGlassViews.kt`；保留/复用 `GlassLens.kt`；新增/更新 `GpuGlassGeometryTest`、`GpuGlassPolicyTest`、`GlassMaterialTest`、`GlassLensShaderTest`、`GlassIntegrationTest`。
- 独立验证：纯单测覆盖 region/draw/bleed/API/uniform/chain；源码 `rg` 确认没有新依赖；RenderNode 代码只在 API guard 内执行。
- 预期日志：硬件设备 `GLASS_GPU_READY api=31|33 ...`；软件/JVM `GLASS_GPU_FALLBACK reason=software`。

### Step 2：Reply Drawer 接入并移除 system blur

- 文件：`ReplyDrawerView.kt`、`ReplyDrawerController.kt`、`ReplyAppearanceWeatherWiringTest.kt`、必要的 `GlassMaterialTest`。
- 独立验证：Drawer 普通 dim=0.32、fullscreen dim=0；无 system blur token；API31+ GPU、API28/软件 CPU 300ms；打开/关闭/全屏切换无黑帧。
- 预期日志：`GLASS_GPU_READY`、`GLASS_GPU_FALLBACK reason=api31-|software|effect-error`；不再出现 `GLASS_SYSTEM_BLUR`。

### Step 3：Moments popup 接入并修复整屏模糊

- 文件：`MomentsActionCard.kt`、`MomentsMenuPopup.kt`、`MomentsMenuGlassDrawable.kt`（只需适配 GPU Drawable callback）、`MomentsGlassPalette.kt`、`MomentsMenuPresentationTest.kt`、`MomentsGlassPaletteTest.kt`。
- 独立验证：源码无 `applyPopupWindowBlur/updatePopupBlurParams/FLAG_BLUR_BEHIND/blurBehindRadius/popupSystemBlur*`；菜单仅圆角局部模糊，整屏清晰；复用/resize/关闭清理；native hide/show 与 watchdog 全通过。
- 预期日志：`MOMENTS_GLASS_GPU mode=gpu ...` 或 `mode=cpu reason=...`，保留 `MOMENTS_NATIVE_HIDDEN/SHOWN`、`MOMENTS_GLASS_APPLIED`；不再出现 `MOMENTS_GLASS_SYSTEM_BLUR enabled=true radiusPx=82`。

### Step 4：Analysis cards 接入

- 文件：`FrostedAnalysisView.kt`、`AnalysisCardBackdropCapture.kt`、`AnalysisCardRefreshState.kt`、`AnalysisCardBackdrop.kt`（若只需新增 GPU mapping helper）、全部 AnalysisCard*Test、`ScrollIdleGateTest`、`RendererHarness.kt`。
- 独立验证：API31+ chat card 走 GPU、source pre-draw dirty 录制并排除全部卡；GPU 不启动 500ms worker；CPU fallback 继续 500/350；`momentsSurface=true` 不变；detach/trim/refresh 正确。
- 预期日志：`ANALYSIS_CARD_GPU mode=gpu ...`；旧机或软件 `ANALYSIS_CARD_GPU mode=cpu reason=...` 加现有 `ANALYSIS_CARD_BACKDROP`。

### Step 5：清理、全量回归和设备日志核对

- 全仓 `rg` 清除 system blur 方法/字段/日志/测试正断言；保留 CPU fallback 与 AGSL；运行 ICU regex 检查、所有相关 unit tests、完整 testDebugUnitTest、assembleDebug 和 `git diff --check`。
- 设备验收由机主决定，实施方只提供 APK/日志结果，不 force-stop/kill Eta，不要求机主重启。核对 mood.log 不出现 `MOMENTS_GLASS_SYSTEM_BLUR`/`GLASS_SYSTEM_BLUR`，出现 GPU READY/FALLBACK 的明确 reason，并拍摄 API31/33、软件或旧机、Drawer/Popup/分析卡三组结果。
- 建议最终功能提交信息：`feat: 3.2.0 (216) p107 native RenderNode liquid glass`。若实施方把改动拆成纯修复提交，按 `tools/bump-version.ps1 -Part patch` 递增 3.1.x；推荐把完整 GPU 后端作为 minor batch，最后按项目规则将 `version.properties` 升到 3.2.0/216，再与对应改动同一提交。规划阶段不改版本。
- PC 端同步/推送流程：先在干净 PC clone 中 `git fetch fork p107-plan`，`git switch p107-plan`，确认 `git status --short` 后用 `git pull --ff-only fork p107-plan` 获取最新分支；实施完成、测试和版本 guard 通过后才可 `git push fork p107-plan`。本任务不 push；若手机端未来有新提交，PC 端再次 `git fetch fork p107-plan` 后只允许 fast-forward 合并。

## 10. 明确“做 / 不做”清单与未决问题

### 做

- 做 `GpuGlassBackdrop` RenderNode 录制、局部 region/bleed 计算、API31 blur、API33 RuntimeShader lens+vibrancy、dirty pre-draw 刷新、visibility/attach/VTO 替换处理、限频诊断日志。
- 做三处接入：Reply Drawer、Moments Like/Comment PopupWindow、聊天 `FrostedAnalysisView`；把 system blur 彻底移除。
- 保留 `GlassLensShader.SOURCE`、`GlassBackdrop` CPU snapshot/blur、`LiveGlassBackdropBinding` 和 CPU fallback cadence；保留 p106 的 45% Moments tint、liquid lens、frost/rim/inner shadow、native menu 首绘门。
- 保留 `GlassScene` 和其他静态 App 页面现有实现，不扩散 GPU 改造范围。
- 用纯几何/policy 单测覆盖 region、drawX/drawY、bleed clipping、API branch、uniform 和 effect chain；用源码反向断言清除系统 blur 字符串。

### 不做

- 不全面 Compose 化，不添加 miuix/Compose 依赖。
- 不删除 CPU fallback，不把 API28–30、软件 Canvas、JVM 当作 GPU 目标。
- 不改业务功能、用户设置、PanelOpacity/CardOpacity 默认值、palette、文案、日志之外的行为。
- 不移植 WeKit 姿态高光、动态倾斜、动画、chromatic dispersion；不把 4dp 的 WeKit FloatingBottomBar 默认 blur 偷换成项目拍板的 8dp。
- 不对 `SurfaceView/TextureView` 做不可行的 View.draw 伪支持。
- 不保留系统窗口 blur 的兼容开关或“仅日志”路径；`FLAG_BLUR_BEHIND`、`setBackgroundBlurRadius`、`blurBehindRadius`、cross-window listener 和对应日志必须清干净。

### 未决问题（必须在实施/设备验收中给出结论）

1. 目标 ROM 的 `RenderEffect.createChainEffect(lens, blur)` 实际视觉顺序是否与 API 文档一致；由 API33 实机边缘图和 shader chain 单测确认，不能凭 JVM 推断。
2. PopupWindow/Detail overlay 在微信 8.0.78 的所有入口是否始终是独立 Window；由 `windowToken` 日志确认，若同窗则启用 target exclusion，不允许递归采样。
3. 多张分析卡同时 dirty 时每帧 RenderNode 录制是否满足帧预算；以真实 RecyclerView 滚动帧时间决定是否启用 0.5 scale，启用时必须按本文件同步尺寸和 uniforms。
4. 含 SurfaceView/TextureView 的微信页面在 View.draw 录制中是否为空；将结果写入设备验收记录，保持 frost/tint fallback。
5. 某些 API31/32 GPU 是否拒绝 AGSL 之前的 RenderEffect blur；按 `GLASS_GPU_RECORD_FAILED` reason 统计，blur 失败即 CPU fallback，不能重新引入系统窗口 blur。

p107-plan DONE
