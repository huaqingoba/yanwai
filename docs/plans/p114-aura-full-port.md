# p114：AuraPlayer 液态玻璃完整移植审计（p115 更正与实施记录）

原审计基线：9840b2e（p113，言外 3.4.2 / 222），2026-12-23。p114 把 `dl3.a()` 的 ordinal 分支读反，误把 HyperOS 悬浮栏值写成 `liquid_glass`。本次 p115 先用 smali 与 JADX 调用链复核，再按实际 Liquid Glass 导航栏公式改正文档和运行代码。Aura 源文件在 `/workspace/aura-jadx/sources/defpackage/`，只读 smali 证据在 `/workspace/aura-smali/smali/`；言外路径相对仓库根目录。

## 更正记录（p115）

- `dl3.smali:a(Lgl3;)` 的 ordinal 0（`LIQUID_GLASS`）进入默认构造分支，掩码 `0xff` 令 blur/opacity/refraction/thickness/highlight/selection/press 均为 100，dispersion 为 nullable `null`。`ho0.j()` 对 Liquid 将 null 解析为开启色散。因此 Liquid 默认是 `100/100/100/100/100/null→on/100/100`，绝非零折射。
- ordinal 2 才是 HyperOS 悬浮栏：`244/42/0/0/160/false/selection169/press100`；ordinal 3 是 HarmonyOS 悬浮栏：`160/110/61/140/155/true/selection100/press100`。
- 液态玻璃导航栏的可见设置项在 `k25.java` 以 `liquid_glass` 列出；`mk2.c()` 的 style 分支调用 `ho0.j(style, yk3, dark, colorMode)` 生成 `jn1`，再由 `v02` 组合 ColorMatrix、blur 与 lens。`q02` 是 `r46.j()` 的另一条普通材质路径，不是此 Liquid 导航 style 分支。
- Liquid 正常材质分支基数为 blur `3dp`、height `24dp`、amount `24dp`、depth `0`、chromatic aberration `1`、highlight base `1.0`（`ny1.e.c`）、surface alpha base `0.40`。p113 原先的 blur `8dp` 和 amount `32dp` 均不匹配。

## 结论先行

此前 p114 将 liquid_glass 当成零折射 profile，因而把实际落差判断错了。Liquid 默认材质本来就有完整折射与色散；言外 p113 七点采样已有数量基础，但基准数值、链内 ColorMatrix、CPU lens 和独立 wash/highlight 分层仍需校正：

1. Liquid profile 是全 100 + dispersion null→true；HyperOS/Harmony 的 profile 数值不同。言外采用固定 Liquid 基准，不引入 profile UI。
2. Liquid 正常路径为 `3/24/24dp`（blur/height/amount），`depth=0`、色散开启；`q02` 的 1.333/4.32/5.22/16dp 和 16/32dp 是另一条带 flags 的通用材质路径，不能反套 Liquid 的 `jn1`。
3. Aura 的 lens 只做 SDF 折射和七点色散。固定 ColorMatrix 在 blur 前；高光、阴影和颜色 wash 在 lens 外独立绘制。透明度不属于 lens uniform。
4. p115 对 CPU 路径增加相同 SDF/七点算法与预先 ColorMatrix；CPU 三轮 box blur 以 sigma 方差对齐 3dp native blur，但滤波器和像素精度仍不等同 Android RenderEffect。

本记录固定对齐用户实际选择的 `liquid_glass`。p115 不把 q02 的压力逻辑误说成 Liquid `jn1` 自带能力：Liquid 的 `ho0.j()` spec 没有 pressure 参数；言外保留的“按压折射增强”控件按要求采用 q02 的同式乘数，并将其应用到 height 与 amount。

## 证据和解读规则

- 混淆类名：yk3是NavigationMaterial数据类，gl3是样式enum，el3是SharedPreferences/State管理器，zi2.t是RuntimeShader/RenderEffect builder。
- Aura保存三个profile：el3.java:17-47遍历dl3.a并写blur/opacity/refraction/thickness/highlight/dispersion/selectionOpacity/pressBoost。profile源值在dl3.java:8-21；初始化在AuraApplication.java:492-535。
- zi2.java:1968-2039是公式主证据；q02补足caller。aw1.c JADX反编译失败处使用aura-smali/smali/aw1.smali:1754-3208，不把UnsupportedOperationException当运行行为。
- 未找到固定数值即标未找到；不可用言外布局尺寸反推Aura值。

## 1. AuraPlayer液态玻璃完整技术清单

### 1.1 材质模型、profile、默认值和范围

#### yk3字段及归一化

证据：Aura yk3.java:5-17,50-60,79-101；el3.java:22-42。

| 字段 | 语义 | 有界范围 | 构造器缺省 | 用途 |
|---|---|---:|---:|---|
| a | blur | 0..300 | 100 | q02/hv1乘blur基准；不是直接sigma |
| b | opacity | 0..250 | 100 | yk3.a(float)=clamp(f*b/100,0,1) |
| c | refraction | 0..200 | 100 | 折射位移基准百分比 |
| d | thickness | 0..200 | 100 | 折射带高度基准百分比 |
| e | highlight | 0..200 | 100 | yk3.c(float)=clamp(f*e/100,0,1)；是Compose highlight比例，不等于lens shader highlight uniform |
| f | dispersion nullable Boolean | null/true/false | null | null时由样式fallback；true才写chromaticAberration=1 |
| g | selectionOpacity | 0..300 | 169（synthetic default） | 选中指示/胶囊alpha百分比 |
| h | pressBoost | 0..200 | 100 | 按下时同时放大折射高度和位移 |

yk3.d()分别钳制a,b,c,d,e,g,h为0..300、0..250、0..200、0..200、0..200、0..300、0..200，并保留dispersion。synthetic constructor缺省五个基础量100、dispersion null、selection169、press100。

#### 三个可编辑profile初始值

证据：Aura gl3.java:18-24、dl3.java:8-21、AuraApplication.java:508-529。dl3.a只包含HYPER_OS_FLOATING、HARMONY_OS_FLOATING、LIQUID_GLASS。

| Aura profile | blur | opacity | refraction | thickness | highlight | dispersion 原值 | selectionOpacity | pressBoost | 结论 |
|---|---:|---:|---:|---:|---:|---|---:|---:|---|
| liquid_glass（ordinal 0） | 100 | 100 | 100 | 100 | 100 | null → `ho0.j` fallback true | 100 | 100 | 全部合成默认；正常材质分支有折射、色散 |
| harmony_os_floating（ordinal 3） | 160 | 110 | 61 | 140 | 155 | true | 100 | 100 | explicit `0xc0` mask，selection合成默认100 |
| hyper_os_floating（ordinal 2） | 244 | 42 | 0 | 0 | 160 | false | 169 | 100 | explicit `0x80` mask，selection保持synthetic default169 |

证据：`dl3.smali:a(Lgl3;)` 中 ordinal 2 构造参数 `0xf4,0x2a,0,0,0xa0,FALSE,mask0x80`；ordinal 3 是 `0xa0,0x6e,0x3d,0x8c,0x9b,TRUE,mask0xc0`；其余分支传五个0、null、mask `0xff`。`yk3.java` synthetic constructor / `yk3.smali` 对 mask bit 0..5 的默认值依次是 100/100/100/100/100/null，selection 在 bit64 未置位时169、置位时100，press始终100。Harmony原始 selection 由 mask 直接确认100，不再保留 p114 的未恢复说法。

#### 所有已找到设置项

证据：Aura zk3.java:67-98,99-166,167-190,233-308；uv2.java:35-62,91-190；dl3.java:12。

| Preference/UI key | 中文标题 | 范围 | profile | 对应字段 |
|---|---|---|---|---|
| nav_material_blur / JSON blur | 模糊度 | 0..300 | 三种 | a |
| nav_material_opacity / JSON opacity | 背景不透明度 | 0..250 | 三种 | b |
| nav_material_refraction / JSON refraction | 折射强度 | 0..200 | 三种 | c |
| nav_material_thickness / JSON thickness | 折射厚度 | 0..200 | 三种 | d |
| nav_material_highlight / JSON highlight | 高光强度 | 0..200 | 三种 | e |
| nav_material_selection / JSON selectionOpacity | 选中胶囊不透明度 | 0..300 | hyper_os_floating | g |
| nav_material_press / JSON pressBoost | 按压折射增强 | 0..200 | 非selection专用分支 | h |
| nav_material_dispersion / JSON dispersion | 色散 | Boolean | 三种；null时Liquid UI fallback true、其余false | f |
| nav_material_parameters | 参数调整 | 展开标题 | 三种 | advanced group |
| nav_material_reset | 恢复默认参数 | action | 当前profile | dl3.a(profile) |
| local_banner_glass_corner | 圆角大小 | -64..96 | 独立banner设置 | 不属yk3，不是全局lens半径 |

zk3中各pi2.j传入max可见，最小为默认0。dispersion nullable编辑fallback是bool!=null ? bool : profile==LIQUID_GLASS（zk3.java:294-296），三个profile初始值另有显式true/false。uv2.java:35-62另有同名blur快捷组件，qr.d=(8,120,step1)，展示dp且含36.0f UI参数；这是不同UI route，caller映射未完全恢复，不可误作yk3.a范围。

### 1.2 参数应用公式与实际导航调用路径

#### Liquid Glass 导航栏：`ho0.j` → `jn1` → `v02`

证据：`k25.java:89` 的 style id 列表含 `liquid_glass`；`mk2.java:1197` 对 style 调 `ho0.j(str,yk3,dark,colorMode)`；`mk2.java:1276` 建 `v02` 并交给 `fu5.M`；`v02.java` 将 `jn1.a/b/c/d/e` 交给 `wc2.p` 与 `zi2.t`。底栏用的是 style spec 路径，而不是 `q02`。

在正常非 Color 特殊分支（`colorMode=false`）中，`liquid_glass` 默认的 `jn1` 为：

    blurRadiusDp = u13.U(yk3.a, "liquid_glass") = 3.0 * yk3.a / 100
    refractionHeightDp = 24 * yk3.thickness / 100
    refractionAmountDp = 24 * yk3.refraction / 100
    depthEffect = false                         // jn1.d = !isLiquid
    chromaticAberration = true                  // null dispersion falls back to isLiquid
    highlightAlpha = clamp(1.0 * yk3.highlight / 100, 0, 1)
    surfaceAlpha = clamp(0.40 * yk3.opacity / 100, 0, 1)

因此 100 默认时是 blur `3dp`、height `24dp`、amount `24dp`、depth `0`、chroma `1`、highlight alpha `1.0`、surface alpha `.40`。`ny1.e.c` 的构造实参是 `1.0f`，由 `yk3.c(f)` 按 highlight 百分比缩放并 clamp。`v02.b()` 乘 density 一次后调用 `zi2.t(height,amount,depth,chroma)`；`zi2.t` 将 amount 写成负 uniform。

`ho0.j` 的第四个 boolean `z2` 是调用点从 `qt1.k(ho0.e) == te.j` 得到的 Color UI mode，不是“透明背景”标志。`z2=true` 时 blur 固定为 `14dp`、amount 为0、highlight base `.78`、surface base `.58`，并且 `zi2.t` 因 amount 为0不建 lens；这是一个无几何折射的颜色模式特殊分支。正常 Liquid 导航调用是 `z2=false`。第三个参数 `z` 是 palette dark 判断，影响非 Liquid profile 的基础 alpha，不是 press。

#### `q02`：另一个普通材质/交互渲染器

证据：`q02.java:12-42`，由 `r46.j()` 创建；它带 z/z2/z3 variant 与 touchProgress，不能据此把 Liquid `jn1` 路径写成 q02。令 `ρ=db1.i`：

    blurBaseDp = z ? 16 : (z2 ? 1.3333334 : (z3 ? 0.29*18 : 0.24*18))
    blurRadiusPx = ρ * blurBaseDp * yk3.blur / 100
    P = z3 ? 1 + touchProgress*0.3*yk3.pressBoost/100 : 1
    heightPx = ρ * (z2 ? 24 : 16) * P * yk3.thickness / 100
    amountPx = z ? 0 : ρ * (z2 ? 24 : 32) * P * yk3.refraction / 100
    amount uniform = -amountPx; depth uniform = !z2 ? 1 : 0

| q02 flags | blur base | height base | amount base | depth |
|---|---:|---:|---:|---:|
| z=true | 16dp | 16dp | 0 | 1 unless z2；amount=0时整条 lens 不建 |
| z=false,z2=true | 1.3333334dp | 24dp | 24dp | 0 |
| z=false,z2=false,z3=true | 5.22dp | 16dp | 32dp | 1 |
| all other false | 4.32dp | 16dp | 32dp | 1 |

q02 的 press 公式确实同时乘 height 和 amount；Liquid `ho0.j`/`jn1` 没有 progress 输入。p115 保留言外现有按压控件，并按同一个 `P` 乘两项，作为产品控制映射而不冒称 `jn1` 源码自带 press。

`hv1.java:27-41` 是另一个 animated path：height/amount 都用16dp基数且depth false；`o.java:398-408` case26 是动画专用10dp/14dp参数，均不替代 Liquid `ho0.j` 的24/24默认值。

#### padding、offset、radius和单位

- db1字段：尺寸k、尺度i、effect padding m、chain n（Aura db1.java:5-13,20-29）。
- wc2.p追加q20 blur；已有effect时更新m=max(m,r)。q02先调用ik0.a建立matrix effect，所以blur附加时chain非空，m至少记录本次blur radius。zi2.t在设置uniform前先执行m=max(m-refractionHeightPx,0)（zi2.java:1974-1980），然后写offset=(-m,-m)（zi2.java:2021-22）。因此单一q02路径完整公式为mAfter=max(max(mBefore,blurRadiusPx)-refractionHeightPx,0)；本次q02无先存padding时是max(blurRadiusPx-refractionHeightPx,0)。shader centeredCoord=(coord+offset)-size/2。
- size取当前db1.k；padding是blur effect outset扣除lens height后的剩余量，不是固定24dp。q02 blur radius影响m，lens thickness通过refractionHeight间接扣减padding。
- zi2.t接受s90统一圆角min(width,height)/2及zr4四角shape（layout direction选择后各角clamp至half min size），其他shape拒绝。
- q02/v02都将dp基准乘ρ一次；RenderNode scale=s时所有尺寸/偏移/radius/height/amount/blur一起乘s。言外捕获的 source-region bleed 是独立采样边界；p115按最大折射位移加blur动态扩展，shader offset 用捕获区域到目标的坐标变换，不能拿固定24dp bleed冒充 Aura 的effect padding。

### 1.3 Aura AGSL和色散

证据：Aura zi2.java:2018-2029内嵌Refraction/RefractionWithDispersion。两者共享radiusAt、sdRoundedRect、gradSdRoundedRect、circleMap。Aura dispersion program核心逻辑逐句如下，helper源代码见zi2.java同处：

    uniform shader content;
    uniform float2 size, offset;
    uniform float4 cornerRadii;
    uniform float refractionHeight, refractionAmount, depthEffect, chromaticAberration;
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) return content.eval(coord);
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius)
        + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration
        * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    red    eval(refractedCoord + dispersedCoord)                 => R/3.5, A/7
    orange eval(refractedCoord + dispersedCoord*(2/3))           => R/3.5, G/7, A/7
    yellow eval(refractedCoord + dispersedCoord*(1/3))           => R/3.5, G/3.5, A/7
    green  eval(refractedCoord)                                   => G/3.5, A/7
    cyan   eval(refractedCoord - dispersedCoord*(1/3))           => G/3.5, B/3, A/7
    blue   eval(refractedCoord - dispersedCoord*(2/3))           => B/3, A/7
    purple eval(refractedCoord - dispersedCoord)                  => R/7, B/3, A/7

Exact points:
1. radiusAt uses coord, not centeredCoord; asymmetric four-radius case differs.
2. circleMap=1-sqrt(1-x*x), no max clamp. Interior early-return then sd=min(sd,0), so only near-edge band bends.
3. normal=normalize(gradSD + depthEffect*normalize(centeredCoord)); depth is caller branch, not slider.
4. q02 gives positive f2; zi2.t sets uniform refractionAmount=-f2; shader adds d*grad. Preserve sign.
5. Exactly seven evals and channel weights above; dispersion off uses separate one-eval Refraction.
6. Aura lens has no explicit content.eval bounds clamp. Blur child is TileMode.CLAMP (q20.java:20-30). Bent sample bounds are left to layer/effect bounds.言外 blur CLAMP does not clamp AGSL samples.
7. Aura lens has no transparency/highlightStrength/vibrant/full-face mix. Those are言外 p113 additions.

### 1.4 Effect order and blur implementations

q02 和 Liquid style 的 v02 都先调用 ik0.a，再追加 wc2.p blur，最后调用 zi2.t lens。ColorFilter wraps previous chain; blur wraps color filter; zi2.t calls createChainEffect(lensEffect,oldEffect), so outer lens receives inner blur:

    raw content → fixed ColorMatrix → native Gaussian blur → lens → rounded clip

ml2.t0.java:5885-5898 and ll2.p.java:3797-3805 prove new effect is outer.言外 GpuGlassBackdrop.kt and preview now use lens outside blur outside ColorMatrix.

Blur algorithm distinctions:
- q02 ordinary blur is q20 native RenderEffect equal x/y radii; no custom weights/downscale.
- dq1.java:243-420 is separate progressive Gaussian graphics layer. It downsamples by scale=1<<d0 and builds horizontal then vertical shaders. in_blurOffset contains x-only or y-only fractional offsets; in_blurWeight contains normalized symmetric Gaussian weights; in_maxCoord=(w-.5,h-.5).
- r20.b (r20.java:46-103) generates 14 discrete one-sided Gaussian values exp(-.5*i*i/variance), normalizes them, pair-merges to at most seven fractional offsets/weights, derives center weight and clears invalid weights.
- t25.java:15-27,65-77 clamps samples to [.5,maxCoord], sums child.eval(xy±offset)*weight, then unpremultiplies RGB if alpha>.0039. dq1 composes horizontal/vertical through ll2.p.
- fb1.G1/A1 has separate 2×/4×/16× downsample stages; 2× samples ±.25 and averages; 4× samples ±.75. Not q02 glass.
- Aura main material is native Gaussian;言外 CPU triple-box is not pixel-equivalent. Only port dq1 if target caller is proven to use it.

### 1.5 Matrix、highlight、shadow、tint、noise

Fixed ColorMatrix: Aura ik0.java:8-28 applies this 4×5 matrix before blur/lens:

    [ 1.3935, -0.3575, -0.0360, 0, 0 ]
    [-0.1065,  1.1425, -0.0360, 0, 0 ]
    [-0.1065, -0.3575,  1.4640, 0, 0 ]
    [ 0,       0,       0,      1, 0 ]

This is not言外 luma-mix saturation1.5.

Independent highlight:
- Base ny1.e: width=.5dp, blurRadius=.25dp, alpha1, style ry1.b (ny1.java:5-33,60-65; ry1.java:13-28).
- py1.java:17-62 converts width/blur to px, caps width at half min dimension, gets shape corner radii, uses BlurMaskFilter NORMAL and draws shader.
- sy1.java:16-28: rounded SDF gradient, normal=(cos(angle),sin(angle)), d=dot(grad,normal), intensity=pow(abs(d),falloff), returns color*intensity. Caller sets angle=.7853982 (45°), falloff1, blend id12=Plus (e70.java:354-356).
- qy1.java:17-28 Ambient shader makes one-sided light with step(0,d), profile intensity.38.
- v25 default shadow: radius24dp, y offset4dp, black alpha.1, SrcOver3 (v25.java:13-17,59-65; zu.java:108-112).
- Separate edge shader r20.b: roundedBox SDF, smoothstep stroke mask, getNormal using innerBlurRadius fields, directional light terms dot(normal,lightDir)^2*intensity and alpha mask. Not lens source.

Tint:
- yk3 opacity field b is alpha multiplier via yk3.a(f); RGB comes from theme/style.
- r46.j smali 22883-23094 shows liquid profile highlight base ny1.e.c; HyperOS/Harmony choose .96/.78 style values then scale via yk3.c. Not one white full-face overlay.
- Harmony selection yv1.java:350-362 applies yk3.g/100 clamped to theme color; zu1.java:19-26 has separate low-alpha black .1 plus white .03*progress.
- No universal containerColor or fixed Aura vertical white gradient found; theme/style and caller supply color.

Noise:
fb1.java:114-134 NoiseDither hashes coordinate dot products, fract(sin(d)*[43734.5453,43745.5453,43767.5453])-.5 times noise_coeff, adds pairwise channel noise. Only progressive layer when cb1.p>0; dq1.java:418-420 sets .004. Not q02 lens noise. ml2.t0 is generic wrapper. pa3.java:15-69 is MediaSession custom command, no glass found.

### 1.6 Interaction和navigation geometry

- `q02` 交互路：`P=1+touchProgress*0.3*pressBoost/100`，height 和 amount 同乘 P。progress1 时 press100→1.3×、press200→1.6×。Aura Compose 给连续 progress；该 animation timing没有从这些调用点恢复。
- Liquid 导航实际的 `ho0.j`/`jn1` spec 没有 press progress；p115 对言外原有“按压折射增强”控件沿用上述 P 公式，并以0→1触摸动画乘 height/amount，属于产品控制接入，不是Liquid spec原始字段。
- `v02` 只转换 `jn1` 的dp值并附加 effect；它本身没有 press 分支。
- hv1 and o case26 are separate animated paths as listed above.
- Radius comes from actual Compose shape; db1.m is max blur outset and offset=-m. No universal24dp glass padding.
- Selection dz0 owns selected index/animation and clamps to item range. aw1.c JADX failed; smali aw1.smali:2386-2469 constructs dz0 with animation parameter1.3928572f; yv1.java:70-218,249-362 wires selection. No universal fixed pill dimensions recovered.
- Main wrapper has a56dp*scale extent in yv1.java:362; not proof of universal 56dp navbar height.言外 pill values are app-specific.
- local_banner_glass_corner range -64..96 is independent banner setting.


## 2. p115 后的言外实现对照

源码与单测验证了公式/层序和 fallback；Android 真机像素观感仍未在本任务中测试。Aura style 选择与言外统一材质控件不是同一产品设置，因此这里只对齐 Liquid 基准，不声称 Aura UI/布局逐像素相同。

| Aura Liquid 行为 | p113 实现 | p115 实现与证据 |
|---|---|---|
| profile默认 100/100/100/100/100/null→on | 数值100、dispersion true，但把它称作合并 profile | 默认仍对齐100全默认、色散true；固定Liquid基准，不新增profile UI |
| `ho0.j` blur `3dp` | `8dp × blur/100` | `3dp × blur/100`；GPU radius直接传RenderEffect，CPU三轮box按sigma²=r(r+1)近似 |
| height/amount `24dp/24dp` | `24dp/32dp` | `24dp × thickness/100` 与 `24dp × refraction/100`，均乘density |
| press q02 `P=1+progress*.3*press/100` 同乘两项 | bool状态，amount加press值，height不变 | 连续进度0→1；同乘height/amount。Liquid `jn1`本身无press字段，属控件映射 |
| depth/chroma | depth0；默认chroma1 | depth0；dispersion bool决定0/1，默认1 |
| 4×5 fixed ColorMatrix → blur → lens | lens内luma/saturation mix，外层blur | Aura矩阵在blur之前；GPU RenderEffect链为 matrix→blur→lens，CPU capture先变换像素再blur |
| lens为SDF/折射/七点色散 | 额外surface mix、vibrancy、高光、transparency uniforms | 删除lens额外uniform与全脸mix；含 Aura edge early-return、radiusAt(coord)、circleMap、normal及七点权重 |
| highlight base1.0×yk3.highlight/100 clamp | shader内pow(edge,1.6)全脸高光 | 独立GlassEdges highlight alpha，`clamp(highlight/100,0,1)`；阴影单独保留 |
| surface alpha Liquid基数.40×opacity/100 | 表面各自tint alpha；底栏基数.92 | 底栏基数.40×opacity/100，产品下限.62；各表面wash独立，产品色值保留 |
| transparency不在lens shader | 整面采样与折射结果mix | 只乘post-lens wash alpha，不改折射采样 |
| blur outset `max(max(m,blur)-height,0)` | 固定24dp抓图bleed被当成坐标margin | 记录Aura effect-padding公式；抓图bleed独立且覆盖amount+blur；shader offset为捕获区到目标的真实坐标变换 |
| 设备适配：API33 AGSL、旧版本受限 | API33 lens，旧版本只有blur | API33 AGSL；API31+ CPU fallback执行相同SDF七采样；CPU blur仍是可见标注的滤波近似 |
| cache随状态变化 | GPU uniform/Drawable cache | uniform含height/amount/chroma/density；CPU lens key含source、area、size、radius、material、density、press；blur变更刷新 |
| preview | 独立结果 | 预览共享公式/ColorMatrix/链顺序，CPU与GPU都调用同一lens实现 |
| navigation geometry | Aura item bounds驱动 | 言外原有bar和indicator布局保留；材质统一，按压进度有入/出动画 |

### 2.1 复核中纠正的原审计错误

1. 把 ordinal 2 的 HyperOS profile 当成 liquid_glass；Liquid 是 ordinal 0、mask `0xff`，折射/厚度都是100。
2. 把 Liquid dispersion 写成 false；`ho0.j` 的 nullable fallback 对 Liquid 为 true。
3. 把 Liquid blur写成8dp、amount写成32dp；Liquid `jn1` 的实际基数为3dp和24/24dp。
4. 把 `q02` 的flags/pressure套到Liquid style路径；Liquid导航由 `ho0.j`/`v02`消费 `jn1`，q02属于另一调用路径。言外 press控件按用户要求保留同式公式并明确为控件映射。
5. 把 vibrancy/highlight/transparency放在lens里；p115分离ColorMatrix、wash和独立highlight层，避免遮掉色散。
6. 把24dp capture bleed当 Aura effect padding；p115分别计算Aura padding和为了位移采样所需的抓图边界。
7. Tint alpha为0时 lens不能被Drawable提前return；p115 的Liquid lens仍继续画，透明度只改变wash。
8. CPU analysis/preview路径以前没有折射；p115 加CPU SDF与七点色散，并在blur前应用固定矩阵，滤波精度差异继续注明。
9. Aura指示器几何由真实child bounds决定；言外原有导航布局数值是产品布局，不伪称Aura通用尺寸。
10. 静态源码测试不替代Android设备观感验收；本轮按要求未安装APK或操作设备。

## 3. p115 已实施内容

### 参数转换与用户控件

GlassMaterialSettings.kt 保留原产品控件/偏好名和页面结构；Liquid 基准保持 blur、opacity、refraction、thickness、highlight、press 为100、dispersion true。换算为：

    blurSigmaDp = 3 * blur / 100
    refractionHeightPx = 24 * density * thickness / 100 * P
    refractionAmountPx = 24 * density * refraction / 100 * P
    P = 1 + clamp(progress, 0, 1) * 0.3 * press / 100
    highlightAlpha = clamp(highlight / 100, 0, 1)
    Liquid surface alpha base = clamp(0.40 * backgroundOpacity / 100, 0, 1)

GPU RenderEffect 的 radius 直接采用 3dp*density*blur/100。CPU 三轮 box 模糊按 sigma²=r(r+1) 将同一3dp sigma换成各纹理分辨率的整数半径，因采样核不同只保证近似。底栏保留产品 0.62 最低surface-alpha门槛；通透度再独立调整颜色wash alpha。

底栏按压有入/出动画进度，传到同一转换函数；GPU cache在progress改变时只更新uniform。CPU lens缓存键同时包含进度、材质、输入bitmap、面积、尺寸、圆角与density。preview共用同一转换和lens，实现参数拖动即时刷新。

### Lens、颜色矩阵与渲染顺序

Aura GlassLensShader.SOURCE 只含 content/size/offset/cornerRadii/refractionHeight/refractionAmount/depthEffect/chromaticAberration，使用Aura SDF、radiusAt(coord)、edge early-return、circleMap、normal和七点色散。chromaticAberration<=0 时走单样本无色散路径。透明度、高光、vibrancy和整面surface mix都不进入lens shader。

AuraColorMatrix.kt 复刻 ik0 的20个系数。GPU 链为 ColorMatrix→blur→lens，blur TileMode.CLAMP；CPU在ARGB输入上先应用同一矩阵，再做blur与SDF lens。CPU lens执行相同几何/七点通道权重，API<33的底栏、抽屉、popup和preview走CPU抓图路径，分析卡继续共享root抓图并规避ancestor RenderNode cycle。

Drawable与preview将背景色作为lens之后的独立wash，alpha只由surface alpha、背景不透明度、通透度控制；tintAlpha==0 不再阻止Liquid lens。高光移到独立边缘绘制层并使用clamp(highlight/100,0,1)；内阴影独立保留，不再由高光强度调制全脸。底栏的产品surface alpha基数改为.40，保留.62的产品下限。底栏72dp/圆角34dp和选中胶囊的产品布局不变。

### Padding、offset与测试

Aura effect padding纯函数实现为 max(max(existingPadding, blurRadiusPx)-refractionHeightPx,0)。捕获source region需要另一种margin：p115按最大press progress计算，保证至少覆盖折射位移加blur；shader offset仍根据真实capture region到目标的局部坐标换算。这样不会把固定24dp的旧capture bleed错当成Aura effect padding，边界裁切时仍受可见source范围限制。

测试更新涵盖默认换算、progress同乘height/amount、padding与capture bleed、七个采样点和权重、无额外uniform、ColorMatrix系数/链内层、transparency不进入lens、CPU cache字段、preview与bottom-nav映射、Tint alpha为0仍绘lens及UI文字。全量离线测试和Debug构建结果记录在 p115 报告中；本任务没有安装APK或运行设备UI测试。

## 4. 剩余差异与边界

| 能力 | p115处理 | 仍存在的限制 |
|---|---|---|
| SDF折射与七点色散 | GPU/CPU共用几何公式与channel weights | CPU双线性bitmap采样与AGSL/RenderEffect的色彩空间、采样精度可能不同 |
| Gaussian blur | GPU使用Android RenderEffect；CPU用三轮box variance近似 | CPU不是native Gaussian的逐像素等价实现 |
| fixed ColorMatrix | GPU链内ColorFilter，CPU输入像素矩阵 | GPU预乘alpha与CPU ARGB量化可能带来小误差 |
| backdrop capture | 动态按最大位移与blur扩充区域，source edges裁切 | SurfaceView/TextureView等硬件专用内容不保证被View.draw抓取 |
| press | bottom nav连续进度；其他已有布尔触摸接入0或1端点 | Aura对应jn1路径无press输入；动画时长是言外产品值 |
| highlight/shadow | 分层、参数独立 | GlassEdges是View边缘近似，不是Aura Compose BlurMaskFilter/Plus混合的像素复刻 |
| same-root analysis card | 保留CPU共享root与cycle guard | 抓图频率/低分辨率仍与Aura单节点RenderEffect不同 |
| API<33 | 调用CPU lens与CPU blur | 性能/画质低于API33 GPU lens；不作设备像素等价声明 |
| noise/progressive blur | 不加到Liquid main path | fb1/dq1属于其他Aura路径，当前调用链未证明Liquid导航使用 |

## 5. 更正后的数值对照表

| 项 | Aura Liquid实际值/公式 | p113 | p115 |
|---|---|---|---|
| profile blur/opacity/refraction/thickness/highlight | 100/100/100/100/100 | 100/100/100/100/100 | 保持100默认并固定对齐Liquid |
| dispersion | nullable null；ho0.j Liquid fallback true | 默认true | 默认true |
| selection/press | 100/100（yk3 mask合成） | 产品无selection，press100 | 不增加selection UI；保留press控件 |
| Liquid blur base | 3dp×blur/100×density | 8dp×blur/100 | 3dp×blur/100 |
| Liquid height base | 24dp×thickness/100×density | 24dp | 24dp |
| Liquid amount base | 24dp×refraction/100×density | 32dp | 24dp |
| Liquid depth/chroma | 0 / 1默认 | 0 / 1 | 0 / dispersion bool |
| press控件 | jn1无progress输入；q02另有P同乘两项 | amount加press；height不乘 | P=1+progress×.3×press/100，同乘两项 |
| Liquid highlight | base1×highlight/100 clamp | shader内pow(edge,1.6) | lens外独立alpha clamp |
| Liquid surface alpha | base.40×opacity/100 clamp | surface-specific wash | 底栏基数.40，产品最低.62 |
| transparency | 不属于lens参数 | 整面base/lens mix | 仅post-lens wash alpha |
| matrix | ik0 4×5，blur前 | shader vibrancy近似 | 固定ColorMatrix在blur前 |
| effect order | matrix→blur→lens | blur→额外lens合成 | matrix→blur→Aura lens |
| source effect padding | max(max(m,blur)-height,0)，offset(-m,-m) | 24dp capture margin兼作坐标余量 | 独立Aura padding；capture margin按displacement+blur求值 |
| HyperOS floating profile | 244/42/0/0/160/false/169/100 | 曾误标为Liquid | 文档纠正，代码不暴露profile选择 |
| Harmony floating profile | 160/110/61/140/155/true/100/100 | 选值未恢复 | smali mask确认selection100；只作审计对照 |

## 完成定义

本轮完成定义已由p115源码和离线测试落实：profile分支表纠正；Liquid的3/24/24基数、nullable色散、highlight/surface alpha和调用链写入本审计；GPU/CPU/preview共享lens逻辑，ColorMatrix位于blur前，wash/highlight/inner shadow与lens分层；press控件按同式P同时乘height和amount；几何capture bleed与Aura padding分开。CPU采样/blur和View highlight仍属产品实现近似，且未做设备UI观感验收；p115报告列出验证数字与剩余差异。

## 附录A：Aura RefractionWithDispersion完整AGSL目标源码

以下是zi2.java中Aura命名shader的完整源形状，保留原公式和source sample order；p115的SOURCE已按此实现，并在chromaticAberration关闭时直接单采样返回。

    uniform shader content;

    uniform float2 size;
    uniform float2 offset;
    uniform float4 cornerRadii;
    uniform float refractionHeight;
    uniform float refractionAmount;
    uniform float depthEffect;
    uniform float chromaticAberration;

    float radiusAt(float2 coord, float4 radii) {
        if (coord.x >= 0.0) {
            if (coord.y <= 0.0) return radii.y;
            else return radii.z;
        } else {
            if (coord.y <= 0.0) return radii.x;
            else return radii.w;
        }
    }

    float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
        float outside = length(max(cornerCoord, 0.0)) - radius;
        float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
        return outside + inside;
    }

    float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
        if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
            return sign(coord) * normalize(max(cornerCoord, 0.0));
        } else {
            float gradX = step(cornerCoord.y, cornerCoord.x);
            return sign(coord) * float2(gradX, 1.0 - gradX);
        }
    }

    float circleMap(float x) {
        return 1.0 - sqrt(1.0 - x * x);
    }

    half4 main(float2 coord) {
        float2 halfSize = size * 0.5;
        float2 centeredCoord = (coord + offset) - halfSize;
        float radius = radiusAt(coord, cornerRadii);

        float sd = sdRoundedRect(centeredCoord, halfSize, radius);
        if (-sd >= refractionHeight) {
            return content.eval(coord);
        }
        sd = min(sd, 0.0);

        float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
        float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
        float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius)
            + depthEffect * normalize(centeredCoord));

        float2 refractedCoord = coord + d * grad;
        if (chromaticAberration <= 0.0) return content.eval(refractedCoord);
        float dispersionIntensity = chromaticAberration
            * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
        float2 dispersedCoord = d * grad * dispersionIntensity;

        half4 color = half4(0.0);

        half4 red = content.eval(refractedCoord + dispersedCoord);
        color.r += red.r / 3.5;
        color.a += red.a / 7.0;

        half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
        color.r += orange.r / 3.5;
        color.g += orange.g / 7.0;
        color.a += orange.a / 7.0;

        half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
        color.r += yellow.r / 3.5;
        color.g += yellow.g / 3.5;
        color.a += yellow.a / 7.0;

        half4 green = content.eval(refractedCoord);
        color.g += green.g / 3.5;
        color.a += green.a / 7.0;

        half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
        color.g += cyan.g / 3.5;
        color.b += cyan.b / 3.0;
        color.a += cyan.a / 7.0;

        half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
        color.b += blue.b / 3.0;
        color.a += blue.a / 7.0;

        half4 purple = content.eval(refractedCoord - dispersedCoord);
        color.r += purple.r / 7.0;
        color.b += purple.b / 3.0;
        color.a += purple.a / 7.0;

        return color;
    }

Aura's non-dispersion program has the same declarations except chromaticAberration, the same radius/SDF/gradient/circleMap functions and the same early-return/refraction calculation, then ends with return content.eval(refractedCoord). It does not enter this seven-sample block.

## 附录B：p101-p113历史报告与本次复核边界

本次以当前p113源文件而不是旧报告的口头摘要核实差距。历史计划/报告用作“哪些已经做过、哪些尚未实机验证”的背景：

- docs/plans/p107-gpu-liquid-glass.md：RenderNode区域、24dp bleed、API分支、effect chain和测试计划。其链顺序解释被当前GpuGlassBackdrop.kt:563-565复核为正确。
- /workspace/logs/p103-report.md、p104-report.md：首次WeKit Lens迁移与8dp blur、24dp/24dp初始caller设定。
- /workspace/logs/p106-report.md：Moments popup .45 tint/frost和CPU fallback。
- /workspace/logs/p107-report.md：三接入点GPU backend和RenderNode边界。
- /workspace/logs/p110-report.md：分析卡同祖先RenderNode cycle实测，当前source ancestry guard与CPU fallback的必要性。
- /workspace/logs/p111-report.md：真实微信背景的外观预览与RuntimeShader接线。
- /workspace/logs/p112-report.md：材质cache实时更新、旧透明度清理、共享root分析卡、App底栏。
- /workspace/logs/p113-report.md：p113自定义shader数值及七点色散摘要；当前源码显示它不能代替Aura逐profile/调用分支审计。
- 当前设备日志/真机截图未在本分析任务中读取，故不会把任何后续设备观感写成已验证事实。


