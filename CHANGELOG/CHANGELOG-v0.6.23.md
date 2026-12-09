# OpenTouchpad v0.6.23

### P1 + P2 渲染热路径、自适应功耗与 I/O 带宽深度优化（零功能缩水） ⚡

#### P1：热路径零分配渲染与高频 IPC 削减
- **液态玻璃着色器零分配矩阵复用**：
  - `TouchpadSurfaceView` 与 `BubbleDrawable` 改为缓存单位长度 `LinearGradient`/`RadialGradient` 着色器，3D 按压倾斜、尺寸变化与按钮透明过渡时仅原地更新 `Shader.setLocalMatrix()` 与 `Paint.alpha`，消除 60–120Hz 交互期间每帧反复创建/销毁原生 Skia Shader 对象导致的 JNI 分配与 GC 抖动。
- **点击/长按特效预烘焙与闲置显存释放**：
  - `TouchRingView` 为稳态旋转长按光环预烘焙位图缓存（长按阶段单帧绘制命令降至 1 次旋转 `drawBitmap`），并用闭合新月形 `Path` 填充替代 20–30 次分段圆帽 `drawArc` 调用，三角火花复用单位 `Path`；
  - 补齐系统关闭动画 (`ValueAnimator.areAnimatorsEnabled()`) 与不可见停帧守卫，动画结束后切为 `View.GONE` 立即释放 Surface 缓冲，静置 10 秒自动移除闲置窗口。
- **高频 Binder IPC 与热路径数学收敛**：
  - Android 13+ 光标穿透孔 `setTouchableRegion` 在移动期间实施 48ms 尾缘合并节流，手势派发/松手/移出面板立即强制刷新，同步缓存面板屏幕坐标避免每帧重复跨窗查询；
  - 环形工具栏划选预计算命中半径与窗口偏移并将悬浮球中心拉动合并至 VSync 批次；悬浮球回弹动画统一接入 VSync 布局批处理并补齐无动画守卫；服务内缓存 `SettingsTheme` 快照消除反复构造开销。

#### P2：温控/省电自适应、LTPO 帧率投票、写放大消除与壁纸显存减半
- **温控与省电模式自适应 + Android 15/16 LTPO 帧率投票**：
  - 亮屏时监听系统省电模式与温控状态（API 29+，息屏自动注销），在省电或温控达到 `MODERATE` 及以上时，自动将液态玻璃环境矩阵步进放缓至 ~30Hz、点击粒子/长按光环及光标装饰微动效降至 ~60Hz（60Hz 屏幕零跳帧，且**光标位移与面板拖动始终保持原生满刷新率**）；
  - Android 15+ (API 35+) 接入 `View.setRequestedFrameRate`：动效静置时主动投票 `NO_PREFERENCE` 协助 LTPO 屏幕迅速回落低频，省电/发热期装饰动效投票 `NORMAL`。
- **`SharedPreferences` 写放大消除与增量热缓存刷新**：
  - 10 项面板/悬浮球/光标实时预览滑块改用进程内内存预览覆盖层，拖动全程维持 60/120fps 实时预览、仅在松手或离开设置页时落盘一次；其余非预览滑块改为松手提交（兼容无障碍/键盘即时步进与页面退出兜底提交）；
  - `prefChangeListener` 改为按键作用域增量刷新并忽略面板/球坐标拖动键，键盘收起/展开的 `minimized` 与 `minimizedByKeyboard` 合并为单次原子写入。
- **自定义不透明壁纸显存与 GPU 纹理带宽减半**：
  - `CustomBackgroundManager` 展示解码路径在 API 28+ 启用 `ImageDecoder.MEMORY_POLICY_LOW_RAM`、API 26–27 首选 `RGB_565`（不透明图片降至 2B/px 显存与纹理采样带宽减半，含透明通道的图片自动保留 `ARGB_8888`，保存压缩路径保持全精度）。

## Install

`versionCode 136`, `versionName 0.6.23`, same signing key as before. Installs over previous versions.
