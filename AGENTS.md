# OpenTouchpad

- 禁止在 1 GB VPS `ser331458405279` 上运行 Gradle、JVM 工具或 `/swarm`，不得绕过内存保护。
- 默认使用 GitHub Actions 的 `build.yml` 运行单元测试、Kover、Lint 和 Release APK 打包。
- 推送到 main/master 或更新 PR 会自动触发。其他分支推送后执行 `gh workflow run build.yml --ref <分支>`。
- 核对提交 SHA，等待构建完成。失败时检查日志，成功后下载 `OpenTouchpad-apk` 并提供运行链接。
