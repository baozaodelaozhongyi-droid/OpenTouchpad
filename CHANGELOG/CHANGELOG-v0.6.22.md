# OpenTouchpad v0.6.22

### P0 功耗与发热深度优化（零功能缩水） ⚡

- **全可见悬浮窗启用硬件加速管线**：
  - 为触控板面板、悬浮球、点击火花光环、悬浮球提示胶囊、环形工具栏及划选标题窗全部补齐 `FLAG_HARDWARE_ACCELERATED`，将默认液态玻璃材质、3D 倾斜形变与粒子动效从主线程 CPU 软件光栅化卸载至 GPU 硬件管线，并使面板拖拽时的 `LAYER_TYPE_HARDWARE` 纹理缓存真正生效；
  - 0×0 隐形屏幕方向锁窗保持不启用硬件加速，避免分配多余 GPU Surface；同步在 `RepoPolicyTest` 落库自动化策略门禁防止后续回归。
- **无障碍窗口事件全态动态收敛 & 输入法突发防抖**：
  - 在息屏、悬浮球态（手动收起）、横屏自动隐藏（看视频/游戏）及关闭「键盘弹出自动收起」且非键盘收起态时，动态将 `eventTypes` 置 0 并清除 `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`，同步消除本进程与 `system_server` 交互窗口树的无效唤醒；
  - 对输入法弹出/收起期间的突发 `TYPE_WINDOWS_CHANGED` 增加 50ms 合并防抖，亮屏自动同步校验还原状态，完整保留键盘自动收起与还原体验。
- **手电筒状态监听按需生命周期**：
  - 按实际动作绑定分级管理 `CameraManager.TorchCallback`：未绑定时零 `cameraserver` 连接；仅在环形快捷工具栏内存在时，仅菜单打开瞬间注册、关闭即注销；直接绑定按键或球手势时仅亮屏期保持同步、息屏自动注销，消除日常扫码/拍照/人脸解锁唤醒服务。
- **交互热路径定点收敛**：
  - 消除 `CursorArrowView` 每次按下触控板前 150ms 无视觉变化期的 120Hz `Choreographer` 空转循环；
  - 修复 `PressFeedback` 零角度守卫冗余赋值并跳过 240Hz 移动期间的重复属性配置检查；
  - `ThemePalette.resolveSettingsTheme` 改为按需惰性解析动态强调色，避免非动态主题触发冗余 `WallpaperManager` IPC；
  - `PadAction.fromId()` 升级为 O(1) 哈希表查找，并补全全部 P0 状态机边界单元测试。

## Install

`versionCode 135`, `versionName 0.6.22`, same signing key as before. Installs over previous versions.
