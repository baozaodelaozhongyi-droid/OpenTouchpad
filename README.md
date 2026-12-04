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

## Build / 编译

```bash
./gradlew --no-daemon test assembleRelease   # JDK 17+ & Android SDK 35 (Gradle 8.9 via wrapper)
```

## License / 许可证

GPL-3.0 (`LICENSE`). Headings use a subset of Noto Serif SC Medium (`licenses/NotoSerifSC-OFL.txt`); icons are from [Lucide](https://lucide.dev) v0.460.0 (`licenses/Lucide-ISC.txt`).
