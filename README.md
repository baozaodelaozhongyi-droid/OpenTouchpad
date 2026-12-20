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

## Build / 编译

```bash
./gradlew --no-daemon test assembleRelease   # JDK 17+ & Android SDK 35 (Gradle 8.9 via wrapper)
```

## Verifying two-finger input / 验证双指输入

The [GMD workflow](.github/workflows/smoke-gmd.yml) checks interrupted previews, rotation during suspension, window replacement and delivery after release. Its API 36 experiment uses a separate virtual touchscreen to drive the pad while the service sends six successive pairs of strokes to a test view. The view records pointer IDs and relative positions. Control gestures before and after the trial must both finish cleanly.

Open the `two-finger-api36` artifact to inspect the result. A green job means the experiment ran with valid controls. Only `observed-on-emulator` indicates simultaneous input. It requires a live source contact, six completed segments, one uninterrupted pair and at least three ordered position matches. This test never changes the release backend.

`currentOnly` counts matches at the latest position of each event. `withHistory` also includes earlier samples batched into the same event. Both use a 4 px tolerance on the vector between contacts and require distinct angles at least 6° apart. `deliveryMs` measures dispatch to receipt by the view, including time spent waiting for the batch.

[GMD 工作流](.github/workflows/smoke-gmd.yml)覆盖预览中断、熄屏期间旋转、窗口重建和松手执行。API 36 实验用模拟器虚拟触屏持续拖动触控板，服务按实时旋转预览连续派发六段双指轨迹。接收视图记录触点编号与相对位置，实验前后的对照手势都必须完整结束。

下载 `two-finger-api36` 产物可查看原始记录。任务通过表示实验及对照有效。只有 `observed-on-emulator` 表示观察到了并发输入，要求源触摸仍在、六段均完成、两个触点连续且至少三个不同角度的相对位置按序匹配。实验不改变正式版的松手执行策略。

`currentOnly` 只统计各事件最新坐标的匹配数，`withHistory` 也计入同一事件批量送达的历史坐标。两者都要求双指相对向量误差不超过 4 像素，匹配角度之间至少相差 6°。`deliveryMs` 从派发计到接收视图收到事件，包含等待批量投递的时间。

## License / 许可证

GPL-3.0 (`LICENSE`). Headings use a subset of Noto Serif SC Medium (`licenses/NotoSerifSC-OFL.txt`); icons are from [Lucide](https://lucide.dev) v0.460.0 (`licenses/Lucide-ISC.txt`).
