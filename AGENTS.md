# OpenTouchpad

- 禁止在 1 GB VPS `ser331458405279` 上运行 Gradle、JVM 工具或 `/swarm`，不得绕过内存保护。
- 开发验证全盘走 GitHub Actions 并行流水线（不派发云端代理）：`build.yml`（单测/Kover/Lint/Release APK/R8 冒烟）与 `smoke-gmd.yml`（API 35/28 UI、渲染与服务 E2E）。
- `main`/`dev/*`/`wip/*`/`ci/*` 推送与 PR 自动触发；可用 `scripts/ci_run.sh`（或 `--fast`）核对 SHA 并等待结果，失败查日志，成功后下载 `OpenTouchpad-apk` 并附链接。
