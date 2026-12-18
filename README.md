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

Assign a mode to a touchpad button. Tap it again to exit or select a different mode. Drag Lock and these modes share the inactivity timeout. Gestures preview while you move and play on release. Android 8–15 disables the real-time switch. On Android 16+ this build saves the preference for future use.

在触控板键位设置里添加所需动作。再次点击高亮键退出，也可以直接切换模式。双指模式和拖拽锁定共用无操作超时。滑动时预览，抬手后执行。Android 8–15 禁用实时双指开关，Android 16 及以上当前仅保存偏好。

| Mode / 模式 | Pad gesture / 触控板操作 |
| --- | --- |
| Two-finger Pan / 双指平移 | Swipe, tap or hold. Hold then move for a slow drag. 滑动平移，轻点或长按模拟双指点按，长按后滑动慢拖。 |
| Free Pinch Zoom / 双指自由缩放 | Up to enlarge, down to shrink. 上滑放大，下滑缩小。 |
| Two-finger Rotate / 双指旋转 | Right for clockwise, left for counterclockwise. 右滑顺时针，左滑逆时针。 |
| Two-finger Anchor / 双指锚点 | Pin the cursor, move to a second point, then tap or hold and drag. 按键固定第一指，移动光标定位第二指，再轻点或长按拖动。 |

## Build / 编译

```bash
./gradlew --no-daemon test assembleRelease   # JDK 17+ & Android SDK 35 (Gradle 8.9 via wrapper)
```

## License / 许可证

GPL-3.0 (`LICENSE`). Headings use a subset of Noto Serif SC Medium (`licenses/NotoSerifSC-OFL.txt`); icons are from [Lucide](https://lucide.dev) v0.460.0 (`licenses/Lucide-ISC.txt`).
