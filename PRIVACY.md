# Privacy Policy / 隐私政策

**Effective date / 生效日期:** 2026-12-21  
**Application / 应用名称:** OpenTouchpad (`io.github.opentouchpad`)

---

## English

### 1. Zero Network Access & Zero Data Collection
OpenTouchpad is a **strictly offline** Android accessibility application:
- It does **not** declare `android.permission.INTERNET`, network state, Wi-Fi state, location, or advertising ID permissions.
- It contains **zero** third-party runtime libraries, analytics SDKs, crash reporters, ad networks, or cloud accounts.
- No personal data, screen content, keystrokes, audio, or usage telemetry ever leaves your device.
- This invariant is enforced automatically on every build by [`RepoPolicyTest.manifestDeclaresNoNetworkOrTrackingPermissions`](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt) and [`RepoPolicyTest.appBuildGradleHasZeroRuntimeDependencies`](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt).

### 2. Local-Only Data Storage
All data created or selected by you remains on your device (subject to Android's own OS-level backup/device-transfer settings below and any external Storage Access Framework provider you choose):
- **Preferences (`SharedPreferences`)**: Touchpad geometry, button layouts, cursor settings, floating-ball bindings, and gesture shortcut action bindings (`assistGesture_*`) are stored locally in app-private storage (`opentouchpad.xml`).
- **Recorded gesture shapes**: Drawn gesture stroke templates are stored separately in an app-private file (`assist-gestures` under `filesDir`), not inside `opentouchpad.xml`. Deleting a gesture removes both its shape and binding; resetting preferences or importing a JSON backup clears or replaces preference bindings while retaining local shape files—importing a valid binding with the same gesture name still activates that action (with explicit confirmation before adding or changing bindings for existing local shapes), and only shapes without a valid binding remain inactive until you rebind or delete them.
- **Android Backup & Device Transfer**: Standard Android backup/device-transfer rules (`backup_rules.xml` / `data_extraction_rules.xml`) use an explicit allowlist containing only `opentouchpad.xml` and `assist-gestures`. Custom wallpapers, `tmp/` staging files, and any leftover temporary files under `filesDir` are never backed up or transferred.
- **Custom wallpapers**: Images you pick via the system photo picker are decoded and saved locally in app-private storage. Removing them deletes the local copies.
- **Configuration export/import (JSON)**: JSON backups include portable preferences only (including gesture shortcut action bindings, **not** recorded gesture shape files in `assist-gestures` or custom wallpapers), and are read or written only at the location you explicitly choose through Android's Storage Access Framework (SAF). The selected SAF document provider may be local or cloud-backed, so storage and sync of exported files depend on the provider you choose.

### 3. Sensitive Permissions & Capabilities
Because OpenTouchpad is an assistive touch tool, it requests sensitive system capabilities solely for on-device functionality:

- **Accessibility Service (`BIND_ACCESSIBILITY_SERVICE`, `isAccessibilityTool="true"`)**:
  - Used to render the touchpad/cursor overlays, inject touch gestures (`dispatchGesture`), detect soft-keyboard visibility (`flagRetrieveInteractiveWindows` / `typeWindowsChanged`), optionally inspect clickable target bounds for target snapping or screen-reader focus assistance, and optionally receive physical key events when **External switch / HID input** is explicitly enabled by the user while unlocked.
  - OpenTouchpad never logs, stores, or transmits text, passwords, or screen contents.
- **Microphone (`RECORD_AUDIO`, optional, requested at runtime only when enabled)**:
  - Requested **only** if you explicitly turn on **Offline voice commands**.
  - Uses Android 12+ on-device speech recognition (`SpeechRecognizer.createOnDeviceSpeechRecognizer`) with a locally installed language model. OpenTouchpad does not record audio files or transmit audio anywhere.
- **Display over other apps (`SYSTEM_ALERT_WINDOW`, optional, requested on demand)**:
  - Used **only** if you invoke forced screen rotation lock, via a 0×0 invisible orientation guard window.
- **Modify secure system settings (`WRITE_SECURE_SETTINGS`, optional, granted manually via ADB/Root)**:
  - Used **only** when **Force Keep Accessibility Running** is enabled, to detect and re-enable OpenTouchpad's own accessibility service entry if the OS disconnects it.
- **Sensors (`ACCELEROMETER` / gravity, optional)**:
  - Accessed **only** when **Tilt fine adjustment** or **Adaptive panel position** is explicitly enabled, processed purely in memory.

### 4. Contact
Questions regarding privacy can be raised via [GitHub Issues](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/issues).

---

## 简体中文

### 1. 彻底离线，零数据收集
OpenTouchpad 是一款**完全离线运行**的安卓无障碍辅助应用：
- **不申请** `INTERNET`、网络状态、Wi-Fi 状态、定位或广告 ID 等任何网络与追踪权限。
- 正式版 APK **零第三方运行时依赖**，无统计分析 SDK、无崩溃上报服务、无广告、无账号体系。
- 任何个人数据、屏幕内容、按键输入、语音音频或使用行为都不会离开你的设备。
- 上述红线由自动化策略测试 [`RepoPolicyTest`](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt) 在每次 CI 构建中强制校验。

### 2. 仅本地存储的数据
你配置或选择的所有数据由本应用保存在设备本地（系统级备份与换机迁移遵循下方 Android 系统规则，外部读写取决于你选择的系统文件提供方）：
- **应用偏好设置（`SharedPreferences`）**：触控板尺寸、按键布局、光标与悬浮球参数，以及快捷轨迹的动作绑定关系（`assistGesture_*`）存储在应用私有目录的 `opentouchpad.xml` 中。
- **录制的快捷轨迹形状**：绘制的轨迹形状模板单独保存在应用私有文件目录的 `assist-gestures`（`filesDir/assist-gestures`）中，而非 `opentouchpad.xml`。删除轨迹会同时删除形状与绑定；重置偏好设置或导入 JSON 备份会清空或替换偏好中的绑定关系并保留本地形状文件——若导入的备份包含同名有效绑定，该轨迹仍会启用对应动作（涉及本机已有轨迹的新增或变更绑定时会在导入前明确提示确认），只有无有效绑定的形状不会触发动作，直到重新绑定或删除。
- **系统备份与设备迁移**：标准 Android 系统备份与设备迁移规则（`backup_rules.xml` / `data_extraction_rules.xml`）采用显式白名单，仅包含 `opentouchpad.xml` 和 `assist-gestures`（录制的轨迹形状文件）。自定义壁纸、`tmp/` 暂存目录及 `filesDir` 下的任何遗留临时文件都不会被备份或迁移。
- **自定义底图**：你通过系统相册挑选的触控板或设置页壁纸仅在本地解码保存于应用私有存储，点击清除即删除本地文件。
- **JSON 配置导出/导入**：JSON 备份仅包含可迁移的偏好设置（包含快捷轨迹的动作绑定，**不包含** `assist-gestures` 轨迹形状文件或自定义壁纸），且仅在你手动通过系统文件选择器（SAF）指定的位置读写；你选择的文档提供方可能是本地存储，也可能是云盘等第三方服务，导出文件的去向取决于你的选择（应用本身仍保持零网络权限）。

### 3. 敏感权限与系统能力用途说明
作为无障碍触控工具，OpenTouchpad 仅在实现本地交互功能所必需的范围内使用以下系统能力：

- **无障碍服务（`BIND_ACCESSIBILITY_SERVICE`，声明 `isAccessibilityTool="true"`）**：
  - 用于显示悬浮触控板与光标、注入触摸手势（`dispatchGesture`）、感知软键盘弹出以自动最小化、在用户主动开启时获取控件边界用于「目标吸附」或「读屏焦点协同」，以及仅在用户主动开启「外接开关 / HID 输入」且屏幕解锁时响应物理按键。
  - 应用绝不记录、存储或上传任何文本、密码或屏幕内容。
- **麦克风（`RECORD_AUDIO`，可选，仅开启功能时动态申请）**：
  - **仅在**你主动开启「离线语音指令」时申请。
  - 仅调用 Android 12+ 设备端本地语音识别服务与本机语言模型，不保存录音文件，也不做任何网络传输。
- **显示在其他应用上层（`SYSTEM_ALERT_WINDOW`，可选，按需申请）**：
  - **仅在**你主动使用「全局强制屏幕方向锁定」时用于挂载 0×0 不可见方向约束窗口。
- **修改安全系统设置（`WRITE_SECURE_SETTINGS`，可选，由用户通过 ADB/Root 手动授权）**：
  - **仅在**开启「强制保持无障碍运行」时，用于检测并自动重连 OpenTouchpad 自身的无障碍服务条目。
- **传感器（重力/加速度计，可选）**：
  - **仅在**开启「倾斜精细微调」或「自适应面板位置」时在内存中实时读取，不落盘。

### 4. 联系方式
如有任何隐私相关疑问，请在 [GitHub Issues](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/issues) 中提出。
