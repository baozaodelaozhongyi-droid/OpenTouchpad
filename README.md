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

Assign **Two-finger mode** to one pad button. Press it again to exit. Moving the cursor and changing the anchor do not inject touches. The mode stays active while idle. Android 8–15 disables the real-time switch. On Android 16+ this build saves the preference for future use. In both cases gestures preview as you move and play on release.

在触控板键位设置中添加 **双指模式**，再按一次高亮键退出。移动光标、设定或取消锚点都不会向应用发送触摸。双指模式不会因闲置而退出。滑动时预览，抬手后执行。Android 8–15 禁用实时双指开关，Android 16 及以上当前仅保存偏好。

| State / 状态 | Pad gesture / 触控板操作 |
| --- | --- |
| Default / 默认 | Move the cursor freely. Tap for a two-finger tap or double-tap to pin the first finger. Hold for a long press or drag after the first vibration to pan. 滑动移动光标，轻点模拟双指轻点，双击定锚。第一次震动后松手执行双指长按，拖动则平移。 |
| Anchor / 锚点 | Move the second finger, then tap, hold or hold and drag. Double-tap to unpin. 移动第二指后轻点、长按或长按拖动。双击拔锚。 |
| Zoom & Rotate / 缩放旋转 | Hold still in Default until the second vibration. Drag in any 360° direction to move finger 2 while finger 1 mirrors symmetrically around the center (straight drags lock to pure zoom within ±12°). 默认态按住至第二次震动，360° 任意方向拖动第二指，第一指围绕中心对称镜像移动（±12° 内直线拖动锁定纯缩放，超过后解锁旋转）。 |

Zoom & rotate stays selected after release. Tap once to return to Default. 缩放旋转松手后可连续调节，轻点一次回到默认态。

## Build / 编译

```bash
./gradlew --no-daemon test assembleRelease   # JDK 17+ & Android SDK 35 (Gradle 8.9 via wrapper)
```

## License / 许可证

GPL-3.0 (`LICENSE`). Headings use a subset of Noto Serif SC Medium (`licenses/NotoSerifSC-OFL.txt`); icons are from [Lucide](https://lucide.dev) v0.460.0 (`licenses/Lucide-ISC.txt`).
