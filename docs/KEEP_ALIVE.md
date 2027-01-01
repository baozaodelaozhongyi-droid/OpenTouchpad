# Background Keep-Alive Guide / 后台保活指南

Android power managers frequently terminate background accessibility services. OpenTouchpad provides layered, battery-friendly keep-alive tools without background polling or wake locks.

系统省电与后台清理策略常会误杀无障碍服务。OpenTouchpad 提供分层、零轮询、零唤醒锁的后台保活能力，可按需组合启用。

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

OpenTouchpad can automatically reconnect its accessibility service if the system silently kills or unbinds it (zero polling, zero wake locks, protected by a circuit breaker if repeated reconnects fail). Pair this with **Unrestricted battery**—and **Auto-start** on custom ROMs that provide it—otherwise the app cannot wake itself after being swept out of memory. While **Force Keep Accessibility Running** is enabled, it cannot distinguish a manual toggle-off in System Accessibility Settings from a system kill and may re-enable the service. To pause it, turn off **Force Keep Accessibility Running** in OpenTouchpad settings or tap **Pause Guard** (暂停守护) in the ongoing notification.

Grant `WRITE_SECURE_SETTINGS` **once** via ADB (persists across reboots and same-signed in-place updates without needing a computer or Shizuku afterward; uninstalling and reinstalling resets it):

```bash
adb shell pm grant io.github.opentouchpad android.permission.WRITE_SECURE_SETTINGS
```

Rooted devices can alternatively use **One-Tap Root Grant (Root 一键授权)** inside the app.

### ADB Developer-Options Prerequisites / 执行 ADB 前的开发者选项开关
- **Xiaomi / Redmi (HyperOS / MIUI)**: Enable **USB debugging (Security settings)** / 开启「USB 调试（安全设置）」
- **OPPO / OnePlus / realme (ColorOS)**: Enable **Disable permission monitoring** / 开启「禁止权限监控」
- **vivo / iQOO (OriginOS)**: Enable **Allow modifying permissions via USB** / 开启「允许通过 USB 修改权限」

---

## 4. Universal System Keep-Alive Checklist / 通用系统保活清单

1. **Battery & Sleep / 电池与休眠**
   - In System App Info, set battery usage to **Unrestricted / Don't optimize**, and exclude OpenTouchpad from background sleep, deep sleep, or app-freezing lists.
   - 在系统应用设置中将省电策略 / 电池用量设为「无限制 / 不优化」，并从后台休眠、深度休眠或应用速冻名单中排除。
2. **Background & Auto-Start / 后台与自启动**
   - Allow background activity. If your system offers **Auto-start**, **Associated startup**, or **App launch** controls, allow them as well (skip this on stock Android devices that do not have them).
   - 开启「允许后台活动 / 完全后台行为」；若系统提供「自启动 / 关联启动 / 应用启动管理」，一并设为允许（原生 Android 无此项可忽略）。
3. **Lock in Recent Tasks / 多任务加锁**
   - Keep **Hide from Recent Tasks** disabled in OpenTouchpad settings. Press Back to leave the app running in the background, then lock or pin its card (**Lock** / **Keep open**) in Recent Tasks to prevent one-tap cleaners from killing it. Do not confuse this with a privacy password **App Lock**.
   - 保持应用内「隐藏后台」关闭，按返回键退到后台后，在最近任务界面为 OpenTouchpad 卡片加锁（或设为保持打开），防止一键清理误杀；注意不要与隐私密码「应用锁」混淆。
4. **Updates & Quick Reconnect / 更新与重连提示**
   - Installing a same-signed update in place preserves permissions and keep-alive settings, whereas uninstalling and reinstalling resets them. You can also add the **OpenTouchpad** Quick Settings tile to reconnect in one tap if the system ever force-stops the app.
   - 同签名版本直接覆盖安装会保留上述配置与授权，卸载重装则会全部重置；也可将控制中心「触控板」磁贴添加到快捷开关，万一被强杀可一键重连。
