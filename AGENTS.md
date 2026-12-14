# OpenTouchpad

## 测试与打包

- 默认使用 GitHub Actions 的 Build 工作流（`.github/workflows/build.yml`）运行单元测试、Kover 覆盖率检查、Android Lint 和 Release APK 打包。
- 禁止在 1 GB VPS `ser331458405279` 上运行 Gradle（包括 `./gradlew`）、JVM 工具或 `/swarm`。保留启动前的内存保护，禁止绕过。
- 确认待验证的提交已推送。推送到 `main`、`master` 或更新 PR 会自动触发 Build。其他分支可用 `gh workflow run build.yml --ref <分支名>` 手动触发，避免重复运行。
- 核对运行记录的 `headSha` 与目标提交一致，用 `gh run watch <运行ID> --exit-status` 等待结果。失败时检查 `gh run view <运行ID> --log-failed`，成功后从 `OpenTouchpad-apk` 下载 APK，并提供运行链接。打包无需发布 GitHub Release。
