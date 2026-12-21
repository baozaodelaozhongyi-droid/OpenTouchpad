# OpenTouchpad

**An offline Android accessibility touchpad, on-screen cursor, and customizable action buttons for one-handed or limited-mobility use.**
**离线安卓无障碍应用：悬浮触控板 + 屏幕光标 + 可自定义动作按键，让单手或手部活动受限的用户能轻松操作整块屏幕。**

## Why This Exists / 为什么要做它

Android 16's `accessibilityDataSensitive` protection rejects gestures injected via `AccessibilityService.dispatchGesture()` on sensitive screens (permission dialogs, Developer options, Google Play account pages) unless the service declares `android:isAccessibilityTool="true"`. OpenTouchpad declares `android:isAccessibilityTool="true"` in `app/src/main/res/xml/accessibility_service_config.xml` as a genuine, strictly offline, ad-free assistive tool (no `INTERNET` permission, no analytics, no accounts).

Reference: [Android Developers blog](https://developer.android.com/blog/posts/enhancing-android-security-stop-malware-from-snooping-on-your-app-data)

## Install / 安装

1. Download the APK from [GitHub Releases](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/releases) or GitHub Actions artifacts.
2. On Android 13+, sideloaded APKs require **Settings → Apps → OpenTouchpad → ⋮ → Allow restricted settings** before enabling accessibility.
3. Enable **Settings → Accessibility → OpenTouchpad**.

## One finger, two contacts / 单指模拟双指

Assign any of these four actions to separate pad buttons. Only one mode, including Drag Lock, can be active at a time. Press the highlighted button to exit or another mode to switch. Each stays selected across releases and idle time.

在触控板键位设置中按需添加以下独立按键。四种模式与拖拽锁定互斥。再按高亮键退出，按其他模式键可直接切换。松手或闲置后仍保持当前模式。

| Pad button / 触控板按键 | Gesture / 操作 |
| --- | --- |
| Two-finger pan / 双指平移 | Slide to move the cursor freely. Hold and drag to pan both fingers together. 滑动只移动光标，按住后拖动可平移双指。 |
| Two-finger zoom / 双指缩放 | Slide in any direction to zoom along a straight line without rotation. Hold and slide to move the zoom center. 任意方向滑动可沿直线对称缩放，不旋转。按住后滑动可移动缩放中心。 |
| Two-finger rotate / 双指旋转 | Drag right for clockwise or left for counterclockwise, up to 360° at fixed spacing. 向右顺时针、向左逆时针，间距固定，单次最多旋转一圈。 |
| Two-finger anchor / 双指定锚 | Pin finger 1 immediately at the cursor. Slide to position finger 2 freely. Hold and drag to move only finger 2. 立即将第一指固定在光标处。滑动只移动第二指光标，按住后拖动可单独拖动第二指。 |

In Pan and Anchor, tap for an immediate two-finger tap on release (0 ms added wait), or hold and lift for a two-finger long press. Zoom and Rotate need no hold. Drags preview as you move and execute on release. The real-time switch is disabled on Android 8–15 and saves the preference only on Android 16+.

平移或定锚时，轻点松手立即发送双指轻点（额外等待 0 毫秒），长按后松手执行双指长按。缩放和旋转无需长按。拖动时预览，松手后执行。Android 8–15 禁用实时双指开关，Android 16 及以上当前仅保存偏好。

## Android 16+ trial / Android 16 及以上实验版

In `0.6.34-live.5`, turn on **Live one-finger swipe (trial)** under **Touch & Feedback** to reveal **Live press and drag (trial)**. With both on, place the cursor outside the panel and hold the pad until the first vibration. The target app receives a press at that point. Move immediately to swipe, or keep holding until the app recognizes a long press, then drag. Lift to drop. Lifting too soon in place may tap. A live press bypasses the second hold for Drag Lock. Turn off **Live press and drag** to restore the previous behavior.

`0.6.34-live.5` 新增「实时按下并拖动（实验）」。在「触控板面板 → 触控与反馈」开启「单指实时长按滑动（实验）」后即可看到，默认关闭。两个开关都打开后，把光标移到面板外，按住触控板。第一次振动时，目标应用收到按下。立即移动可滑动，继续原地按住到应用响应长按，再拖动，松手即落位。目标应用识别长按前原地松手可能触发点击。实时按下期间不会进入二阶锁定，关闭新开关即可恢复原有操作。

In `0.6.34-live.4`, enable **Live one-finger swipe (trial)** under **Touch & Feedback**. It defaults to off and works independently of the two-finger switch. Exit any active mode, move the cursor onto a scrollable list above the panel, and hold the pad. Start moving at the first vibration. Reverse direction before lifting to check that the list follows. Lifting without moving still sends a long press. Holding still until the second vibration enters Drag Lock if enabled.

`0.6.34-live.4` 新增「触控板面板 → 触控与反馈 → 单指实时长按滑动（实验）」，默认关闭，与双指开关独立。退出其他模式，把光标移到面板上方的列表中，按住触控板，第一次振动后就上下拖动。试着在松手前反向，列表应随手指改变方向。第一次振动后原地松手仍执行长按，继续原地按住到第二次振动仍可进入已开启的拖拽锁定。

The separate `io.github.opentouchpad.trial` package can coexist with the standard app. Enable only the trial accessibility service during testing. Turn on **Live two-finger gestures (trial)** under the touchpad settings. The four mode buttons are on the right of the default 16-button panel. Start above the pad. Try a left or right drag in Rotate, then lift and tap the highlighted button to exit.

实验版包名为 `io.github.opentouchpad.trial`，与原版数据独立。试用时请只开启「OpenTouchpad 实时实验版」无障碍服务，在「触控板面板 → 双指模式」打开「实时双指（实验）」。默认 16 键面板右侧依次为旋转、缩放、平移、定锚。把光标移到面板上方，选择旋转并左右拖动。再点一次高亮键即可退出模式。

For live zoom, start dragging at any angle. Both fingers move symmetrically along that line around a fixed center. Lift and drag again to change the angle. Hold and drag in Pan or Anchor to see just the hands, without trails or a connecting line. If the starting points overlap the panel or the injector is busy, the gesture keeps the usual release behavior. Interrupted live gestures are never replayed. Turn off the switch to restore release-only gestures.

实时缩放可以从任意角度起手，两指沿起手方向围绕固定中心对称开合。抬手再拖可换角度。平移和定锚长按拖动时只显示手形，隐藏轨迹和两指间的虚线。若起点落在面板上或注入通道忙，本次按原有方式松手执行。已开始的实时手势中断后不会重放。关闭开关即可恢复松手执行。

## Build / 编译

```bash
./gradlew --no-daemon test assembleRelease   # JDK 17+ & Android SDK 35 (Gradle 8.9 via wrapper)
./gradlew --no-daemon -PliveTrial=true assembleRelease   # separate trial package
```

## Verifying two-finger input / 验证双指输入

The [GMD workflow](.github/workflows/smoke-gmd.yml) checks interrupted previews, rotation during suspension, window replacement and delivery after release. Its API 36 experiment uses a separate virtual touchscreen to drive the pad while the service sends six successive pairs of strokes to a test view. The view records pointer IDs and relative positions. Control gestures before and after the trial must both finish cleanly.

Open the `two-finger-api36` artifact to inspect the result. A green job means the experiment ran with valid controls. Only `observed-on-emulator` indicates simultaneous input. It requires a live source contact, six completed segments, one uninterrupted pair and at least three ordered position matches. This test never changes the release backend.

`currentOnly` counts matches at the latest position of each event. `withHistory` also includes earlier samples batched into the same event. Both use a 4 px tolerance on the vector between contacts and require distinct angles at least 6° apart. `deliveryMs` measures dispatch to receipt by the view, including time spent waiting for the batch.

[GMD 工作流](.github/workflows/smoke-gmd.yml)覆盖预览中断、熄屏期间旋转、窗口重建和松手执行。API 36 实验用模拟器虚拟触屏持续拖动触控板，服务按实时旋转预览连续派发六段双指轨迹。接收视图记录触点编号与相对位置，实验前后的对照手势都必须完整结束。

下载 `two-finger-api36` 产物可查看原始记录。任务通过表示实验及对照有效。只有 `observed-on-emulator` 表示观察到了并发输入，要求源触摸仍在、六段均完成、两个触点连续且至少三个不同角度的相对位置按序匹配。实验不改变正式版的松手执行策略。

`currentOnly` 只统计各事件最新坐标的匹配数，`withHistory` 也计入同一事件批量送达的历史坐标。两者都要求双指相对向量误差不超过 4 像素，匹配角度之间至少相差 6°。`deliveryMs` 从派发计到接收视图收到事件，包含等待批量投递的时间。

The same artifact includes `LiveTrialE2ETest`, which checks rotation before lift, resuming after fine motion and a 6.5-second pause, and switching off during zoom. 同一产物中的 `LiveTrialE2ETest` 通过实验版服务验证了松手前旋转、微动并静止 6.5 秒后反向拖动，以及缩放中关闭开关的清理行为。

[Implementation and test record / 实时双指手势实现与验证记录](LIVE_TWO_FINGER.md)（中文）包含停滑复现、修复方案、CI 对照结果和真机回归步骤。

## License / 许可证

GPL-3.0 (`LICENSE`). Headings use a subset of Noto Serif SC Medium (`licenses/NotoSerifSC-OFL.txt`); icons are from [Lucide](https://lucide.dev) v0.460.0 (`licenses/Lucide-ISC.txt`).
