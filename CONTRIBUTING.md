# Contributing to OpenTouchpad / 贡献指南

Thank you for your interest in improving OpenTouchpad! Whether you are fixing a bug, improving accessibility ergonomics, adding tests, or refining documentation, this guide explains how the repository works.

感谢你关注并参与 OpenTouchpad 的建设！在提交 Issue 或 Pull Request 之前，请先阅读以下开发与协作规范。

---

## 1. Core Project Principles / 核心设计原则

Every change must preserve the invariants enforced by [`RepoPolicyTest.kt`](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt):

1. **Strictly offline & zero runtime dependencies**: Do not add `implementation`, `api`, `runtimeOnly`, or `compileOnly` dependencies to `app/build.gradle.kts`, and never request `INTERNET`, location, or tracking permissions.
2. **Pure state engines stay Android-free**: Core engines and math/codec classes (e.g., `TouchpadGestureEngine`, `FloatingBallGestureEngine`, `RadialMenuStateEngine`, `GestureQueueEngine`, `OverlayWindowRecoveryEngine`, `ConfigBackupCodec`, `TwoFingerMotion`) must not import `android.*` or `R.*`, so they run fast under pure JVM unit tests.
3. **Strict layered DAG**:
   - Modules under `io.github.opentouchpad.service.*` must never reference concrete `TouchpadService`.
   - Modules under `io.github.opentouchpad.settings.*` must never reference concrete `MainActivity` or `TouchpadService`.
4. **Full EN / zh-rCN string parity**: Never hardcode CJK user-facing text in Kotlin sources. Every `<string>`, `<plurals>`, and `<string-array>` key must exist identically in both `app/src/main/res/values/strings.xml` and `app/src/main/res/values-zh-rCN/strings.xml`.
5. **Hardware-accelerated visible overlays**: Every visible `TYPE_ACCESSIBILITY_OVERLAY` window must set `FLAG_HARDWARE_ACCELERATED`; the invisible 0×0 `TYPE_APPLICATION_OVERLAY` rotation guard must omit it.
6. **Keep `AGENTS.md` concise (`<= 600 bytes`)**: Prefer executable checks in `RepoPolicyTest.kt` over prose rules.

For a deeper overview of the modules, read [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

---

## 2. Local Development & Testing / 本地开发与验证

### Prerequisites
- **JDK 17+** (Temurin 17 recommended)
- **Android SDK 35** (`compileSdk = 35`, `minSdk = 26`)
- **RAM**: At least 2 GiB free RAM for local Gradle builds (`./gradlew` intentionally blocks hosts with `< 1.5 GiB` total RAM to prevent OOM).

### Common Commands
```bash
# Run JVM unit tests (includes RepoPolicyTest)
./gradlew --no-daemon testDebugUnitTest

# Run Kover coverage gates (line >= 92%, branch >= 76%) and Android Lint
./gradlew --no-daemon koverVerify lintDebug

# Build unsigned release APK locally
./gradlew --no-daemon assembleRelease

# Run instrumentation tests on a connected emulator/device
./gradlew --no-daemon connectedDebugAndroidTest
```

### Code Style
- Follow `.editorconfig` and `kotlin.code.style=official` (4-space indentation for Kotlin/XML, UTF-8, LF line endings).
- Keep PRs focused; separate pure refactors from behavioral changes whenever practical.

---

## 3. CI Quality Gates / 自动化 CI 门禁

Every Pull Request runs two GitHub Actions workflows:
- **[`build.yml`](.github/workflows/build.yml)**: `testDebugUnitTest`, `koverVerify` + `lintDebug`, signed/unsigned `assembleRelease`, and an API 35 R8 Release APK smoke test.
- **[`smoke-gmd.yml`](.github/workflows/smoke-gmd.yml)** (when `app/src/**`, `app/build.gradle.kts`, `gradle.properties`, or probe scripts change): multi-API instrumentation suites (API 28, API 31, API 35 Phone & Pixel Tablet), API 36 virtual-touchscreen coexistence probe, and a **merged JaCoCo line coverage gate (`>= 95%`)**.

Make sure new logic includes corresponding JVM unit tests (and instrumentation/E2E tests for window, rendering, or accessibility-service interactions) so Kover and merged JaCoCo gates remain green.

---

## 4. Submitting a Pull Request / 提交 PR 流程

1. Fork the repository and create a descriptive branch (`feat/...`, `fix/...`, `docs/...`, `refactor/...`).
2. Write clear commit messages (Conventional Commits style preferred, e.g., `fix(cursor): ...`, `feat(settings): ...`, `docs: ...`).
3. Ensure `./gradlew --no-daemon testDebugUnitTest koverVerify lintDebug` passes.
4. Fill out the Pull Request template, including reproduction steps or screenshots/recordings for UI or gesture changes.

---

## 5. Non-Code Contributions / 非代码贡献

- **Bug & OEM Keep-Alive Reports**: Use the structured Issue Forms so device/ROM behavior is actionable.
- **Accessibility Feedback**: Real-world feedback from one-handed, tremor, switch-input, or screen-reader users is especially welcome!
- **Documentation & Translations**: Fixes to `README.md`, `README_ZH.md`, `docs/`, and `strings.xml` clarity are always appreciated.
