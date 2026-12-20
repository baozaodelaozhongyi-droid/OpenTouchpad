# OpenTouchpad 实时双指手势实现与验证记录

更新于 2026-12-20 · 分支 `dev/two-finger-gestures` · 验证基线 [`922f831`](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/commit/922f8310bf4e7803c53b1855990d25d7134a98fe) · 实验版 `0.6.34-live.2`

**结论**　Android 16 模拟器上，手指还按着触控板时，目标视图已经收到了连续的双指移动。首版真机试用出现过“振动一下，画面停止跟随”。修复后，实验版通过了微动、停顿、反向拖动和单次抬起测试。试用者在真机上复测后反馈已达到高度可用状态。后续改动可用这一版对照。

这份记录区分三类证据。系统对照实验用来解释故障机制，应用测试用来验证代码路径，真机反馈用来判断实际手感。现有真机样本有限，尚未验证所有 Android 16 及以上设备、厂商系统和目标应用。

> **后续实验版 `live.3`（版本号 149）**　平移和定锚长按拖动时只显示手形，松手执行仍保留完整路径。实时缩放沿用 [`462e54f`](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/commit/462e54f687edb08455c57293cf294a20b3c12158) 的直线镜像原则。手指移出起动阈值时确定轴线，两指沿这条线对称开合，抬手后可重新选择角度。新增回归用例检查 45° 放大后反向收合时的触点方向与中心。下文的测试数据及真机反馈截至 `live.2`。

[试用方法](#1-如何试用) · [实现原理](#2-从手指输入到目标应用) · [停滑复盘](#3-停滑故障复盘) · [测试记录](#4-测试过程和结果) · [回归清单](#5-后续回归清单)

## 1. 如何试用

| 构建 | 包名 | 实时双指行为 |
| --- | --- | --- |
| 普通版 `0.6.34`，版本号 147 | `io.github.opentouchpad` | 拖动预览，松手执行。Android 16 及以上可保存实时偏好，普通版仍走松手执行路径 |
| 实验版 `0.6.34-live.2`，版本号 148 | `io.github.opentouchpad.trial` | Android 16（API 36）及以上可手动开启，默认关闭。可覆盖安装 `live.1`，与普通版数据独立 |

1. 使用签名实验包 `OpenTouchpad-live.apk`。为避免两个服务同时处理触摸，测试时只启用「OpenTouchpad 实时实验版」无障碍服务。
2. 在「触控板面板 → 双指模式」打开「实时双指（实验）」。将光标移到面板上方，确保两个虚拟触点的起点都落在目标内容内。
3. 选择一个模式，在支持相应手势的图片或视频视图上测试。**手指仍按着触控板时，检查目标内容是否跟随。** 橙色轨迹只显示本地预览。
4. 松手后模式保持选中。再点一次高亮按键即可退出，切换模式会结束上一笔操作。关闭实时开关会退出当前双指模式，重新选择后恢复松手执行。

普通版和实验版在 Android 8–15 上均禁用实时开关。构建差异见 [app/build.gradle.kts](app/build.gradle.kts)，实验版使用 `-PliveTrial=true`。运行时还会检查系统版本和开关状态。

## 2. 从手指输入到目标应用

### 2.1 四种模式与坐标计算

[TouchpadGestureEngine.kt](app/src/main/java/io/github/opentouchpad/service/TouchpadGestureEngine.kt) 区分轻点、长按、拖动和取消。[TwoFingerMotion.kt](app/src/main/java/io/github/opentouchpad/TwoFingerMotion.kt) 将一次真实触摸转换成两条屏幕坐标轨迹。下表中的位置均指取整前的计算结果。

| 模式 | 操作 | 生成两个虚拟触点的方法 |
| --- | --- | --- |
| 平移 | 长按后拖动。普通滑动只移动光标 | 先把中点限制在两指都能落入屏幕的范围，再沿设定轴向两侧各偏移半个指距。两指平行移动，贴边时仍保持间距 |
| 定锚 | 进入模式固定第一指，普通滑动定位第二指，长按后拖动第二指 | 第一指保持进入模式时的光标位置，第二指跟随移动。两次触摸之间只保留锚点 |
| 旋转 | 直接左右拖动，右转为顺时针 | 以固定中心生成一对相反的半径向量。水平位移经过灵敏度换算后，每 dp 对应 1.5°，角度限制在 ±360°。预览圆弧每段最多 4°，实时发送使用最新端点 |
| 缩放 | 直接拖动改变指距，长按后滑动可移动光标 | 扣除起动阈值后计算缩放比例。实时模式固定中心和轴线，触点向两侧对称伸缩。靠近中心时锁住输入方向，防止穿过中心后翻转 |

缩小时，原始比例 `r < 1` 映射为 `max(0.20, 2^(r−1))`。松手执行时已知完整路径，可以加宽缩小手势的起始指距。实时模式一旦按下就不能改写起点，因此会先为放大预留屏幕空间，反向拖动时沿用同一个中心。

### 2.2 如何保持两个虚拟触点连续

1. **建立会话。** [GestureDispatchController.kt](app/src/main/java/io/github/opentouchpad/service/GestureDispatchController.kt) 选择执行方式。[TwoFingerSession.kt](app/src/main/java/io/github/opentouchpad/service/TwoFingerSession.kt) 为每次按下建立运动状态，保留各次移动的计算结果，每个显示帧最多生成一次待绘制的移动预览。松手直接处理最终位置。
2. **决定能否开始。** 初始预览、单独的锚点和原地轻点不会提前发送。首次发生有效位移时，如果两个起点重合、任一点落在面板内、派发队列忙或面板正处于触摸穿透状态，本次沿用原有的松手处理逻辑。
3. **串行续接。** [LiveTwoFingerBackend.kt](app/src/main/java/io/github/opentouchpad/service/LiveTwoFingerBackend.kt) 同时只等待一段手势的回调。等待期间只保存最新目标。上一段完成后，从系统已确认的双指端点继续，避免旧轨迹积压。每段都有序号，迟到或重复的回调无法修改下一笔手势。
4. **保持触点身份。** [AndroidLiveStrokeSink.kt](app/src/main/java/io/github/opentouchpad/service/AndroidLiveStrokeSink.kt) 用两条 `StrokeDescription` 同时按下，每条分别调用自己的 `continueStroke`。移动段标称时长为 32 ms，原地收尾为 1 ms。实际送达时间还受系统调度影响。
5. **只结束一次。** 抬手时发送末段并令 `willContinue=false`，即使像素没变也要抬起。已尝试实时发送的手势若被取消，仍消费这次源端抬手事件，防止松手时把整条路径再执行一遍。主动退出时，若仍有可续接的触点，服务会尝试发送收尾段。

### 2.3 与手感有关的数学和物理改动

| 范围 | 实现与验证目标 |
| --- | --- |
| 精细拖动 | [CursorDynamicsMath.kt](app/src/main/java/io/github/opentouchpad/CursorDynamicsMath.kt) 在整个触摸上报间隔内积分两级速度滤波，时间常数分别为 20 ms 和 16 ms。用标量路程算增益，用带方向的速度处理反向运动，减少慢速修正时的残留速度 |
| 按压、光标和面板回弹 | [SpringStepMath.kt](app/src/main/java/io/github/opentouchpad/SpringStepMath.kt) 在单帧目标固定时使用欠阻尼弹簧的解析解，同时更新位移与速度。测试比较不同刷新率和分帧方式下的结果 |
| 面板惯性滑行 | [PanelPhysicsMath.kt](app/src/main/java/io/github/opentouchpad/PanelPhysicsMath.kt) 用 `s = τ × (1 − exp(−Δt/τ))` 计算帧内位移、碰壁及停止时刻。碰壁时去掉法向速度，保留仍可滑行的切向速度 |

这些计算影响输入和视觉反馈。双指能否继续传给目标应用，还需要在 Android 手势派发层单独验证。

## 3. 停滑故障复盘

### 3.1 真机现象与判断

首版 `0.6.34-live.1` 能在松手前操作目标内容。试用者报告有时会突然振动一下，随后滑动失效。录屏中的两个时间段最有参考价值。

| 录屏时间 | 画面观察 | 能够得出的判断 |
| --- | --- | --- |
| 约 14–16 秒 | 橙色轨迹仍变化，底层画面已停止跟随 | 本地预览仍在更新，单看预览无法判定目标应用是否收到事件 |
| 约 28.75–29.55 秒及之后 | 平移短暂停顿，约 0.8 秒后继续拖动，虚拟手形移动，底层画面留在原处 | 这段停顿明显短于旧版 6 秒超时，需要另外检查手势续接失败 |

录屏没有对应的系统回调日志，无法确定振动发生的精确时刻。下述同像素续接失败能在模拟器上复现，且符合旧版代码的振动和停滑路径。它是这次真机问题最有依据的解释，仍可能存在其他系统取消原因。

### 3.2 用 0.125 像素的移动隔离故障

在 API 36 模拟器上运行 [TwoFingerStreamProbeTest.kt](app/src/androidTest/java/io/github/opentouchpad/e2e/TwoFingerStreamProbeTest.kt) 的 `probeSamePixelContinuation`。此步骤直接测试系统派发，去掉手指竞争、速度滤波和应用预览的影响。

1. 让两个虚拟触点各移动 10 px，终点取整数，保持按下。
2. 两指各向右续接 0.125 px，持续 32 ms，仍保持按下。
3. 从第二段结束的位置提交抬起，记录三次回调。

```text
samePixel dx=0.125 callbacks=completed/cancelled/completed
```

首段成功，微动段被取消，收尾成功。Android 16 的 [GestureDescription](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-16.0.0_r1/core/java/android/accessibilityservice/GestureDescription.java#L157-L158) 对采样坐标执行 `Math.round`。例如 100.000 和 100.125 都落在像素 100。两指均未改变像素且没有按下或抬起时，[MotionEventInjector 不生成移动事件](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-16.0.0_r1/services/accessibility/java/com/android/server/accessibility/MotionEventInjector.java#L430-L449)，[事件列表为空时回报失败](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-16.0.0_r1/services/accessibility/java/com/android/server/accessibility/MotionEventInjector.java#L246-L249)。

旧版按浮点坐标判断移动，会提交这类空续接。系统取消后，服务进入失败处理，由 `onGestureBlocked()` 触发光标摇动和拒绝振动。后续预览仍可绘制，但这一笔已经停止发送。

### 3.3 修复与保护措施

| 发现的问题 | `live.2` 的处理 | 回归验证 |
| --- | --- | --- |
| 亚像素移动可能触发空续接 | 保留浮点运动和预览，只在派发边界对两指坐标做相同取整。两指都没跨像素时跳过移动，有一指跨像素就续接。抬起始终保留 | 单测覆盖半像素边界、等待回调期间的微动和原地抬起。模拟器验证微动后可以反向拖动 |
| 正常静止与回调丢失共用 6 秒定时器 | 等待系统回调最多 6 秒。已确认的触点可以静止，另设 60 秒空闲保护，避免丢失抬手事件后长期占用触点 | 单测区分两类定时器并触发清理。模拟器实际停顿 6.5 秒后继续拖动 |
| 目标已停止而橙色轨迹还在变化 | 失败时移除移动引导，阻止旧触摸继续绘制。抬手后可重新开始，定锚模式保留静态锚点 | 单测验证失败后预览不再更新、松手不重放、旧回调不干扰新手势 |
| 熄屏、旋转或窗口重建后，旧事件可能落入新会话 | [TouchpadService.kt](app/src/main/java/io/github/opentouchpad/TouchpadService.kt) 检查面板实例、屏幕及服务状态。抬手前额外检查窗口旋转，覆盖宽高不变的 180° 旋转 | 交叉测试向旧窗口发送移动、抬起和取消，确认新窗口的按下状态保持正确 |

**界面提示与排查。** 如再次停滑，先抬手，记录当时的模式和提示，再重新按下。关闭振动只能改变反馈，不能恢复已被取消的触点。

| 提示关键词 | 对应状态 | 含义 |
| --- | --- | --- |
| 系统取消 | `CANCELLED` | 收到 Android 的取消回调。回调本身无法区分全部系统原因 |
| 发送失败 | `REJECTED` | 发送返回失败或构造、派发过程中发生异常 |
| 等待系统响应超时 | `CALLBACK_TIMEOUT` | 已发送的手势段 6 秒内没有收到有效回调 |
| 已静止 60 秒 | `IDLE_TIMEOUT` | 空闲保护结束当前手势，显示提示，不触发拒绝振动 |

## 4. 测试过程和结果

### 4.1 三次关键验证

下表中的匹配数来自相同类型的六段旋转对照实验。每次虚拟手指的采样时刻和轨迹会有差异，匹配数只描述当次观察，不能直接换算成版本性能增幅。

| 阶段与代码提交 | 仅最新坐标匹配 | 含历史采样匹配 | API 36 测试结果 | 运行记录 |
| --- | --- | --- | --- | --- |
| 可行性验证 `ab0ef57` | 1/6 | 4/6 | 普通包探测和生命周期 4 项通过，观察到并发输入 | [API 36 日志](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50610161222/job/156166620683) |
| 实验版 `live.1` · `0d1504e` | 2/6 | 5/6 | 普通包 4 项、实验包 2 项通过。随后真机发现间歇停滑 | [构建](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50615827583) · [API 36 日志](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50615827600/job/156182284948) |
| 修复版 `live.2` · `922f831` | 1/6 | 6/6 | 普通包 4 项、实验包 3 项通过。真机复测未再报告停滑 | [构建](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50621093888) · [API 36 日志](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50621093912/job/156198697706) |

### 4.2 怎样判定实时输入确实到达

[CI 驱动脚本](scripts/ci_two_finger_probe.py) 通过模拟器 gRPC 虚拟触屏持续拖动触控板。普通包中的测试代码读取旋转预览，依次派发六对标称 64 ms 的轨迹。接收视图独立记录触点 ID、相对位置、事件时间和收到时间。实验前后各做一次无竞争的双指对照，确认派发通道能正常工作和恢复。

必须同时观察到以下结果，才能将该次探测记为 `observed-on-emulator`。

- 源手指仍按下，六段回调均完成。
- 目标端保留同一对触点 ID，有移动事件。滤去移动后，只有 `DOWN → POINTER_DOWN → POINTER_UP → UP`，对应 `[0, 5, 6, 1]`。
- 至少三个不同角度的双指相对向量按顺序匹配。角度间隔至少 6°，向量误差不超过 4 px。

**测试中发现的漏计。** 系统可将多次移动合并进同一个 `MotionEvent`。在 `922f831` 这次运行里，30 个移动样本中有 23 个历史样本。只读取最新坐标只能匹配 1 段，补读历史坐标后匹配全部 6 段。工作流成功仅表示实验按流程完成，判定并发输入还要检查结果字段。

```text
tracking currentOnly=1 withHistory=6 segments=[1, 2, 3, 4, 5, 6]
result=observed-on-emulator
```

以上为普通包中的独立探测。实验版另由 [LiveTrialE2ETest.kt](app/src/androidTest/java/io/github/opentouchpad/e2e/LiveTrialE2ETest.kt) 通过服务自身处理输入，覆盖实际的 32 ms 移动派发路径。

### 4.3 实验版端到端验证

| 测试 | 输入过程 | `live.2` 结果 |
| --- | --- | --- |
| 松手前旋转 | 主机驱动模拟器虚拟触屏。目标收到至少两次移动后，检查源手指仍按下，再通知主机抬手 | 通过。抬手前目标已移动，最终只有一次完整按下和抬起序列 |
| 微动、静止、反向 | 向触控板视图发送按下，水平移动 50 px，再连续 5 次各增加 0.005 px。每次等预览角度变化，静止 6.5 秒后移到起点左侧 40 px，再抬起 | 通过。静止后会话仍在，反向时收到新的移动事件，全程没有重新按下 |
| 缩放中关闭实时开关 | 向触控板视图发送按下和移动，等目标开始缩放后关闭开关 | 通过。目标两指正常抬起，模式、源按下状态和派发忙状态全部清空 |

```text
trial rotation sourceDown=true moves=2
result=trial-live-rotation-single-lift
trial microMoves=5 restMs=6500 resumed=true singleLift=true
trial zoom optOut=clean
```

### 4.4 熄屏、旋转、窗口重建和手势中断

[TwoFingerLifecycleE2ETest.kt](app/src/androidTest/java/io/github/opentouchpad/e2e/TwoFingerLifecycleE2ETest.kt) 在普通包中验证以下组合。这里验证预览、窗口和松手执行的边界，实验版实时派发中的中断单独由上一节的关闭开关用例覆盖。

| 操作顺序 | 实际结果 |
| --- | --- |
| 定锚预览 → 模拟熄屏 → 服务中断 → 旧窗口抬起和按下 → 旋转 90° → 唤醒 → 缩放中转回 | 熄屏时移除锚点和预览，忽略旧输入。系统显示先旋转，服务保留旧边界到唤醒，再重建面板。转回时结束缩放 |
| 旋转预览 → 主机发送系统休眠键 → 服务中断 → 系统唤醒 → 开始缩放 → 旋转 180° → 旧触摸抬起 | API 36 记录到 `Dozing → Awake`。熄屏和唤醒时均为空闲。半圈旋转后宽高未变，旧手势仍被清理 |
| 缩放预览 → 重新加载窗口 → 新窗口开始旋转 → 旧窗口发送移动、抬起和取消 → 新窗口抬起 | 新手势未受旧事件干扰。普通包即使保存了实时偏好，也只在新窗口抬起后发送一次完整双指手势 |

为避免设备休眠时测试线程无法自行唤醒设备，主机独立操作电源键并轮询 `PowerManager`。旋转测试使用 `UiAutomation` 控制显示方向，分别检查系统显示、面板和服务保存的方向。这样可以区分正常的延迟重建和真正的状态不同步。

### 4.5 构建、回归与真机结论

| 检查项 | `live.1` 对应提交 | `live.2` 对应提交 |
| --- | --- | --- |
| JVM 单元测试 | 632 通过，0 失败，0 跳过 | 634 通过，0 失败，0 跳过 |
| 合并行覆盖率，门槛 95% | [95.31%](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50615827600/job/156183676271) | [95.27%](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50621093912/job/156200066786)，26,810 / 28,140 行 |
| 构建与设备测试 | Build、GMD 均通过 | [Build](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50621093888) 和 [GMD](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/runs/50621093912) 均通过 |

- 构建检查包括 Kover、Lint、Release 签名验证、普通版和实验版并存安装及 R8 冒烟测试。`922f831` 的 Lint 报告为 0 错误、20 警告。
- 设备矩阵覆盖 API 28、31、35 手机和 API 35 平板。API 36 使用独立模拟器运行上述探测和实验版测试。合并覆盖率统计项目整体，不能当作实时双指模块单独的覆盖率。
- 真机试用者在 `live.2` 后确认没有再遇到问题，认为已达到高度可用状态。此次没有收集机型、触控采样率、端到端延迟或长时间运行统计。模拟器回调耗时也不能直接推算真机手感。
- 本轮签名实验 APK 的 SHA-256 为 `8bee3af9a6303d5ad77ab16ab04cee197d56779a2a56eb5748b11c026fd54a53`，对应构建 `50621093888` 中 `OpenTouchpad-live` 解压后的 APK。

## 5. 后续回归清单

1. **检查自动化记录。** 在 [Build 工作流](.github/workflows/build.yml) 和 [GMD 工作流](.github/workflows/smoke-gmd.yml) 核对同一提交。若只改文档，推送默认只触发 Build。需要复跑设备实验时，可在 Actions 中选择该分支手动运行 GMD Smoke Tests。
2. **检查关键断言。** 查看 [坐标与模式单测](app/src/test/java/io/github/opentouchpad/TwoFingerMotionTest.kt) 和 [实时派发单测](app/src/test/java/io/github/opentouchpad/service/LiveTwoFingerBackendTest.kt)。下载 GMD 产物 `two-finger-api36`，在 `two-finger-probe.txt` 核对对照组、`observed-on-emulator`、`resumed=true`、`singleLift=true` 和 `optOut=clean`。日志和产物会过期，本页已摘录关键结果。
3. **真机复测。** 在同一目标内容上依次试平移、定锚、缩放、旋转。每种模式都做慢速微动、快速反向和按住静止 7 秒后继续。确认内容能在抬手前跟随，松手后没有补做一遍。定锚时第一指应保持原位。
4. **交叉中断复测。** 分别在拖动中熄屏唤醒、旋转 90° 和 180°、重建窗口、关闭实时开关。检查是否残留移动轨迹或按下状态，确认下一笔可以正常操作。关闭实时开关后还要验证松手执行。
5. **记录异常。** 写下构建号、系统版本、手势模式、目标应用、停顿时间、屏幕方向、错误提示，以及抬手后下一笔能否恢复。若有录屏，标注目标画面停止和手指恢复移动的时间点，避免仅凭振动判断原因。
