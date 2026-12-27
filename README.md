<div align="center">

<img src="assets/branding/ic_launcher-playstore-512.png" alt="OpenTouchpad Icon" width="108" height="108" />

# OpenTouchpad

**Offline Android accessibility touchpad, precision on-screen cursor, floating ball, and customizable action buttons for one-handed or limited-mobility use.**

[![Latest Release](https://img.shields.io/github/v/release/baozaodelaozhongyi-droid/OpenTouchpad?label=Release&color=E05A36)](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/releases/latest)
[![Build](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/workflows/build.yml/badge.svg)](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/workflows/build.yml)
[![GMD Smoke Tests](https://img.shields.io/github/actions/workflow/status/baozaodelaozhongyi-droid/OpenTouchpad/smoke-gmd.yml?label=GMD%20E2E)](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/workflows/smoke-gmd.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Android API 26+](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84)](app/build.gradle.kts)

**English** · [简体中文](README_ZH.md)

</div>

---

## Why OpenTouchpad?

- **Built for one-handed and assistive reachability**: Control an entire phone or tablet screen from a compact, draggable, resizable touchpad and floating ball without stretching your thumb.
- **Strictly offline & zero dependencies**: Pure Android SDK Kotlin codebase with **no `INTERNET` permission**, no ads, no analytics, no accounts, and no third-party runtime libraries. Every constraint is continuously enforced by [automated policy tests](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt).
- **Android 16 `accessibilityDataSensitive` ready**: Android 16 blocks `AccessibilityService.dispatchGesture()` on sensitive screens (permission dialogs, Developer options, account pages) unless the service declares `android:isAccessibilityTool="true"`. OpenTouchpad declares `android:isAccessibilityTool="true"` in [`accessibility_service_config.xml`](app/src/main/res/xml/accessibility_service_config.xml) as a genuine offline assistive tool ([Android Developers blog](https://developer.android.com/blog/posts/enhancing-android-security-stop-malware-from-snooping-on-your-app-data)).

---

## Core Features

### On-Screen Touchpad & Precision Cursor
- **Dynamic cursor physics**: Adjustable sensitivity, speed-adaptive Dynamic Pointer Multiplier, cursor start deadzone, low-speed smoothing, and screen-edge micro-haptics.
- **Fine dragging & Drag Lock**: Stage-1 long-press custom swipes (with inertial flicks or release-settle damping), plus Stage-2 Drag Lock (via button or two-stage hold) with customizable grab-hand size/opacity and drop-tap protection.
- **Cursor pinhole pass-through**: On Android 13+, opens a small touchable pinhole under the cursor when needed so taps can pass cleanly without moving the panel out of the way.
- **Independent appearance controls**: Separate touchpad opacity (down to `0%` zero-overdraw invisible touch surface) and button opacity, custom hex colors, Material You dynamic theming (Android 12+), and local custom wallpapers with focus alignment.

### Customizable Multi-Page Action Buttons
- **Flexible layouts**: Choose from 4, 8, 12, 16, or 18-button presets, or build a **Custom Layout** with per-edge button counts, draggable capsule width dividers, corner-seam ownership, presets, and left/right mirroring.
- **Multi-page key ring**: Add multiple button pages with optional auto-return to Page 1 after single actions (and inactivity auto-return for scrolling/volume/zoom).
- **Rich action catalog**: Tap, Long Press, Drag Lock, continuous Pinch Zoom In/Out, directional scroll/page-turn, Back/Home/Recents/Last App, Notifications, Quick Settings, Lock Screen, Power Menu, Screenshot, Flashlight, Volume & Media controls, Screen Rotation Lock, and more.

### Floating Ball & Radial Quick Tools
- **Rich floating-ball gestures**: Single tap, double tap, two-stage long press, 4- or 8-direction Stage-1 and Stage-2 swipes (Hybrid / Distance / Hold trigger), continuous repeat on hold, magnetic/locked/free swipe rails, smart sector allocation, and anti-occlusion hint pills.
- **Radial Quick Tools**: Configurable circular quick-tool menu around the floating ball supporting tap, drag-pie, or hybrid selection with automatic screen-edge adaptation.

### Single-Finger Two-Finger Simulation & Android 16+ Live Gestures
Assign any of the four modes to separate panel buttons (mutually exclusive with each other and Drag Lock; stays active across lifts and idle time):

| Pad button | Gesture behavior |
| --- | --- |
| **Two-finger pan** | Slide to move the cursor freely. Hold and drag to pan both fingers together. |
| **Two-finger zoom** | Slide in any 360° direction for symmetric straight-line zoom without rotation. Hold and slide to move the zoom center. |
| **Two-finger rotate** | Drag right for clockwise or left for counterclockwise, up to 360° at fixed spacing. |
| **Two-finger anchor** | Pin finger 1 immediately at the cursor. Slide to position finger 2 freely. Hold and drag to move only finger 2. |

- **Android 8–15**: Drags preview live as you move and execute accurately on release (platform limitation: physical touch interrupts accessibility gesture injection). In Pan and Anchor, tap sends an immediate two-finger tap on release, or hold and lift for a two-finger long press.
- **Android 16+ live gestures (opt-in)**:
  - Enabling either mode sets its default hold time to 250 ms from touch down. Custom hold times take precedence. The target app still applies its own long-press timer after it receives the press.
  - Both modes request 1 ms gesture segments. A second movement can follow immediately. With two segments awaiting callbacks, a third may follow 3 ms after the last submission. The service keeps the latest unsent position and submits the final lift immediately. Actual response time also depends on Android, the target app and the display.
  - **Live one-finger swipe and drag** (*Touchpad Panel → Touch & Feedback*): Hold the pad with the cursor outside the panel until the first vibration, then move immediately to swipe or wait for long press and drag; lift to release.
  - **Real-time two-finger gestures** (*Touchpad Panel → Two-Finger Mode*): Sends movement before the next preview frame. Zoom mirrors symmetrically along any starting drag angle; Pan and Anchor hide trails during live drags. Falls back cleanly to release execution if starting over the panel or when the injector is busy.

### Opt-In Accessibility Assistance
Located under **Accessibility assistance** (all off by default, designed for limited-mobility and alternative-input scenarios):
- **Target snap and deceleration** uses accessibility nodes to highlight controls, slow the pointer and help with near misses. Tune the strength, braking and outer radius independently. By default, **Predict the intended target** pulls toward the predicted control during motion, even if another control is closer. A confident approach starts pulling earlier. Crowding or uncertainty reduces both reach and pull. Prediction treats the outer radius as a baseline. The default 12 dp can extend to 21 dp in open space, with a 24 dp cap for all settings. Click correction stays within the configured radius. Setting it to 0 dp disables exterior assistance. Moving away or lifting your finger stops it. Turn prediction off for low-speed attraction from all directions and centering on lift.
- **Adaptive tremor stabilization** can run independently. With predictive snap, a confident lock steadies the pointer inside a small control. The filter can still correct a final shake on lift.
- **Auto-click on hover** (rest a finger on the pad to click after a configurable delay)
- **Edge relay dragging** during Drag Lock for long drags across large screens
- **Tilt fine adjustment** & **Adaptive panel position** (via gravity sensor / accelerometer)
- **Offline voice commands** (Android 12+ on-device `SpeechRecognizer` with local language model; requests microphone only when enabled)
- **External switch / HID input** (map up to four physical/HID keys, e.g. `F8`–`F11`)
- **Recorded single-stroke gesture shortcuts**, **Advanced haptic feedback**, **Screen reader focus assistance**, and **Service interruption reminder**

### Background Keep-Alive, Quick Tile & Offline Backup
- **Quick Settings Tile**: Expand/collapse the panel or inspect/reconnect the service straight from the notification shade.
- **Background Keep-Alive**: Optional foreground notification service, battery-optimization whitelist shortcut, event-driven `WRITE_SECURE_SETTINGS` self-healing watchdog (zero polling, zero wake locks, circuit-breaker protected), and built-in OEM keep-alive tips. See [docs/KEEP_ALIVE.md](docs/KEEP_ALIVE.md).
- **Portable JSON config backup**: Export and import all portable settings locally via Android's Storage Access Framework (SAF) with validation and repair prompts.

---

## Installation

1. Download the signed APK (`OpenTouchpad-vX.Y.Z.apk`) from [GitHub Releases](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/releases/latest) (or follow updates automatically with [Obtainium](docs/VERIFICATION.md#obtainium-setup)).
2. *(Recommended)* Verify the `.sha256` checksum and signing certificate fingerprint — see [docs/VERIFICATION.md](docs/VERIFICATION.md).
3. On **Android 13+**, sideloaded APKs require: **Settings → Apps → OpenTouchpad → ⋮ (top-right) → Allow restricted settings** before Android lets you enable accessibility.
4. Enable **Settings → Accessibility → Installed apps → OpenTouchpad**.
5. On OEM ROMs (HyperOS / OriginOS / ColorOS / HarmonyOS / MagicOS), follow [docs/KEEP_ALIVE.md](docs/KEEP_ALIVE.md) to prevent background termination.

### Official Release Signing Certificate (SHA-256)

```text
46:DD:28:DC:2C:82:73:2A:E3:1A:97:E2:39:FC:EF:5C:00:DB:B0:39:3E:B2:C9:A8:37:28:7E:EC:8D:B9:BD:6E
```

All official releases use this fixed signing key so new versions install directly over previous ones.

---

## Permissions Overview

OpenTouchpad **never** requests `INTERNET`, network state, location, or advertising ID permissions. Full details are in [PRIVACY.md](PRIVACY.md).

| Permission / Capability | Required? | Purpose |
| --- | --- | --- |
| `BIND_ACCESSIBILITY_SERVICE` (`isAccessibilityTool="true"`) | Core | Draw overlays, inject touch gestures, detect soft keyboard / target nodes, and filter external keys only when switch input is enabled |
| `VIBRATE` | Optional | Tactile feedback for clicks, long-press stages, edge hits, and assistance cues |
| `POST_NOTIFICATIONS` / `FOREGROUND_SERVICE_SPECIAL_USE` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` / `RECEIVE_BOOT_COMPLETED` | Optional | Foreground keep-alive notification, quick controls, and reboot recovery |
| `SYSTEM_ALERT_WINDOW` | Optional | Requested on demand only if you use forced screen rotation lock |
| `RECORD_AUDIO` | Optional | Requested on demand only if you enable **Offline voice commands** (Android 12+ on-device recognizer only) |
| `WRITE_SECURE_SETTINGS` | Optional (ADB/Root) | One-time user grant for event-driven accessibility self-healing watchdog |

---

## Build & Verification

Requirements: **JDK 17+** and **Android SDK 35** (Gradle 9.9.4 via `./gradlew`, checksum-verified in [`gradle-wrapper.properties`](gradle/wrapper/gradle-wrapper.properties)).

```bash
./gradlew --no-daemon test koverVerify lintDebug assembleRelease
```

- **Automated CI**:
  - [`build.yml`](.github/workflows/build.yml): JVM unit tests (including policy & DAG invariants), Kover coverage gates (92% line / 76% branch), Android Lint, Release APK build, and R8 release smoke test on an Android 15 (API 35) emulator.
  - [`smoke-gmd.yml`](.github/workflows/smoke-gmd.yml): Multi-API instrumentation suite across API 28, API 31, API 35 (Phone & Pixel Tablet), merged JaCoCo coverage gate (`>= 95%` lines), and an **API 36 virtual-touchscreen probe** (`two-finger-api36` artifact) verifying simultaneous physical touch and live accessibility gesture injection.
  - [`release.yml`](.github/workflows/release.yml): Validates the Gradle wrapper, verifies semver tag / `versionName` / changelog parity, runs tests + Kover + Lint, signs the APK with the fixed release keystore, generates `.sha256` + SLSA build provenance attestations (`gh attestation verify`), and publishes to GitHub Releases.

---

## Documentation

| Document | Description |
| --- | --- |
| [README_ZH.md](README_ZH.md) | 简体中文完整说明 |
| [docs/KEEP_ALIVE.md](docs/KEEP_ALIVE.md) | OEM keep-alive guide & ADB `WRITE_SECURE_SETTINGS` setup |
| [docs/VERIFICATION.md](docs/VERIFICATION.md) | APK signature verification, Obtainium setup, and reproducible builds |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Codebase architecture, layered DAG, and testing strategy |
| [PRIVACY.md](PRIVACY.md) | Offline privacy policy & data handling commitment |
| [SECURITY.md](SECURITY.md) | Security policy & private vulnerability disclosure |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Contributing guidelines & development workflow |
| [CHANGELOG.md](CHANGELOG.md) | Release history overview & links to per-version notes |

---

## License & Credits

- Licensed under the **GNU General Public License v3.0** ([LICENSE](LICENSE)).
- Headings use a bundled subset of **Noto Serif SC Medium** ([`licenses/NotoSerifSC-OFL.txt`](licenses/NotoSerifSC-OFL.txt)).
- Icons are from **[Lucide](https://lucide.dev) v0.460.0** ([`licenses/Lucide-ISC.txt`](licenses/Lucide-ISC.txt)).
