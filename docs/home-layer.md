# 图标独立成层（HomeLayer）设计

状态：M1 已默认开启（随导演，追踪开关 `i` 关闭）；卡片和提示在层显示时不再等图标淡出。实验结果见 §7，转正记录见 §8。

## 1. 目标

iOS 的主屏幕一直垫在应用和多任务下面：上滑时图标缩小、变暗、变模糊，进多任务时只是更暗、更糊（实测：透明度约 0.6，缩放 0.95，模糊约 0.6，见 `motion-research/10-audit-home.md` §B），从不隐藏。我们现在在"判定为多任务 / 小窗"时把图标淡到 0，再在回桌面时淡回来，这一隐一显带来了大部分不确定性。

目标：图标在任何过渡里都画在模糊下面、卡片下面，不再隐藏；只剩一种模糊；去掉为隐藏图标而生的等待和补丁。

## 2. 为什么现在要藏

启动器窗口只有一张缓冲：图标（Workspace、Hotseat）、卡片（RecentsView）、小窗提示、启动时的浮动图标都画在里面。模糊有两种放法：

- **单层**（`OneLayerBlur`）：AOSP 的 `Overview Blur` 层挂在窗口缓冲上面（锚点 z = MAX），把整张缓冲连同壁纸一起模糊。图标和壁纸糊成一体（RackDefocus），但卡片、提示、浮动图标也被糊掉，于是有了 `LaunchIconLift`、`TipLift`（把它们各自搬到模糊上面的层）。卡片无法这样搬，所以卡片出现前必须离开单层。
- **原生**（窗口自己的 `setBackgroundBlurRadius`）：只糊窗口下面的壁纸，图标要另靠 HWUI 的 `RenderEffect` 高斯模糊。两种模糊观感不同，切换时会闪。

所以卡片要出现时只能二选一：藏图标，或换模糊。由此产生的东西（审计 10 的 A2、A3）：
- `HomePeek` 判定为多任务后要等 150ms 才淡出，回桌面时要等卡片完全消失才离开单层（`homeRelease`）；
- `holdsOneLayer`；小窗提示要等图标淡完才飞入（`outInMs`）；卡片要等图标淡出才能入场（card gate）；
- 导演的 `BlurMode` 状态机和强制切换（`forcedModes`）；
- 每帧把 Nothing 在多处隐藏桌面的写入改回来（透明度、可见性、上移 112px）；
- `LaunchIconLift` / `TipLift` 的整套抬层。

## 3. 新的层次

在启动器窗口的 SurfaceControl（`mBaseSurface`）下面挂子层：

| z（相对窗口） | 内容 |
|---|---|
| −2 | **HomeLayer**：Workspace + Hotseat 的内容（一个 `SurfaceControlViewHost`） |
| −1 | HomeDim（已有） |
| 0 | 窗口自己的缓冲：卡片、提示、浮动图标、拖拽层上的东西；Workspace / Hotseat 此时不画 |

模糊只用原生的窗口背景模糊（`setBackgroundBlurRadius(base)`）。SurfaceFlinger 画窗口缓冲前先画 z < 0 的子层，背景模糊抓取的是此前合成的一切，所以壁纸 + 图标层 + 压暗被糊成一体（同一个 RackDefocus 内核，同单层），而窗口缓冲里的卡片、提示、浮动图标都在模糊上面，天然清晰。

于是：
- 单层模糊、`LaunchIconLift`、`TipLift`、`RenderEffect` 图标模糊都不再需要；
- 卡片出现时图标留在原处，按 iOS 降到 0.6；
- 不需要"淡完再进"的任何门。

## 4. 绘制与同步

**内容**：层里的代理视图在 `onDraw` 里调 `workspace.draw()` / `hotseat.draw()`，平移到它们的布局位置（父链 left/top 之和，不含任何变换）。`View.draw()` 不应用视图自身的 RenderNode 属性（透明度、平移、缩放、RenderEffect），所以 Nothing 在 BACKGROUND_APP 对 Workspace / Hotseat 本身的隐藏和上移在层里不生效；子视图（每页的 `ShortcutAndWidgetContainer`）的属性仍然生效，实验期间由 `HomePeek` 照旧改写，正式版改为直接画各页的容器。

**变换**：缩放（绕显示中心，Workspace 与 Hotseat 同值同轴，`DirectorDrive.displayCenter`）和透明度不重画内容，而是写在层的 SurfaceControl 上（`setMatrix` / `setAlpha`），和 HomeDim 一样并进启动器那一帧的事务（`registerRtFrameCallback` + `mergeWithNextTransaction`），所以和窗口、模糊、压暗同一次提交。视图本身的缩放照旧由 `HomeScalePresenter` 写（落点、预测都读它），层只读它的值。

**内容重画**：只在 Workspace / Hotseat 子树有变化时（窗口那一帧重建了它们的显示列表）才让代理重画。内容帧走层自己的渲染器，和窗口帧可能差一帧；运动中的变化都走变换，不受影响。

**交接（进）**：先让代理在隐藏状态下画一帧，等这帧提交（`addTransactionCommittedListener`）；之后启动器某一帧开始不画 Workspace / Hotseat，同一帧的事务里显示图标层。像素完全一样，没有重叠帧、没有空帧。

**交接（出）**：启动器恢复画 Workspace / Hotseat 的那一帧，同一事务里隐藏图标层（`applyTransactionOnDraw`）。

**何时在层上**：主屏幕离开静止时上层（导演需求不是 HOME，或模糊 > 0、缩放 ≠ 1、压暗 > 0）；回到静止（HOME 且三者都归位）后下层。宿主自己的状态（抽屉、整理、文件夹、小组件选择）下回到窗口。

## 5. iOS 目标值

| 阶段 | 透明度 | 缩放 | 模糊 |
|---|---|---|---|
| 应用中 / 上滑判定为回桌面 | 1（被应用盖住） | 0.88 | 满 |
| 判定为多任务 / 小窗、多任务中 | 0.6 | 0.95 | 满 |
| 回桌面 | → 1 | → 1 | → 0 |

透明度和缩放沿用导演现有的弹簧（HomeAlpha 0.23 s、主屏幕弹簧 0.7 s / 0.88）。

## 6. 事前推演（会出什么错）

| # | 风险 | 怎么查 / 对策 |
|---|---|---|
| R1 | 窗口背景模糊不包含 z < 0 的子层，图标不被模糊 | E1 录帧直接看；不行就把模糊放到 z −0.5 的独立空层（背景模糊层，同 `Overview Blur`，但在窗口缓冲下面） |
| R2 | 同一批子 RenderNode 在两个渲染器里画（交接那一帧），硬件层（`LAYER_TYPE_HARDWARE`）属于某个渲染上下文，换上下文出错或重建 | E3 看交接帧；logcat 看 HWUI 报错；`TipLift`、`LaunchIconLift` 已经这样画过浮动视图 |
| R3 | 内容帧与窗口帧不同步：关闭时 `IconLayer` 落地交还真图标，窗口隐藏 IconLayer 和层里真图标出现不在同一提交，空一帧或重一帧 | E3 专门录落地；对策：落地那一刻用 `SurfaceSyncGroup` 把代理和窗口的下一帧绑在一起 |
| R4 | 自带 Surface 的小组件（Nothing AI 小组件的 SurfaceView，z −2 在窗口下面）与图标层同 z，且不随层缩放 | E5 看；对策：把这类 Surface 改挂到图标层下面 |
| R5 | 多一张全屏缓冲（1260×2800×4 ≈ 14 MB，BLAST 最多 3 张） | 静止一段时间后释放代理的缓冲；E4 量内存 |
| R6 | 每帧多一次渲染（Lucent 毛玻璃卡片的裁剪随缩放变，内容每帧都变） | E4 Perfetto：漏帧、RenderThread 时间 |
| R7 | 窗口 Surface 重建（主题、配置变化、`LauncherKeepSurface` 之外的情况）后层挂在旧父层上 | 按名字比较父层（同锚点的做法），换了就重挂 |
| R8 | 层在时用户进抽屉、拖图标（宿主状态），交接出层不及时 | 宿主状态变化在下一帧交回；实验先只看应用相关流程 |
| R9 | 层还在窗口里没画图标时窗口被截图 / 无障碍读取 | 视图树不变，无障碍不受影响；截图走合成结果，不受影响 |
| R10 | 导演仍以为模糊在单层上（`input.layered`），强制切换计数增加 | 实验期间可接受；正式版删掉 `BlurMode` |

## 7. M0 实验（追踪开关 `I`）

范围：只做到能回答 R1–R6；不删除任何现有代码，开关关闭时行为不变。

- `I` 时，导演的 `holdsOneLayer()` 报 false（模糊停在原生）；`HomeLayer` 按 §4 上下层；层透明度 = 1 − 0.4 × 卡片可见度（卡片进来时降到 0.6），缩放读 Workspace 的缩放。
- E1 模糊：应用中上滑停住，录帧，看图标是否和壁纸一起被糊。
- E2 多任务：上滑停住进多任务、按多任务键，看卡片清晰、图标留在下面。
- E3 交接：点图标打开（进层）、上滑回桌面落地（出层 + IconLayer 交还），逐帧找空帧 / 重帧。
- E4 开销：`prof2/prof.sh`，和默认对比。
- E5 AI 小组件：看它在层上时的位置和模糊。

结果（2026-12-12，录帧 `tools/screen/run.sh`，Amazon 打开 → 回桌面 / 甩回 / 停住进多任务 / 横滑切换）：

- E1 通过：应用中停住时图标和壁纸一起被糊，卡片清晰。
- E2 通过：多任务里活动卡片（`mBaseSurfaceOverride` = 任务 leash，在整个启动器窗口之下）会盖住层，所以层用 `setRelativeLayer` 挂在模糊载体下 −2，图标在活动卡片下被糊。
- E3 通过，修过四处：
  - 窗口里的副本原先用空 `clipBounds` 藏，但子 RenderNode 仍在窗口树里渲染。Lucent 毛玻璃卡片的模糊区域被两棵树各定一次位置，层上多出一块偏下、随缩放晃的暗圆斑。改为层显示时跳过 `CellLayout.dispatchDraw`，子视图只在层的树里。
  - Lucent 原先在层里退回 Nothing 的位图，交回时材质跳变。之后改成在代理的 ViewRootImpl 上再建一个 `BackgroundBlurDrawable`，和窗口那个记录在同一张卡片显示列表里。但区域的位置来自最后画这个 RenderNode 的那棵树，而它属于创建它的 ViewRootImpl：准备阶段窗口也画卡片，层上就多出一块位于窗口缩放位置的区域。两棵树都不重新记录时它一直不清，越积越多（实测层表面 20 → 24 块）。所以偏移每次不同、持续时间也不同，静止时两者重合看不出来。现在层显示时，区域由 HomeLayer 自己用 `Transaction.setBlurRegions` 写在一个兄弟表面上（`regionSurface`，在内容下 −3，同步层的透明度，和可见性同一个事务；层的缩放直接算进区域坐标，因为 SurfaceFlinger 不会按图层的缩放变换它的模糊区域，设在表面上时，按住上滑图标缩小了区域却不缩）。坐标取卡片在自身 RenderNode 里的画布矩阵（`LucentBlur.forEachCard`，与树无关），再沿视图链一路加到层画的那个子视图。窗口那个 drawable 不画，区域透明度清 0（`drawnElsewhere`）。交回时窗口的区域要晚一到两帧才到 SurfaceFlinger（下一次记录卡片时由 RenderThread 发出），所以层的区域保留到 `ViewRootImpl.dispatchBlurRegions` 发过窗口的区域为止，最多 100 ms，仅限静止交回。Android 17 每块区域 14 个 float（每角 x、y 半径）；数组短了会在 JNI 里中止进程，所以格式从 `BlurRegion` 的字段判断，不猜。
  - 关闭落地时，IconLayer 的隐藏并进层自己的下一帧（`HomeLayer.withContentFrame`），与真图标出现同一次提交。
  - 交回要等层以 1 倍、不透明画过一帧再进行。SurfaceFlinger 对 0.9997 倍的层重采样会让边缘发软，下一帧的清晰窗口读作一跳。交接那一步现在只剩 JPEG 噪声和亚像素边线（偏移 < 0.1 截图像素），进、出都一样。
- 下层判定用精确值（缩放 == 1、模糊 ≤ 0.025）：宿主静止时还残留 1 px 模糊（0.0111），≤ 0.01 会让层一直不下。
- E4 开销（`prof2/prof.sh`，同一构建、温度状态 0，71 s 工作负载：8 次打开 + 回桌面、4 次停住进多任务、6 次甩回）：

  | | 默认 | 层 (`I`) |
  |---|---|---|
  | 启动器帧超时（framestats） | 1.8 % | 2.6 % |
  | 帧总时长 p99 | 20.6 ms | 25.5 ms |
  | SF janky 帧 | 40 | 56 |
  | 启动器 CPU | 35.0 s | 37.4 s (+7 %) |
  | SF CPU（其中 RenderEngine） | 25.5 s (4.8) | 27.2 s (5.9) |
  | RenderThread DrawFrame 次数 / 平均 | 4856 / 2.54 ms | 7135 / 1.88 ms |

  窗口自己的帧变便宜（RT p50 2.86 → 1.65 ms，不再画图标），但层多了约 2300 次内容重画，SurfaceFlinger 多合成一张全屏层（RenderEngine +23 %）。超时率变差主要来自前者。
- 每帧重画的来源（`ViewGroup.onDescendantInvalidated` 上挂栈追出来的），两处都已修：
  - `HomeScalePresenter` 每一步缩放都调 Nothing 的 `Workspace.syncFrostedBackdropScale`，每张毛玻璃卡片重新对齐位图偏移并 `invalidateSelf`。层显示时卡片按 1 倍画实时模糊，这一步没有意义，跳过；交回时补同步一次。
  - 屏幕外页面的子视图：窗口跳过了它们，层也不画，脏标记永远清不掉，于是"有变化"每帧成立。现在只检查、只失效层真正画的视图（`forEachDrawn`，代理的绘制走同一个遍历）。层隐藏且不需要时内容变化只记为过期，上层前重画一次，上层等这次重画提交（之后的持续变化最多晚一次重画）。
  - 每轮打开 + 回桌面的重画：约 196 次 → 约 38 次，剩下的是点击涟漪、落地交接、文件夹预览这类真实变化。
- E4 重测（修后，同样负载）：

  | | 默认 | 层 (`I`) |
  |---|---|---|
  | 启动器帧超时（framestats） | 2.7 % | 2.2 % |
  | 帧总时长 p50 / p99 | 5.54 / 25.7 ms | 4.45 / 23.9 ms |
  | App Deadline Missed（时间线） | 118 | 92 |
  | 启动器 CPU（其中 RenderThread） | 34.4 s (12.5) | 31.8 s (9.5) |
  | SF CPU（其中 RenderEngine） | 26.8 s (4.8) | 29.4 s (6.4) |
  | RenderThread DrawFrame 次数 / 平均 | 4743 / 2.59 ms | 5337 / 1.73 ms |

  默认组两次的超时率是 1.8 % 和 2.7 %，次间波动和组间差别同量级：启动器一侧至少不比默认差，CPU 少 7 %。代价在 SurfaceFlinger：多合成一张全屏层，RenderEngine +34 %（+1.6 s / 71 s）。
- R5 已做：层在静止时下层 10 s 后整个释放（`SurfaceControlViewHost.release`），下次上层时重建。静止时启动器的 EGL 内存 75 → 38 MB，SurfaceFlinger 不再有这张 14 MB 的缓冲。重建在主线程上约 3.5 ms，挪到启动那一帧之后的消息里做；上层照旧等它第一次重画提交（≈85 ms，这期间窗口自己画图标）。释放后 3 轮打开 → 回桌面逐帧检查，上层、下层两处都没有空帧或跳变。
- E5 / R4 AI 小组件（Nothing 的 `CustomSurfaceView`，`setZOrderOnTop`，承载小组件进程的 `SurfaceControlViewHost`）：它的 Surface 挂在启动器窗口的边界层下、按相对 z 浮在窗口上面，位置由画它的那棵树的 RenderThread 回报（`SurfaceView.SurfaceViewPositionUpdateListener`，含祖先的缩放）。层显示时它由层的代理（不缩放）来画，回报的是不缩放的位置，Surface 又不在层下面，于是整段动画都停在 1 倍大小、原位置。原生启动器和默认路径都正常：每帧跟着缩放走，也一起被模糊。修法：层显示时，把所画图标里每个 SurfaceView 的 Surface 改挂到层下（层内 z 1，`setLayer` 清掉相对 z），与显示层同一个事务；交回时挂回边界层（`ViewRootImpl.updateAndGetBoundsLayer`）并重新执行 `SurfaceView.updateRelativeZ`；视图新建了 Surface（启动器停止 / 启动）就再挂一次。录帧确认：跟着层缩放、一起被模糊，交回那几帧没有跳变。剩下：上层前约 5 帧里（窗口自己的背景模糊只糊窗口下面的东西）它还是清晰的。
- 注意：清掉追踪属性 `I` 不会卸下 `HomeLayer`，要重启启动器才回到默认路径。
- 同一进程里第一次建层要约 40 ms（类加载、冷渲染器）。R5 之后这一下会落在第一次启动里，所以启动器启动后、静止空闲时先建一次（之后照常 10 s 释放），实测 8 ms。
- R8 宿主状态：落地途中开抽屉或点开文件夹时，层原先一直留着（模糊算作"在动"），而 Nothing 在这些状态下是靠 Workspace 自身的透明度隐藏图标，层不画这个透明度，于是图标留在打开的文件夹后面（被模糊）。现在深度控制器的当前 / 目标 / 稳定状态里有抽屉、整理或文件夹状态时（`LauncherBlurGate.hostState`），导演不再要层，层也不等 1 倍、不透明那一帧，立刻交回。录帧：两种情况都在 Nothing 的淡出开始前交回，无跳变。
- 手势回归矩阵（`tools/gesture/run.sh`，2026-12-12，默认 / `I`）：S1 点开到焦点中位数 571 / 567 ms；S2 10/10 回桌面，611 / 589 ms；S7 每 800 ms 15/15 与 15/15，每 650 ms 10 与 13；S8 8/8 回桌面，两边都没有"桌面无焦点处理器"。层没有带来回归。注意：面板被 `cmd display power-off` 关着时注入的触摸不生效，矩阵要在面板亮着时跑（`tools/panel/run.sh pause`）。
- 未解决：SurfaceFlinger 多出的合成开销；R7（窗口 Surface 重建，如切换深浅色）未测。

## 8. 转正计划

M0 的 E1–E5、R4、R5、R8 都已通过，手势矩阵无回归，启动器一侧的 CPU 少约 7 %。代价是 SurfaceFlinger 多合成一张全屏层（RenderEngine +1.6 s / 71 s）。分三步，每步单独提交、单独跑矩阵和逐帧检查：

1. **M1 默认开启**：导演开着时默认使用层，`I` 改为关闭开关（新标志）。开启前补 R7：切换深浅色、改字体大小时层要重挂到新的窗口 Surface 上，或者先交回。M0 的行为（多任务里图标留在 0.6、单层模糊不用）就是目标行为。
2. **M2 删掉为"藏图标"而生的东西**：`HomePeek` 的淡出和 150 ms 判定等待、`holdsOneLayer`、小窗提示的 `outInMs`、卡片入场门、每帧改写 Nothing 的隐藏（透明度、可见性、上移 112 px）。导演核心的 `BlurMode` 状态机和 `forcedModes` 一起删；`Tables.kt` 的规则改动要按 `docs/launcher-director-tables.txt` 重新生成并审阅。
3. **M3 删掉单层模糊和抬层**：`OneLayerBlur`、`LaunchIconLift` 的 SurfaceControlViewHost 池、`TipLift`。浮动图标和提示本来就在窗口缓冲里，位于模糊之上。先确认层不可用时（建层失败、`LauncherHealth` 降级）有退路：退回原生窗口模糊加 `RenderEffect`，不再有单层。

风险：
- 多一张层的合成开销在温控等级高时会放大，需要在发热状态下复测 E4。
- 每一步都会改变"出错时退回什么"。`LauncherHealth` 的等级要相应调整：L2 以上要求层可用。

### M1 结果（2026-12-12）

- 导演默认开启时层默认开启；`i` 关闭，`I` 在没有导演默认时单独开启。
- R7：在应用里切换深浅色（启动器重建）后，层丢弃旧的、在新窗口下重建，两次回桌面落地正常。
- 卡片门（M2 的第一部分）：层显示时 `FrameInput.iconsOnLayer` 让 `cardsMayEnter` 直接放行，卡片和小窗提示不再等 150 ms 判定和 250 ms 图标淡出；图标在层上降到 0.6。录帧：停住进多任务时相邻卡片清晰滑入，主屏幕模糊在下面，无空帧。层还没上（从静止的桌面上滑）时照旧等淡出。
- 矩阵（默认 = 层 / `i`）：S1 558 / 561 ms，S2 10/10、585 / 608 ms，S7-800 15 / 15，S8 8/8 与 8/8。S7-650 五轮：层 13、4、7、7、6，无层 10、7、8、11、8，均值 7.4 对 8.8，在这个场景本来的波动之内（基线 1–10），继续观察。
