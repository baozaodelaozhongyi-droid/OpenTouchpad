# OpenTouchpad v0.6.28

### 核心服务与算法全面模块化重构 🧱

本次版本聚焦内部架构治理与可维护性升级，保持全部交互手感、热路径零分配与零第三方运行时依赖特性不变，便于开展全量真机回归测试：

- **主服务分层模块化（`io.github.opentouchpad.service`）**：将原 `TouchpadService`（8,485 行 / 312 个可变状态）按单向无环分层架构抽离为 **14 个独立控制器**，主服务瘦身至 **3,225 行（-62%）**、可变字段减少 **75%**：
  - **系统级优化层**：`HotPrefsCache`、`PowerThermalController`、`TorchStateController`、`TouchpadBgMemoryController`、`TouchRingOverlayController`、`OverlayLayoutBatcher`、`PinholeRegionController`；
  - **执行管线与守护层**：`GestureQueueEngine`、`GestureDispatchController`（含拖拽锁与连击合并重放）、`RotationGuardController`；
  - **交互子系统与过渡层**：`RadialMenuController`、`FloatingBallController`、`BallHintPillController`、`PanelTransitionController`，均通过显式窄 `Host` 接口交互，消除跨模块状态污染与生命周期遗漏清理风险。
- **纯数学与物理算法同包领域拆分**：将原 6,222 行 `TouchpadMath.kt` 及 209 条单元测试无损拆分为 7 个同包领域文件与对应测试类（`TouchpadMath`、`FloatingBallMath`、`RenderEffectsMath`、`PanelPhysicsMath`、`GestureReliabilityMath`、`CursorDynamicsMath`、`RadialMenuMath`）。
- **自动化架构护栏与状态机单测升级**：
  - `RepoPolicyTest` 扩展为全目录扫描硬件加速叠加窗规则，并新增静态反依赖检查锁死 `service/` 单向分层；
  - 新增 4 套服务层 JVM 单元测试（`GestureQueueEngineTest`、`ServiceOptimizationControllersTest`、`RadialMenuLogicTest`、`FloatingBallLogicTest`，共 +1,403 行），全面覆盖穿透时序、针孔快路径、看门狗恢复与息屏/拆窗防死锁。

## Install

`versionCode 141`, `versionName 0.6.28`, same signing key as before. Installs over previous versions.
