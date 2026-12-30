# Background Keep-Alive & OEM Setup Guide / 后台保活与机型配置指南

Android OEM power managers frequently terminate background accessibility services. OpenTouchpad provides layered, battery-friendly keep-alive tools without background polling or wake locks.

各大安卓厂商的省电策略常会误杀后台无障碍服务。OpenTouchpad 提供分层、零轮询、零唤醒锁的后台保活能力，可按需组合启用。

---

## 1. Android 13+ Restricted Settings / Android 13+ 受限设置

If Android blocks enabling the OpenTouchpad accessibility toggle for a sideloaded APK:

如果侧载安装后系统提示「受限设置」并阻止开启无障碍开关：

1. Open **System Settings → Apps → OpenTouchpad** (App Info) / 打开 **系统设置 → 应用信息 → OpenTouchpad**
2. Tap **⋮** (top-right corner) → **Allow restricted settings** / 点击右上角 **⋮** → **允许受限设置**
3. Return to **Settings → Accessibility → Installed apps → OpenTouchpad** and enable it / 返回无障碍设置重新开启

---

## 2. Recommended In-App Settings / 应用内推荐保活配置

Open **OpenTouchpad → Background Keep-Alive (后台保活)**:

1. **Battery Optimization Whitelist (电池优化白名单)**: Tap to set OpenTouchpad to **Unrestricted / Don't optimize** (无限制 / 不允许优化).
2. **Ongoing Notification Keep-Alive (常驻通知栏保活)**: Runs a real foreground service (`KeepAliveService`) with a silent status bar notification and quick toggle / reconnect actions.
3. Keep **Hide from Recent Tasks (隐藏后台)** turned **OFF** if you want to lock the OpenTouchpad card in Recent Tasks.

---

## 3. Event-Driven Self-Healing Watchdog (`WRITE_SECURE_SETTINGS`) / 无障碍自愈守护

OpenTouchpad can automatically reconnect its accessibility service if the system silently kills or unbinds it (zero polling, zero wake locks, protected by a circuit breaker if repeated reconnects fail). While **Force Keep Accessibility Running** is enabled, it cannot distinguish a manual toggle-off in System Accessibility Settings from a system kill and may re-enable the service. To pause it, turn off **Force Keep Accessibility Running** in OpenTouchpad settings or tap **Pause Guard** (暂停守护) in the ongoing notification.

Grant `WRITE_SECURE_SETTINGS` **once** via ADB (persists across reboots; no computer or Shizuku needed afterward):

```bash
adb shell pm grant io.github.opentouchpad android.permission.WRITE_SECURE_SETTINGS
```

Rooted devices can alternatively use **One-Tap Root Grant (Root 一键授权)** inside the app.

### OEM Developer-Options Prerequisites for ADB / 执行 ADB 前的机型开关
- **Xiaomi / Redmi (HyperOS / MIUI)**: Enable **USB debugging (Security settings)** / 开启「USB 调试（安全设置）」
- **OPPO / OnePlus / realme (ColorOS)**: Enable **Disable permission monitoring** / 开启「禁止权限监控」
- **vivo / iQOO (OriginOS)**: Enable **Allow modifying permissions via USB** / 开启「允许通过 USB 修改权限」

---

## 4. OEM-Specific Settings / 主流国产系统保活清单

### Xiaomi / Redmi (HyperOS / MIUI)
- **Lock task**: In Recent Tasks, long-press the OpenTouchpad card and tap the **Lock** icon (or Security app → Speed up settings → Lock apps). *(Do not confuse with privacy "App Lock".)*
- **Auto-start**: App Info → enable **Auto-start** and associated startup.
- **Battery saver**: App Info → Battery saver → **No restrictions**.

- **多任务加锁**：多任务界面长按 OpenTouchpad 卡片点击「小锁」（或在手机管家 → 加速设定 → 锁定任务中勾选；注意不是系统隐私密码「应用锁」）。
- **自启动**：应用信息 → 开启「自启动」与「允许关联启动」。
- **省电策略**：应用信息 → 省电策略 → 改为「无限制」。

### vivo / iQOO (OriginOS)
- **Lock task**: Pull down the OpenTouchpad card in Recent Tasks until the lock icon appears.
- **High background power**: Settings → Battery → High background power consumption → Allow OpenTouchpad.
- **Auto-start**: Enable **Auto-start** in Permission Management.

- **多任务加锁**：多任务界面向下拉动 OpenTouchpad 卡片出现小锁。
- **后台高耗电**：系统设置 → 电池 → 后台耗电管理 → 设为「允许后台高耗电」。
- **自启动**：在系统权限管理中开启「自启动」。

### OPPO / OnePlus / realme (ColorOS)
- **Lock task**: In Recent Tasks, tap **⋮** on the card (or pull down) and choose **Lock**.
- **Battery**: App Info → Battery usage → enable **Allow background activity** and **Allow auto-launch**.

- **多任务加锁**：多任务界面点击卡片右上角「⋮」或下拉选择「锁定」。
- **耗电管理**：应用信息 → 耗电管理 → 开启「允许完全后台行为」与「允许自启动」。

### Huawei / Honor (HarmonyOS / MagicOS)
- **Lock task**: Pull down the OpenTouchpad card in Recent Tasks to lock.
- **App launch**: Settings → Apps → App launch → disable **Manage automatically** for OpenTouchpad, and manually enable **Auto-launch** and **Run in background**.
- **Battery optimization**: Search **Battery optimization** in Settings and set OpenTouchpad to **Don't allow**.

- **多任务加锁**：多任务界面下拉卡片加锁。
- **启动管理**：应用设置 → 应用启动管理 → 关闭「自动管理」，手动开启「允许自启动」与「允许后台活动」。
- **电池优化**：搜索「电池优化」将 OpenTouchpad 设为「不允许优化」。
