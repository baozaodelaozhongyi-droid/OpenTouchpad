# OpenTouchpad v0.6.33

### 视觉与渲染修复 ✨

- **按键轮廓升级为标准平整胶囊（Stadium / Pill）**：
  - 修复拉长按键两端半圆收窄、肩部出现内凹缩腰与 S 形波浪的问题，所有正圆与长条按键统一采用满半径半圆端帽 + 笔直平行长边，与中间触控板边缘严格对齐、缝隙均匀；
  - 外层填充、外轮廓描边与液态玻璃内高光弧保持严格同心等距，消除肩部高光起伏与偏移，并在所有 Android 版本上保持严格凸形 `Outline` 与水波纹遮罩 1:1 对齐；
  - 全面改用硬件加速 `drawRoundRect` 绘制按键与遮罩，移除每个按键的原生 `Path` 分配与冗余微凸曲线计算，降低渲染与内存开销。

## Install

`versionCode 146`, `versionName 0.6.33`, same signing key as before. Installs over previous versions.
