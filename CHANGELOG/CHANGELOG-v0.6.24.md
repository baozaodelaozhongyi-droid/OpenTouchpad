# OpenTouchpad v0.6.24

### 紧急修复 🛠️

- **修复 v0.6.23 展开/启动/移动面板后触控板与光标无响应问题**：
  - 移除 `TouchpadService` 中误判静态化的 `panelLocationDirty` 与 `radialMenuOverlayOffsetCached` 屏幕坐标缓存，恢复实时读取内存级 `getLocationOnScreen()`，彻底消除悬浮球展开过渡动画（`scale = 0.2f`）或异步 `updateViewLayout` 重排期间锁死错误坐标、导致触控板落点判定全部被过滤（`padTouchIgnored = true`）的回归；
  - 在 `RepoPolicyTest` 补入静态策略防回归校验，确保面板屏幕坐标始终实时读取。
- **Android 8–14 兼容性加固**：
  - 将 API 35 LTPO 帧率投票逻辑隔离到独立 `@TargetApi(35)` 实现类 `Api35FrameRateImpl`，避免低版本系统加载视图时触发 ART 软校验。

## Install

`versionCode 137`, `versionName 0.6.24`, same signing key as before. Installs over previous versions.
