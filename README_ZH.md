<div align="center">

<img src="assets/branding/ic_launcher-playstore-512.png" alt="OpenTouchpad 图标" width="108" height="108" />

# OpenTouchpad

**离线安卓无障碍悬浮触控板、屏幕精准光标、悬浮球快捷手势与可自定义功能按键——专为单手大屏及手部活动受限场景打造。**

[![Latest Release](https://img.shields.io/github/v/release/baozaodelaozhongyi-droid/OpenTouchpad?label=Release&color=E05A36)](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/releases/latest)
[![Build](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/workflows/build.yml/badge.svg)](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/workflows/build.yml)
[![GMD Smoke Tests](https://img.shields.io/github/actions/workflow/status/baozaodelaozhongyi-droid/OpenTouchpad/smoke-gmd.yml?label=GMD%20E2E)](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/actions/workflows/smoke-gmd.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Android API 26+](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84)](app/build.gradle.kts)

[English](README.md) · **简体中文**

</div>

---

## 为什么要做 OpenTouchpad？

- **单手掌控全屏**：通过小巧可拖拽、可缩放的屏幕触控板、精准指针和悬浮球，用极小幅度即可操作整块手机或平板屏幕。
- **彻底离线、零第三方依赖**：纯 Android SDK Kotlin 编写，**不申请 `INTERNET` 权限**，无广告、无遥测、无账号体系、无第三方运行时库；这些红线由自动化策略测试 [RepoPolicyTest.kt](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt) 每次提交强制守卫。
- **原生适配 Android 16 `accessibilityDataSensitive`**：Android 16 会在权限弹窗、开发者选项、账号页等敏感界面拦截普通无障碍手势注入，除非服务显式声明 `android:isAccessibilityTool="true"`。OpenTouchpad 作为纯粹的离线无障碍辅助工具，在 [`accessibility_service_config.xml`](app/src/main/res/xml/accessibility_service_config.xml) 中正确声明了该属性（参考 [Android Developers 官方博客](https://developer.android.com/blog/posts/enhancing-android-security-stop-malware-from-snooping-on-your-app-data)）。

---

## 核心功能

### 屏幕触控板与精准光标
- **动态指针动力学**：支持灵敏度调节、按滑动速度自适应的**动态指针倍率**、光标起步死区、低速防抖以及触边微震反馈。
- **精细拖动与拖拽锁定**：触控板一阶长按即可自定义路径滑动（支持惯性甩动与结束防惯性停留）；二阶长按或按键即可进入**拖拽锁定**，配有可调大小与透明度的握紧抓手预览和落点防误移保护。
- **光标穿孔穿透**：在 Android 13+ 上按需为光标位置开启极小可穿透区域，无需先挪开面板即可完成穿透交互。
- **独立外观与透明控制**：触控板不透明度（支持低至 `0%` 全透明零过绘隐形触控）与按键不透明度独立调节，支持自定义十六进制配色、Android 12+ Material You 动态取色以及本地相册自定义底图与焦点对齐。

### 多页可自定义功能按键
- **多种预设 + 自由自定义布局**：内置 4 / 8 / 12 / 16 / 18 键方案，或使用**自定义布局**独立调节四边键数、拖动分隔手柄挤占调整胶囊宽度、分配四角归属、一键应用单手模板及左右镜像。
- **多页键位环**：支持配置多个按键分页，并可开启副页执行单次动作后自动返回第 1 页（滚动/缩放/音量等连点动作在无操作 1.5 秒后返回）。
- **丰富动作库**：单击、原地长按、拖拽锁定、光标中心连续双指缩放、四向滚动/翻屏、返回/主页/多任务/切换上个应用、通知栏、快捷设置、锁屏、电源菜单、系统截屏、手电筒、音量与媒体控制、全局屏幕方向锁定等。

### 悬浮球快捷手势与环形快捷工具栏
- **高自由度悬浮球手势**：支持单击、双击、一阶/二阶长按、4 方向或 8 方向一阶/二阶滑动（距离/悬停/混合触发）、二阶按住持续连发、磁吸/锁轨/自由轨道模式、智能扇区分配，以及贴边自动避让的防遮挡动作提示胶囊。
- **环形快捷工具栏**：围绕悬浮球展开可自定义槽位数的圆形快捷菜单，支持弹出点按、按住划选或混合模式，并在屏幕边缘与角落自动调整弧度与双环排布。

### 单指模拟双指 & Android 16+ 实时手势
在触控板键位设置中按需添加以下独立按键（四种模式与拖拽锁定互斥，松手或闲置后保持当前模式，再按高亮键退出）：

| 触控板按键 | 操作说明 |
| --- | --- |
| **双指平移** | 滑动只移动光标；按住后拖动可同时平移双指。 |
| **双指缩放** | 360° 任意方向直接滑动即可沿直线对称缩放（不旋转）；按住后滑动可移动缩放中心。 |
| **双指旋转** | 向右顺时针、向左逆时针旋转，间距固定，单次最多旋转 360°。 |
| **双指定锚** | 立即将第一指固定在光标处；滑动移动第二指光标，按住后拖动仅移动第二指。 |

- **Android 8–15**：拖动时实时预览轨迹，松手后精准执行（系统限制：物理触摸会打断无障碍手势注入）。平移和定锚模式下轻点松手立即发送双指轻点，长按后松手执行双指长按。
- **Android 16+ 实时手势（手动开启）**：
  - 开启实时模式后，对应的单指或双指长按默认从按下时刻起计时 250 毫秒，手动设置的时长优先。目标应用收到按下后，仍按自身规则识别长按。
  - 单指和双指均使用 1 毫秒的手势段。只有一段待确认时，可立即续接下一次移动。已有两段待确认时，第三段与前一段的提交间隔至少为 3 毫秒，尚未发送的移动只保留最新位置。松手立即提交最终位置。实际响应时间还取决于系统、目标应用和屏幕刷新。
  - **单指实时滑动与长按拖动**（*触控板面板 → 触控与反馈*）：将光标移到面板外，按住触控板至首次振动即在光标处按下，立即移动可滑动，等待应用识别长按后再移动可拖动，松手即放开。
  - **实时双指**（*触控板面板 → 双指模式*）：在绘制预览前优先派发。实时缩放沿任意起手方向对称开合，平移和定锚拖动时仅显示手形。若起点落在面板上或注入通道忙，自动回退至松手执行。

### 可选无障碍增强
位于设置中的**无障碍增强**（默认全部关闭，面向行动不便与替代输入需求）：
- **目标吸附与减速** 根据无障碍节点高亮控件，支持单独调整吸附强度、减速幅度和外沿作用半径。默认由移动意图预测选择目标。意图明确时，即使另一个按钮更近，也会提前向预测目标中心靠拢。按钮密集或意图不明确时会收窄范围、减弱吸附。外沿作用半径是预测吸附的基准，默认 12 dp 在空旷处最多可扩展到 21 dp，任何设置下都不超过 24 dp。点击纠偏仍以设定值为上限，0 dp 关闭外侧吸附。主动移开或松手即停止。关闭「按移动意图调节吸附」可恢复低速全向吸附与松手居中。
- **震颤自适应防抖** 可独立开启。配合预测吸附时，锁定小控件后会增强防抖。松手时仍可修正末尾抖动。
- **悬停自动点击**：手指留在触控板上，光标停稳超过设定时长自动触发点击
- **边缘接力拖拽**：拖拽锁定期间手指贴近触控板边缘即可持续移动光标
- **倾斜精细微调** & **自适应面板位置**（基于重力传感器/加速度计）
- **离线语音指令**（需 Android 12+ 设备端语音识别与本地语言模型，仅开启时申请麦克风权限）
- **外接开关 / HID 输入**（映射 4 个物理/HID 按键，默认 `F8`–`F11`）
- **录制轨迹快捷动作**、**增强触觉反馈**、**读屏焦点协同**与**服务中断提醒**

### 后台保活、快捷磁贴与离线配置备份
- **下拉快捷设置磁贴**：在控制中心一键展开/收起面板或检查重连无障碍服务。
- **多层后台保活**：支持独立前台通知保活、电池优化白名单快捷入口、基于 `WRITE_SECURE_SETTINGS` 的纯事件驱动无障碍自愈守护（零轮询、零唤醒锁、内置熔断防耗电保护），并附国产 ROM 保活指引，详见 [docs/KEEP_ALIVE.md](docs/KEEP_ALIVE.md)。
- **离线 JSON 配置导入/导出**：通过系统文件选择器（SAF）全本地导出和导入所有可迁移设置，导入前校验并提示异常项修复。

---

## 安装步骤

1. 前往 [GitHub Releases](https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/releases/latest) 下载正式签名包 `OpenTouchpad-vX.Y.Z.apk`（也可通过 [Obtainium](docs/VERIFICATION.md#obtainium-自动更新配置) 自动追踪更新）。
2. *（推荐）* 核对 `.sha256` 校验值与签名证书指纹，详见 [docs/VERIFICATION.md](docs/VERIFICATION.md)。
3. **Android 13 及以上**：侧载安装的 APK 需要先前往 **系统设置 → 应用信息 → OpenTouchpad → 右上角 ⋮ → 允许受限设置**，否则系统会禁用无障碍开关。
4. 前往 **系统设置 → 无障碍 → 已安装的服务 → 开启 OpenTouchpad**。
5. 小米 / vivo / OPPO / 华为等国产系统请参考 [docs/KEEP_ALIVE.md](docs/KEEP_ALIVE.md) 配置后台保活。

### 官方正式发布签名证书指纹（SHA-256）

```text
46:DD:28:DC:2C:82:73:2A:E3:1A:97:E2:39:FC:EF:5C:00:DB:B0:39:3E:B2:C9:A8:37:28:7E:EC:8D:B9:BD:6E
```

所有正式版本均使用同一固定密钥签名，后续版本可直接覆盖安装。

---

## 权限说明

OpenTouchpad **绝不申请** `INTERNET`、网络状态、定位或广告 ID 权限。完整承诺见 [PRIVACY.md](PRIVACY.md)。

| 权限 / 系统能力 | 是否必需 | 用途说明 |
| --- | --- | --- |
| `BIND_ACCESSIBILITY_SERVICE`（`isAccessibilityTool="true"`） | 核心必需 | 显示悬浮触控板与光标、注入触摸手势、检测软键盘与目标控件；仅在开启外接开关功能且屏幕解锁时监听物理按键 |
| `VIBRATE` | 可选 | 点击、长按阶段、触边反馈与无障碍提示震动 |
| `POST_NOTIFICATIONS` / `FOREGROUND_SERVICE_SPECIAL_USE` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` / `RECEIVE_BOOT_COMPLETED` | 可选 | 常驻通知栏保活、快捷操作及开机自动恢复 |
| `SYSTEM_ALERT_WINDOW` | 可选 | 仅在你主动使用「全局强制屏幕方向锁定」时按需申请 |
| `RECORD_AUDIO` | 可选 | 仅在你主动开启「离线语音指令」时按需申请（仅调用 Android 12+ 设备端离线识别） |
| `WRITE_SECURE_SETTINGS` | 可选（ADB/Root） | 用户一次性授权，用于无障碍服务断连自愈守护 |

---

## 本地编译与自动化验证

环境要求：**JDK 17+** 与 **Android SDK 35**（使用根目录 `./gradlew`，Gradle 9.9.4 下载校验已锁定在 [`gradle-wrapper.properties`](gradle/wrapper/gradle-wrapper.properties)）。

```bash
./gradlew --no-daemon test koverVerify lintDebug assembleRelease
```

- **GitHub Actions 流水线**：
  - [`build.yml`](.github/workflows/build.yml)：JVM 单元测试（含架构与安全契约测试）、Kover 覆盖率门禁（行 ≥ 92% / 分支 ≥ 76%）、Android Lint、Release APK 构建及 API 35 模拟器 R8 实装冒烟测试。
  - [`smoke-gmd.yml`](.github/workflows/smoke-gmd.yml)：覆盖 API 28 / API 31 / API 35（手机 + Pixel Tablet 平板）的仪器化测试、合并 JaCoCo 行覆盖率门禁（≥ 95%），以及 **API 36 虚拟触屏并发探针**（产物 `two-finger-api36`）。
  - [`release.yml`](.github/workflows/release.yml)：校验 Gradle Wrapper 完整性与标签/`versionName`/更新日志一致性、执行测试与门禁、使用固定密钥签名、生成 `.sha256` 与 SLSA 构建溯源证明（`gh attestation verify`）并发布到 GitHub Releases。

---

## 项目文档索引

| 文档 | 说明 |
| --- | --- |
| [README.md](README.md) | English documentation |
| [docs/KEEP_ALIVE.md](docs/KEEP_ALIVE.md) | 各品牌 ROM 后台保活与 ADB `WRITE_SECURE_SETTINGS` 授权指南 |
| [docs/VERIFICATION.md](docs/VERIFICATION.md) | APK 签名校验、Obtainium 订阅与可复现构建指南 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 模块架构、分层 DAG 约束与测试体系说明 |
| [PRIVACY.md](PRIVACY.md) | 离线隐私政策与本地数据处理声明 |
| [SECURITY.md](SECURITY.md) | 安全策略与漏洞私密报告流程 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 贡献指南与开发规范 |
| [CHANGELOG.md](CHANGELOG.md) | 版本演进总览与分版本更新日志索引 |

---

## 许可证与致谢

- 基于 **GNU General Public License v3.0** 开源（[LICENSE](LICENSE)）。
- 标题字体使用 **Noto Serif SC Medium** 子集（[`licenses/NotoSerifSC-OFL.txt`](licenses/NotoSerifSC-OFL.txt)）。
- 图标来自 **[Lucide](https://lucide.dev) v0.460.0**（[`licenses/Lucide-ISC.txt`](licenses/Lucide-ISC.txt)）。
