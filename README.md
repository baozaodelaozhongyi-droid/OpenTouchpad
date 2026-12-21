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

In `0.6.34-live.7`, live one- and two-finger motion uses 4–8 ms strokes based on the screen refresh rate. Two-finger input can reach the injector before the next preview frame. The hold threshold, sensitivity and smoothing settings are unchanged. The API 36 test compares movement delivery against the previous 32 ms timing on the same contact.

`0.6.34-live.7` 根据屏幕刷新率把实时单指和双指移动段从固定 32 毫秒缩短至 4–8 毫秒。双指派发无需等待预览绘制。长按阈值、灵敏度和平滑设置保持不变。API 36 测试在同一触点上交替使用新旧时长，记录目标窗口收到对应坐标的时间。

In `0.6.34-live.6`, one switch controls both gestures. Enable **Live one-finger swipe and drag (trial)** under **Touch & Feedback**. Exit other modes and place the cursor outside the panel. Hold the pad until the first vibration. Move immediately to swipe, or wait for the app to recognize a long press, then drag. Lift to release. Lifting too soon in place may tap.

`0.6.34-live.6` 在「触控板面板 → 触控与反馈」中使用一个开关「单指实时滑动与长按拖动（实验）」。退出其他模式，把光标移到面板外，按住触控板。首次振动时光标处按下，立即移动可以滑动，等应用响应长按后再移动可以拖动。松手即放开，过早原地松手可能触发点击。

The switch defaults to off on a fresh install. Upgrades keep the previous one-finger swipe setting, including when only swiping was enabled. A live press bypasses the second hold for Drag Lock. Turn the switch off to restore long press on release and the existing Drag Lock setting.

全新安装默认关闭。升级时沿用原「单指实时长按滑动」的开关状态，原来只开滑动的用户也会同时启用实时按下和拖动。实时按下期间不进入二阶锁定。关闭开关后恢复原地松手执行长按和原有的二阶拖拽锁定设置。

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
