# OpenTouchpad v0.6.25

### 无障碍强力保活与自愈守护体系（MacroDroid 同款三层防杀，零新增依赖、零轮询低功耗） 🛡️

- **第一层：独立真前台保活服务（免 ADB，全员开箱即用）**：
  - 新增独立前台服务 `KeepAliveService`（声明 `foregroundServiceType="specialUse"`、`stopWithTask="false"`、`START_STICKY`，完整兼容 Android 8–16 / API 26–35），将原有普通通知保活升级为真正的系统前台服务，大幅提升后台进程存活优先级并支持划卡后 `onTaskRemoved()` 兜底恢复；
  - 通知栏动态适配当前状态：正常运行时提供「收起/展开面板」，无障碍断开时提供「一键重连」，开启自愈守护时提供「暂停守护」快捷按钮；
  - 新增 `KeepAliveBootReceiver`，在设备重启（`BOOT_COMPLETED`）或覆盖升级（`MY_PACKAGE_REPLACED`）后自动恢复后台保活与守护状态。

- **第二层：`WRITE_SECURE_SETTINGS` 无障碍自愈看门狗（可选增强，一次授权重启永久有效）**：
  - 新增 `AccessibilityKeepAlive` 核心模块，精准识别无障碍三态（正常运行 / 授权仍在但服务掉线的「僵尸故障态」 / 已关闭）；首页顶部状态胶囊同步支持僵尸态琥珀色预警与点击一键修复；
  - 纯事件驱动守护（仅监听 `ContentObserver` 无障碍配置变更、断连防抖回调与解锁亮屏 `ACTION_USER_PRESENT`，**零定时轮询、零 WakeLock，息屏零唤醒**）；
  - 被系统误关时无损追加补回自身（完整保留其他 App 无障碍项）；遭遇「无障碍故障/僵尸态」时自动执行短暂移出再写回重绑，强制系统无感恢复服务；
  - 内置 `SelfHealCircuitBreaker` 熔断保护（2.5 秒冷却、60 秒内最多 3 次自愈），防止异常 ROM 下反复重绑耗电，连续失败自动暂停守护并通知提醒；
  - 在设置页「后台保活与防杀加锁」卡片新增「强制保持无障碍运行」开关及诊断授权弹窗，内置 ADB 命令一键复制、Root 后台线程一键授权、立即测试重连与主流品牌（小米/澎湃、OPPO/一加、vivo、Android 13+ 受限设置）授权指引。

- **第三层：系统下拉快捷设置磁贴 (`TouchpadTileService`)**：
  - 控制中心新增 OpenTouchpad 快捷磁贴：正常运行时一键展开/收起面板；掉线或被强停后，已授 `WRITE_SECURE_SETTINGS` 时点一下即可静默重连复活，未授权时一键直达无障碍设置页。

## Install

`versionCode 138`, `versionName 0.6.25`, same signing key as before. Installs over previous versions.
