# OpenTouchpad Architecture / 架构说明

OpenTouchpad is a pure Android SDK Kotlin application (`minSdk = 26`, `compileSdk = 35`, zero third-party runtime dependencies) built around a strict layered Directed Acyclic Graph (DAG) that separates pure gesture/state logic from Android WindowManager and AccessibilityService APIs.

---

## 1. Layered Dependency Structure

```mermaid
flowchart TD
    subgraph Pure["Layer 1: Pure JVM State Engines & Math (Zero android.* imports)"]
        Math["*Math.kt · CursorDynamicsMath · PanelPhysicsMath · PinchMath · RadialMenuMath"]
        Models["PadAction · ButtonSlots · ButtonPages · TwoFingerMotion · ConfigBackupCodec · PrefsTypeSanitizer"]
        Engines["TouchpadGestureEngine · FloatingBallGestureEngine · RadialMenuStateEngine<br/>GestureQueueEngine · OverlayWindowRecoveryEngine · ActionButtonInteractionEngine<br/>DisplayStateSyncEngine · TwoFingerSession"]
    end

    subgraph Controllers["Layer 2: Android Service & Settings Modules (Strict DAG)"]
        SvcCtrl["io.github.opentouchpad.service.*<br/>TouchpadInputController · GestureDispatchController · LiveStrokeStream<br/>FloatingBallController · RadialMenuController · PinholeRegionController<br/>OverlayLayoutBatcher · PanelDragDeformController · PowerThermalController"]
        Assist["AccessibilityAssist · AccessibilityKeepAlive · CustomBackgroundManager"]
        SetCtrl["io.github.opentouchpad.settings.*<br/>PadSettingsSections · FloatingBallSettingsSection · SystemSettingsSections<br/>ButtonSlotEditor · RadialSlotEditor · KeepAliveSettingsController"]
    end

    subgraph Hosts["Layer 3: Android Framework Entry Points"]
        TS["TouchpadService (AccessibilityService)"]
        KAS["KeepAliveService (Foreground Service)"]
        Tile["TouchpadTileService (Quick Settings Tile)"]
        MA["MainActivity (Settings UI)"]
    end

    Hosts --> Controllers
    Controllers --> Pure
```

### Enforced Architectural Boundaries ([`RepoPolicyTest.kt`](../app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt))
- **Zero runtime dependencies**: Only `testImplementation` and `androidTestImplementation` are allowed in [`app/build.gradle.kts`](../app/build.gradle.kts).
- **Pure engines**: Listed state machines and action/config codecs must have zero `android.*` or `R.*` references so they execute rapidly on the JVM without emulators.
- **No upward concrete references**:
  - `io.github.opentouchpad.service.*` modules communicate with `TouchpadService` strictly through host interfaces/callbacks and never reference `TouchpadService`.
  - `io.github.opentouchpad.settings.*` modules never reference concrete `MainActivity` or `TouchpadService`.

---

## 2. Overlay Window & Rendering Architecture

- **Hardware-accelerated accessibility overlays**: All visible overlay windows (touchpad panel, screen cursor, floating ball, ball hint pill, touch ring, radial menu, two-finger preview) use `TYPE_ACCESSIBILITY_OVERLAY` with `FLAG_HARDWARE_ACCELERATED`.
- **Zero-GPU rotation guard**: Forced screen orientation lock mounts a 0×0 invisible `TYPE_APPLICATION_OVERLAY` window *without* `FLAG_HARDWARE_ACCELERATED` to avoid allocating a GPU surface.
- **Cursor pinhole (`PinholeRegionController`)**: On Android 13+, updates `View.setTouchableRegion` / touchable regions to open a small pinhole under the cursor when needed, with pre-throttled geometry caching.
- **Window recovery (`OverlayWindowRecoveryEngine`)**: Handles `WindowManager.updateViewLayout` failures with bounded retries, flag rollback, and safe panel reconstruction.
- **Display & power lifecycle (`DisplayStateSyncEngine`, `PowerThermalController`)**: Coordinates screen-off / screen-on / user-present / rotation transitions, preventing stale landscape bounds or premature panel rebuilds while the display is off.

---

## 3. Gesture Injection & Android 16+ Live Pipeline

1. **Standard release-mode pipeline (Android 8–15 & fallback)**:
   - `TouchpadInputController` → `TouchpadGestureEngine` / `TwoFingerSession` compute pointer kinematics and preview paths while the user drags.
   - `GestureDispatchController` + `GestureQueueEngine` serialize `AccessibilityService.dispatchGesture()` calls, temporarily toggling `FLAG_NOT_TOUCHABLE` via `OverlayTouchability` with rollback guards so injected taps/swipes pass cleanly to underlying apps.
2. **Opt-in live gesture pipeline (Android 16+)**:
   - Opted-in modes default to a 250 ms hold unless the user saved a custom value. The timer counts time already spent delivering DOWN and setting up the preview. The pad requests unbuffered input when a live single press latches or a live two-finger mode sees DOWN. The single-press subscription ends on lift, interruption or failure. `TwoFingerMotion` computes pixel endpoints directly for live input and builds the preview paths once per display frame.
   - `AndroidLiveStrokeSink` requests 1 ms segments. Each continuation starts at the last submitted pixel of each pointer. `LiveStrokeStream` chains a second segment immediately. With two outstanding segments, it waits until 3 ms after the last submission before filling the third slot. A single asynchronous main-thread timer retries an early sample at the deadline. New input replaces the unsent point without postponing the timer. A callback can free the stream sooner. Lifting submits the final position immediately, even with three segments pending.
   - Live results retire the chain through their own sequence number on the service main thread, so late callbacks cannot rewind the contact. The API 36 debug probe compares isolated, spaced and back-to-back moves against the previous fixed 3 ms continuation delay. It logs dispatch intervals, endpoint event timestamps and arrival at the target view. A separate trial measures the delay from pad DOWN to dispatch and target long-click recognition.
   - Falls back cleanly to standard release execution if the starting coordinates overlap the panel or the injector is busy; interrupted live gestures are never replayed.

---

## 4. Accessibility Assistance & Keep-Alive

- **`AccessibilityAssist`**: Main-thread-confined coordinator for optional assistive modules (target snap & deceleration, hover auto-click, edge relay dragging, tilt fine adjustment, adaptive panel positioning, Android 12+ on-device offline voice commands, external HID/switch key filtering, single-stroke recorded gesture shortcuts, advanced haptics, screen-reader focus requests, and interruption notifications).
- **`AccessibilityKeepAlive` & `KeepAliveService`**: Combines a `specialUse` foreground service (`stopWithTask="false"`), boot/package-replace receivers (`KeepAliveBootReceiver`, `ServiceRecoveryReceiver`), and an event-driven `WRITE_SECURE_SETTINGS` watchdog protected by `SelfHealCircuitBreaker` (zero polling, zero wake locks).

---

## 5. Verification & Quality Gates

| Layer | Mechanism | Enforcement |
| --- | --- | --- |
| Policy & DAG invariants | `RepoPolicyTest.kt` (47 JVM unit test files total) | Every `testDebugUnitTest` run |
| Pure unit coverage | Kover (`app/build.gradle.kts`) | Line `>= 92%`, Branch `>= 76%` |
| Static checks | Android Lint (`lintDebug`) | `abortOnError = true` |
| Release R8 smoke | `scripts/ci_release_apk_smoke.sh` on API 35 | Every `build.yml` run |
| Multi-API UI/Render/E2E | `smoke-gmd.yml` (19 instrumentation test files across API 28, 31, 35 Phone & Tablet) | Merged JaCoCo Line `>= 95%` |
| Android 16 coexistence | `scripts/ci_two_finger_probe.py` on API 36 emulator via gRPC virtual touch | `two-finger-api36` job in `smoke-gmd.yml` |

### Testing live input on older Android versions

Enable `probe_legacy_live` in the GMD Smoke Tests workflow to include API 26–35 and run the same seven observations on API 36. A push with `[probe-legacy-live]` in its head commit message also enables the matrix. Only the older emulator jobs set `-PprobeLegacyLive=true` for their debug builds. Release builds keep the API 36 minimum for live input.

Each `two-finger-api<N>` artifact contains a two-contact control without competing touch, an injection during virtual touchscreen input, and a recovery control. The host then exercises rotation, zoom, pan, anchored movement, swipe, long-press drag and stationary long press in separate instrumentation processes. Read the `beforeLift`, `afterLift` and `result` lines together. A successful job means the measurements completed. Only `live-observed` confirms that the source stayed down, the target reversed direction for moving tests, and the gesture ended once on release. Each long-press case also requires one Android long-click callback.

### Comparing input routes on Android 15 and 16

Enable `probe_input_routes` on GMD Smoke Tests or include `[probe-input-routes]` in the push's head commit message. The `input-routes-api35` and `input-routes-api36` artifacts contain the raw results. Each case runs in an isolated instrumentation process. The host sends virtual touchscreen events to the pad window, where a test listener replaces the normal gesture engine. These experiments measure platform behavior independently of production settings.

- `sameDisplay` and `otherDisplay` compare continued contacts with no finger, a stationary finger and a moving finger. The latter routes input to a test Presentation on a separate, non-mirroring virtual display. For each moving trial, check the source MOVE count, callbacks, target transitions and matched endpoints together. A clean transition sequence alone does not prove tracking. The release phase requests a physical lift before the last continuation.
- `visibleDisplay` renders a test Presentation into a TextureView on the phone. It drives a native SeekBar using injected strokes, samples the host texture for alternating colors, and ends the contact after physical release. The launch preflight only checks whether the ordinary main activity could be started on that display. No existing app is moved or mirrored.
- `shortSwipes` first verifies a normal swipe on a native ScrollView. It then records the scroll deltas, cancellations and child clicks for individual swipes, a two-part swipe and a non-clickable child. Each attempt requests 180 pixels of finger travel. Scroll inertia can carry over between attempts.
- `widgets` addresses only the test application's labeled SeekBar and ScrollView. It reads the actual widget values after accessibility actions. Widget actions do not establish general touch support.

The workflow checks that measurements were collected. A negative platform capability is a valid observation.
