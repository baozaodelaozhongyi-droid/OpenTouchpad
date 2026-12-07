# OpenTouchpad v0.6.16

### 提高悬浮球长滑悬停时长调节上限 ⏱️

- **悬停时长上限提升至 2000ms**：将悬浮球八向独立「长滑悬停时长」滑块与配置上限从 `800ms` 放宽至 **`2000ms`**（可调范围 `200..2000ms`，默认值仍为 `340ms`），滑出停顿犹豫或看清提示胶囊时不再容易误触发二阶长滑。
- **单测补全**：`TouchpadMathTest` 新增悬停时长上下界与默认值范围断言。

## Install

`versionCode 129`, `versionName 0.6.16`, same signing key as before. Installs over previous versions.
