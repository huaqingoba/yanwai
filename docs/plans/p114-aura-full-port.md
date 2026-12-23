# p114：AuraPlayer 液态玻璃完整移植差距审计与实施计划

审计基线：当前 checkout 9840b2e（p113，言外 3.4.2 / 222），2026-12-23。本文只分析源码并规划后续实施，不修改运行时代码。行号均指本审计时本机文件。AuraPlayer 反编译源码在 /workspace/aura-jadx/sources/defpackage/，smali 补证在 /workspace/aura-smali/smali/。言外路径相对当前 repo 根目录。

## 结论先行

目前“有透明和模糊、没有 Aura 那种折射”的核心差距不是色散采样数量：言外 p113 shader 已有七个色散样本，GPU 链的内外顺序含义也与 Aura 相同。核心差别有四类：

1. Aura 的 liquid_glass 命名预设实际默认 refraction=0、thickness=0、dispersion=false；Aura 同族 harmony_os_floating 才默认 refraction=61、thickness=140、dispersion=true。言外只有一套合并后的全局默认参数（100/100/true），无法表达 Aura 两套样式和nullable/inherit语义。
2. Aura 实际按节点类型和状态选择3、4.32、5.22、16、1.333dp等blur基准；言外统一映射为8dp×blur/100。Aura标准浮动样式折射高度和位移基准为16dp/32dp（特定variant为24/24），言外固定为24dp/32dp。按压在Aura同时乘高度和位移，言外只给位移加一项。
3. Aura RefractionWithDispersion只做SDF边缘折射和七样本色散；同一节点pipeline另有固定色彩矩阵、Compose表面颜色/alpha、独立45°光照高光与阴影。言外把vibrancy、替代面色、透明度混合及高光塞进lens shader，随后Drawable又叠frost/tint/rim/inner-shadow。
4. 言外多个CPU/预览路径不是GPU RuntimeShader同一算法；聊天分析卡片因source/target同祖先而必须CPU共享抓图，momentsSurface明确不抓backdrop。只对齐GlassLens.SOURCE仍不会使这些路径等价。

实施不得再把“统一参数100+改大shader”称作逐项1:1。先分离Aura样式配置与渲染公式，再按目标profile（liquid_glass或harmony_os_floating）验收。若产品目标是默认明显看见折射，应选择/设置Aura中确实启用折射的配置；照搬liquid_glass默认参数必然得到零几何折射，这是源码事实。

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

| Aura profile | blur | opacity | refraction | thickness | highlight | dispersion | selectionOpacity | pressBoost | 结论 |
|---|---:|---:|---:|---:|---:|---|---:|---:|---|
| liquid_glass | 244 | 42 | 0 | 0 | 160 | false | 128 | synthetic default100 | 默认折射量和带高为0，初始不会发生几何折射 |
| harmony_os_floating | 160 | 110 | 61 | 140 | 155 | true | XingFrame.MAX_BUFFER_SIZE_NEEDED_TO_READ_XING后经0..300 clamp；JADX未恢复literal | synthetic default100 | 默认启用折射和色散 |
| hyper_os_floating | 244 | 42 | 0 | 0 | 160 | false | 128 | synthetic default100 | 与liquid_glass相同的零折射起点 |

Harmony selection原始值被JADX还原成外部常量符号，不能编造；yk3.d()后确认上限300。下一轮需从smali确认并保留。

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

### 1.2 参数应用公式

#### q02.b普通材质公式

证据：Aura q02.java:12-42、wc2.java:2326-2335、zi2.java:1974-2039。ρ=db1.i为Compose draw density scale；调用已提供pixel scale，不得重复乘density。

    blurBaseDp = z ? 16 : (z2 ? 1.3333334 : (z3 ? 0.29*18 : 0.24*18))
    blurRadiusPx = ρ * blurBaseDp * yk3.a / 100
    P = z3 ? 1 + touchProgress*0.3*yk3.h/100 : 1
    refractionHeightPx = ρ * (z2 ? 24 : 16) * P * yk3.d / 100
    refractionAmountArgumentPx = z ? 0 : ρ * (z2 ? 24 : 32) * P * yk3.c / 100
    refractionHeight uniform = refractionHeightPx
    refractionAmount uniform = -refractionAmountArgumentPx
    depthEffect uniform = !z2 ? 1 : 0
    chromaticAberration = dispersion ? 1 : 0

zi2.t先检查f<=0或f2<=0并直接return（zi2.java:1971-1972），因此表格中amount=0时并不存在“只有高度uniform起作用”的折射；整个lens effect都不会创建。liquid_glass默认refraction=0，正是一个无lens折射、只保留其余surface/blur表现的配置。profile要有非零refraction和thickness，才可观察SDF折射。

q02先ik0.a(db1)，再wc2.p blur，然后zi2.t lens。flags分支：

| q02 flags | blur base | height base | amount base | depth |
|---|---:|---:|---:|---:|
| z=true | 16dp | 16dp | 0 | 1 unless z2；zi2.t因amount<=0直接return，整条lens不建 |
| z=false,z2=true | 1.3333334dp | 24dp | 24dp | 0 |
| z=false,z2=false,z3=true | 5.22dp | 16dp | 32dp | 1 |
| all other false | 4.32dp | 16dp | 32dp | 1 |

1.3333334是源码literal。hv1.java:27-41与o.java:398-408是特殊交互路径：hv1 enabled时height/amount都16dp基准且depth false、null dispersion fallback true；o case26使用animated c，height为ρ*10*c*pressBoost/100*thickness/100，amount为ρ*14*c*pressBoost/100*refraction/100。不可替换普通q02。

#### padding、offset、radius和单位

- db1字段：尺寸k、尺度i、effect padding m、chain n（Aura db1.java:5-13,20-29）。
- wc2.p追加q20 blur；已有effect时更新m=max(m,r)。q02先调用ik0.a建立matrix effect，所以blur附加时chain非空，m至少记录本次blur radius。zi2.t在设置uniform前先执行m=max(m-refractionHeightPx,0)（zi2.java:1974-1980），然后写offset=(-m,-m)（zi2.java:2021-22）。因此单一q02路径完整公式为mAfter=max(max(mBefore,blurRadiusPx)-refractionHeightPx,0)；本次q02无先存padding时是max(blurRadiusPx-refractionHeightPx,0)。shader centeredCoord=(coord+offset)-size/2。
- size取当前db1.k；padding是blur effect outset扣除lens height后的剩余量，不是固定24dp。q02 blur radius影响m，lens thickness通过refractionHeight间接扣减padding。
- zi2.t接受s90统一圆角min(width,height)/2及zr4四角shape（layout direction选择后各角clamp至half min size），其他shape拒绝。
- q02将dp基准乘ρ一次；RenderNode scale=s时所有尺寸/偏移/radius/height/amount/blur一起乘s。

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

q02 call order is ik0.a → wc2.p → zi2.t. ColorFilter wraps previous chain; blur wraps color filter; zi2.t calls createChainEffect(lensEffect,oldEffect), so outer lens receives inner blur:

    raw content → fixed ColorMatrix → native Gaussian blur → lens → rounded clip

ml2.t0.java:5885-5898 and ll2.p.java:3797-3805 prove new effect is outer.言外 GpuGlassBackdrop.kt:554-565 uses lens,blur in correct order.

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

- Press q02: P=1+touchProgress*.3*pressBoost/100; both height and amount multiply P. At progress1, press100→1.3×, press200→1.6×. Compose supplies continuous progress, not simple bool. Exact q02 animation timing未找到，不猜。
- hv1 and o case26 are separate animated paths as listed above.
- Radius comes from actual Compose shape; db1.m is max blur outset and offset=-m. No universal24dp glass padding.
- Selection dz0 owns selected index/animation and clamps to item range. aw1.c JADX failed; smali aw1.smali:2386-2469 constructs dz0 with animation parameter1.3928572f; yv1.java:70-218,249-362 wires selection. No universal fixed pill dimensions recovered.
- Main wrapper has a56dp*scale extent in yv1.java:362; not proof of universal 56dp navbar height.言外 pill values are app-specific.
- local_banner_glass_corner range -64..96 is independent banner setting.


## 2. 言外现状差距矩阵

“已对齐”只说明公式/接线源码存在，不代表设备观感已验收。“被覆盖”表示效果可能运行但后续绘制不可见。

| Aura特性 | AuraPlayer | 言外当前与证据 | 类型 | 修复建议 |
|---|---|---|---|---|
| profile model | 三profile，yk3八字段 | 一组flatten settings；GlassMaterialSettings.kt:4-14,64-96 | 缺失 | 加profile id及nullable/inherit |
| liquid默认值 | 244/42/0/0/160/false/128/100 | 100/100/100/100/100/true；Settings.kt:74-82 | 数值不符 | profile factory精确默认 |
| Harmony默认 | 160/110/61/140/155/true；g literal未恢复 | 无style mapping | 缺失 | 加profile并补g smali值 |
| ranges | blur0..300,opacity0..250,ref/thick/highlight0..200,selection0..300,press0..200 | 多数一致但无selection；Settings.kt:87-96 | 部分缺失 | 加selection并保留独立范围 |
| blur公式 | variant基准1.333/4.32/5.22/16dp×density×blur% | 固定8dp×blur%；Settings.kt:26-27,GlassMaterial.kt:11 | 数值不符 | caller variant和base显式化 |
| refraction height | 标准16dp×density×thickness%×P，特殊24dp | 固定24dp，无P；Settings.kt:35 | 公式不符 | 分支化；press同时乘高度 |
| refraction amount | 标准32dp×density×refraction%×P，特殊24dp，z强制0 | 32dp，press加法；Settings.kt:31-34 | 公式不符 | 换乘法P |
| depthEffect | variant给1/0 | 永远0；GpuGlassGeometry.kt:120 | 被覆盖/不符 | 按variant |
| SDF/radius | Aura radiusAt(coord)，四角shape | 类似，但radiusAt用centeredCoord、归一化加guard；GlassLens.kt:134-164 | 部分不符 | 保留源数学，非对称半径测试 |
| inner early return | -sd>=height则原content | 全面edge/mix路径；GlassLens.kt:178-240 | 顺序/公式不符 | 移植edge-band早退 |
| 色散数量 | 七次eval+精确channel权重 | 已有七点；GlassLens.kt:190-227 | 已对齐部分 | 保留，锁所有权重 |
| dispersion default | profile Liquid false / Harmony true | global true；Settings.kt:81 | 数值不符 | per-profile |
| sample edge | lens未显式clamp；blur child CLAMP | 同；GpuBackdrop.kt:557-565、GlassLens.kt:185-227 | 已对齐但需测 | bleed测试；不乱加clamp |
| fixed matrix | ik0矩阵在blur/lens前 | 无此矩阵，另有post vibrancy；GlassLens.kt:166-171 | 缺失/顺序不符 | preblur增加Aura matrix |
| chain | matrix→blur→lens | blur→lens；GpuBackdrop.kt:563-565 | 已对齐 | 保留并测拓扑 |
| blur算法 | q02 native Gaussian；dq1属另一层 | GPU native，CPU triple box；GlassMaterial.kt:93-180 | CPU近似 | 不错归dq1 |
| downscale | q02不降采样 | GPU支持1/.5、CPU尺寸上限 | scope不同 | q02保持1:1，记录fallback差异 |
| lens highlight | 无 | shader加pow(edge,1.6)宽亮；GlassLens.kt:235-239 | extra | 移到独立directional shader |
| Aura specular | .5dp width,.25dp blur,45°,Plus | Canvas gradient/edge；GlassShape.kt:79-108 | 算法/数值不符 | API33 shader，低版本近似 |
| rim/shadow | separate shape-dependent nodes | 多段rim/inner；Drawable.kt:297-315,GlassShape.kt:75-108 | 遮盖/数值不符 | 减弱、独立于lens |
| noise | fb1 progressive dither only | no noise | main path不缺 | 证明目标使用fb1才加 |
| tint | theme/style color+alpha | frost+white gradient；Drawable.kt:251-279 | 数值/顺序不同 | profile wash一层且低alpha |
| opacity0 | alpha和lens分离 | tint0早退跳过lens；Drawable.kt:233-237 | 被覆盖 | lens/tint解耦 |
| transparency | Aura lens无transparency uniform | shader整面mix；GlassLens.kt:229-240 | 职责不同 | 移出lens映射产品控件 |
| press | 连续progress，P乘height/amount | bool且amount additive；GpuBackdrop.kt:63,187-191,Settings.kt:31-35 | 公式/动画不符 | continuous P common converter |
| selection | yk3.g控制style alpha，位置dynamic | 固定58×34×17；NavigationIndicatorMotion.kt:3-13 | geometry不符 | child bounds驱动 |
| preview | Aura preview-screen未找到 | 专用220dp view、radius≤24、post tint；Preview.kt:132-155,262-282 | unmatched | same renderer/profile，不重复盖层 |
| app nav | Aura Compose item-layout-driven | 72dp bar及固定capsule；NavigationIndicatorMotion.kt:16-24 | layout不同 | 保留app几何，材质统一 |
| analysis card | Aura Compose节点effect | root ancestor GPU禁止、CPU共享root；Capture.kt:43-82,Frosted.kt:415-462 | CPU approximate | same shader math in CPU，标记限制 |
| drawer | Aura Compose node | GPU dialog/CPU fallback；ReplyDrawerView.kt:143-183 | 部分对齐 | 公式及层序统一 |
| popup | Aura同树Compose node | popup GPU separable否则CPU150；MomentsActionCard.kt:420-500 | capture限制 | 保留window token guard |
| cache/live update | Compose state驱动节点 | material refresh/cache已有；Drawable.kt:73-105,GpuBackdrop.kt:163-190 | 基本对齐 | cache加profile/variant/radii/scale/press |

### 2.1 前几轮遗漏和禁止回归项

1. 把yk3 profile误成一组100默认；Liquid预设折射、厚度、色散实际0/0/false。
2. 把厚度/位移基准当作universal24/32；Aura标准浮动是16/32，24/24是特定branch。
3. 按压只加位移、没增高折射带；100→200%不是Aura默认1.3倍。
4. 统一blur8dp并把CPU三轮box称作Aura blur；Aura q02按surface flags选择native radius；dq1不是q02。
5. 只看七点数量；Aura没有transparency/highlightStrength/vibrant/surfaceGlass，matrix在shader外。
6. depthEffect写死0。
7. 后置frost/fill/rim可能盖住色散；opacity0 Drawable整面早退使lens不画。
8. backgroundOpacity被当成所有层统一alpha；Aura theme/style color与alpha分离。
9. 只改SOURCE，未同步CPU、preview、geometry、uniform/cache。
10. 只做源码contains测试，不能证明GPU真机观感。
11. 拿言外capsule尺寸冒充Aura固定dp；Aura无恢复到通用固定尺寸。
12. 把root RenderNode说成聊天卡可用；p110已明确该路径禁GPU防cycle。

## 3. 完整移植实施计划

实施先确定要复现的Aura profile；推荐profile-aware renderer，不在不确定profile时调公式常数。

### Step 1：profile、控制、单位转换

目标GlassMaterialSettings.kt（当前4-113）、新纯策略类、MainActivity.kt:769-829、activity_main.xml:179-200。

- 加profile id至少LIQUID_GLASS和HARMONY_OS_FLOATING；需要旧HyperOS行为则第三种。
- 每profile factory保存准确源值及nullable dispersion。Harmony selection raw constant补smali后再锁定。
- 纯函数统一：blurRadiusPx(profile,variant,density,progress)、refractionHeightPx、refractionAmountPx、depthEffect、dispersionUniform、selectionOpacity。q02的z/z2/z3改具名variant。
- 不把言外transparency82冒充Aura字段；分离preview transparency、Aura opacity和surface tint。
- UI keys/title按1.1；拖动preview/微信uniform用同一转换。
- press从加法改为P同时乘height和amount。

### Step 2：GlassLens.SOURCE改Aura核

目标GlassLens.kt:122-242、GlassLensShaderTest.kt。

- 删除highlightStrength/transparency uniforms、vibrant()、surfaceGlass、rim及full-face mix。
- radiusAt传coord；锁四角非对称测试。
- 移植early return、sd=min(sd,0)、circleMap、normal及depth公式。
- dispersion true逐项使用Aura七eval和全部channel divisor，false单采样。
- normalize零向量可能有GPU-driver风险；可用1e-4 safeNormalize guard并注明非Aura原字节公式。正常坐标须等价。
- 不新增lens eval边界clamp；先验证bleed。

主公式骨架：

    centeredCoord = (coord + offset) - size*0.5
    radius = radiusAt(coord, cornerRadii)
    sd = sdRoundedRect(centeredCoord, size*0.5, radius)
    if (-sd >= refractionHeight) return content.eval(coord)
    sd = min(sd, 0)
    d = circleMap(1 - -sd/refractionHeight) * refractionAmount
    gradRadius = min(radius*1.5,min(halfSize.x,halfSize.y))
    grad = safeNormalize(gradSD + depthEffect*safeNormalize(centeredCoord))
    refractedCoord = coord+d*grad
    dispersionIntensity = chromaticAberration*(centered.x*centered.y/(half.x*half.y))
    dispersedCoord = d*grad*dispersionIntensity
    // 0 dispersion: one eval; enabled: copy exact seven-channel block above

该骨架不是另一套近似式；需完整复制Aura helper与七点权重。

### Step 3：RenderEffect链、坐标和缓存

目标GpuGlassBackdrop.kt、GpuGlassGeometry.kt、GlassMaterial.kt。

- Uniforms移除lens highlight/transparency，加入resolved profile/variant/depth/chroma/press。
- matrix inner→blur middle→lens outer。matrix只在对应Aura q02 path开启。
- 精确实现Aura padding递推：wc2.p在已有chain时m=max(m,blurRadiusPx)，zi2.t再执行m=max(m-refractionHeightPx,0)，uniform offset=(-m,-m)。单blur path约为max(blurRadius-height,0)；多effect路径沿用累积m。言外capture bleed是另一量，不能把drawX重复当padding。
- GpuGlassGeometry.uniforms当前depthEffect固定0（:120），按variant改。cache key含size、region offset、radii、density、profile、variant、scale、press。
- blur变化重建effect；profile变化只更新uniform时不重录source。API31/32维持blur-only。

### Step 4：overlay独立、减轻遮盖

目标LiquidGlassDrawable.kt、GlassShape.kt、FrostedAnalysisView.kt。

绘制顺序：

    1 backdrop → Aura matrix → blur → lens
    2 profile/theme alpha wash
    3 directional highlight
    4 shadow
    5 rim/stroke
    6 text/icon

LiquidGlassDrawable.kt:251-315当前绘制frost、white gradient、inner shadow；GlassShape.kt:79-108绘rim/highlight。先去lens shader内highlight，再低alpha调surface wash/rim，逐层截图。materialTintAlpha==0时只跳过wash，不得早退跳过lens。Aura高光独立实现；低API Canvas近似。

### Step 5：抽屉/popup/card统一公式并记录CPU限制

目标ReplyDrawerView.kt、MomentsActionCard.kt、MomentsMenuPopup.kt、FrostedAnalysisView.kt、AnalysisCardBackdropCapture.kt。

- Reply：radius24dp、dialog tint.80、decor GPU，CPU300ms；保持布局不动。
- Moments popup：radius18dp、palette tint.45、GPU separable otherwise CPU150ms；保留windowToken/ancestor guard。
- Chat card：radius18dp；p110导致ancestor GPU禁用。当前CPU共享root，capture max edge400、idle200ms、refresh900ms（AnalysisCardBackdropCapture.kt:43-90,196-351；AnalysisCardBackdrop.kt:8-31）。CPU沿用相同SDF/色散/矩阵顺序，但明确滤波/刷新不同。
- 低端CPU可执行ARGB capture→matrix→blur→SDF七点采样；每root共享抓图/模糊。
- 日志扩充profile、variant、heightPx、signed amount、depth、chroma、blur、padding、offset、density、pressProgress、backend。

### Step 6：preview和bottom nav

目标GlassMaterialPreviewView.kt、LiquidGlassViews.kt、NavigationIndicatorMotion.kt、MainActivity.kt:769-829。

- Preview现有220dp view、card宽92%、radius≤24dp、后置tint/shadow/rim（Preview.kt:132-155,262-282）。改用共享profile renderer，不叠第二份shader。
- Bottom nav当前72dp/radius34，pill58×34/radius17，220ms；这些是言外设计。Aura indicator按child bounds算，保留现有触控/inset。
- 滑杆每次change即更新preview和nav；验证blur/refraction/thickness端点、dispersion toggle、opacity0/100、press progress0→1。

### Step 7：测试和设备验收

- Profile factory测试锁三套原始值/ranges；Harmony selection补smali后锁literal。
- Formula test覆盖所有q02 variants、density1/2/3.5、P=1/1.3/1.6、signed amount、depth、blur。
- Shader parity golden覆盖坐标、early return、circleMap、normal、七offset/weights；禁止当前transparency/highlight extras。
- Chain topology test：matrix→blur→lens；API31/32不构造RuntimeShader。
- Geometry test覆盖非对称corner、offset/padding、capture bleed、scale=.5/1。
- tint0仍运行lens，post overlay不能盖dispersion；CPU checkerboard及细线模式测试。
- 三接入点和preview/nav wiring确保统一converter/cache。

实机API33+：AuraPlayer选同一profile/状态/尺寸，同一theme/background对照；核对GLASS_LENS_UNIFORMS。拍中心、轴线及离轴角落——Aura dispersionIntensity在x/y轴为零，须观察象限off-axis图案。验证press/dispersion/透明度不互相遮盖。API<33只验近似，不宣称GPU等价。本分析未运行Gradle/设备操作。

## 4. 风险与不可移植项

| 能力 | View/Canvas/RuntimeShader复刻程度 | 限制及方案 |
|---|---|---|
| SDF+七点色散+折射 | API33+可复制核心数学 | texture、size、色彩空间差异仍影响pixel |
| native blur | RenderEffect同API调用可复刻 | CPU不是位精确等价 |
| fixed ColorMatrix | ColorFilter可复刻值和顺序 | 需实机校色 |
| Compose clip/drawWithCache | Canvas Path/Shader可复刻 | graphicsLayer outsets、density、direction需手工处理 |
| press spring | Android animator可实现 | Aura timing未恢复，先补证 |
| selection capsule | child bounds Canvas可实现 | Aura无固定通用dp尺寸 |
| SurfaceView/TextureView/video | View.draw/RenderNode不能可靠抓取 | readable fill/frost fallback并记录 |
| same-root analysis capture | ancestor RenderNode有cycle风险，p110已禁 | 当前CPU共享root；GPU需构建不含目标的scene node，风险高 |
| cross-window popup | decor局部RenderNode可用 | windowToken、secure content、滚动同步受限 |
| Android<33 | 无AGSL RuntimeShader | CPU SDF近似 |
| fb1 noise/progressive blur | 可另行移植 | 未证实q02 target会调用，不列必须范围 |

可移植主体为zi2.t、q02、ik0、q20、ny1/sy1/qy1。Compose布局/调度需以View实现，但像素lens shader不依赖Compose。

## 5. 数值对照表

| 项 | Aura源码 | 言外当前 | 建议目标 |
|---|---|---|---|
| Liquid blur/opacity/refraction/thickness/highlight | 244/42/0/0/160 | 100/100/100/100/100 | profile factory精确244/42/0/0/160 |
| Harmony profile | 160/110/61/140/155，dispersion=true | 无style map | 精确profile |
| blur range | 0..300 | 0..300 | 保留 |
| opacity range | 0..250 | 0..250 | 保留并区分preview transparency |
| refraction/thickness/highlight | 各0..200 | 各0..200 | 保留 |
| selection/press | 0..300 /0..200 | 无selection /press0..200 | 加selection |
| blur base | q02 1.333/4.32/5.22/16dp | 固定8dp | variant-aware |
| Harmony q02 press-enabled blur example | 5.22×160%=8.352dp | 8dp default | caller profile base |
| height base | 16dp；special24 | 24dp | variant-aware |
| amount base | 32dp；special24；z强制0 | 32dp | variant-aware |
| Harmony default height/amount | 22.4/19.52dp before density/P | 24/32dp at 100 settings | 22.4/19.52dp profile |
| Liquid default height/amount | 0/0dp | 24/32dp | literal profile remains zero |
| press at progress1,h100 | P=1.3 for both terms | amount2×,height1× | P1.3 both |
| density3.5 Harmony | height78.4px,amount68.32px prepress | 84px/112px | exact converter |
| dispersion | profile bool→1/0 | global default1 | profile resolved |
| depth | variant1 or0 | 0 | variant |
| matrix | fixed 4×5 preblur/lens | luma mix in shader | matrix at same chain point |
| lens highlight | absent | pow(edge,1.6) | separate shader |
| specular | .5dp width,.25dp blur,45°,alpha1 | rim1dp, inner bloom2.4dp | Aura-like layer, profile alpha |
| source padding | wc2更新max blur radius，zi2再m=max(m-height,0)，offset(-m,-m) | capture bleed24dp and draw offset | independent fields; preserve Aura height subtraction |
| corner radii | actual shape, 1 or4 values | surface radius clamped | actual radii |
| drawer/popup/card radius | caller supplied; no universal value | 24/18/18dp | preserve app layout, match caller |
| Aura preview | not found | 220dp preview, radius≤24 | same renderer |
| bottom nav | item bounds dynamic | bar72dp, capsule58×34×17 | app geometry is product-owned |
| tint | caller profile/theme alpha | drawer.80, moments.45, card.8 | profile color + minimal wash |

## 完成定义

完整移植需profile defaults不串、每个Aura公式有测试、链顺序和矩阵位置正确、七样本色散真实可见、press同时扩高和位移、后置层不覆盖lens、preview/nav/drawer/popup/card使用明确GPU/CPU renderer，日志可还原uniform。源码测试通过只是必要条件；实机要同profile、尺寸、density、背景并排验收。liquid_glass默认无折射须如实记录，不能用自定义可见默认冒充source parity。

## 附录A：Aura RefractionWithDispersion完整AGSL目标源码

以下是zi2.java中Aura命名shader的完整源形状，保留原公式和source sample order。下一轮可复制到唯一的SOURCE常量，或拆出两个program；拆分时non-dispersion program须包含同一geometry前缀并在refractedCoord处直接返回content.eval。若加safeNormalize epsilon，必须单独标记guard并保留此source作为golden基准。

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


