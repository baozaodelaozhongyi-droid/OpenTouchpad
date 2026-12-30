# OpenTouchpad

- 验证走 GitHub Actions 并行流水线：`build.yml`（单测 / Kover / Lint / Release APK / R8 冒烟）与 `smoke-gmd.yml`（API 28/31/35 UI、渲染、服务 E2E 与合并覆盖率），推送到 `main`/`dev/*`/`wip/*`/`ci/*` 或更新 PR 时自动触发。
- 可用 `scripts/ci_run.sh`（`--fast` 仅跑单测，`--download-apk` 拉取 `OpenTouchpad-apk`）核对 SHA、等待结果并拉取失败日志。
- 仓库架构与代码门禁以 `RepoPolicyTest` 为准。
