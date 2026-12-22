# Security Policy / 安全策略

## Supported Versions / 支持维护的版本

Security fixes are provided for the latest release line on `main`:

| Version | Supported |
| --- | --- |
| Latest release (`v0.6.x`) & `main` | Yes |
| Older releases (`< v0.6.0`) | No (please upgrade to the latest release) |

---

## Reporting a Vulnerability / 报告安全漏洞

Because OpenTouchpad operates as an Android `AccessibilityService` (`isAccessibilityTool="true"`) and supports optional `WRITE_SECURE_SETTINGS` self-healing and `SYSTEM_ALERT_WINDOW` rotation lock, please **do not disclose potential security vulnerabilities in public GitHub issues**.

由于 OpenTouchpad 涉及无障碍服务及可选的系统级权限，请**不要在公开 Issue 中直接披露安全漏洞细节**。

### How to report privately / 私密报告方式
1. Use **GitHub Private Vulnerability Reporting** via the repository's **Security → Advisories → Report a vulnerability** page:  
   https://github.com/baozaodelaozhongyi-droid/OpenTouchpad/security/advisories/new
2. Please include:
   - Affected OpenTouchpad version (`versionName` / commit SHA) and Android version / ROM
   - Clear reproduction steps or proof-of-concept
   - Security impact assessment (e.g., privilege escalation, intent spoofing, unintended gesture injection, config injection)

### What to expect / 响应预期
- Acknowledgement within **7 days**
- Triage and remediation plan as soon as the issue is reproduced
- Coordinated public disclosure once a fixed release is published

---

## Security Invariants / 内置安全不变量

The following properties are continuously verified in CI via [`RepoPolicyTest.kt`](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt):
- **No network or tracking permissions** (`INTERNET`, network state, location, `AD_ID` are forbidden)
- **Zero third-party runtime dependencies** in release builds (pure Android SDK)
- **Component hardening**: internal receivers/services (`TouchpadActionReceiver`, `KeepAliveService`, `ServiceRecoveryReceiver`) remain `exported="false"`; `TouchpadService` requires `BIND_ACCESSIBILITY_SERVICE`; `TouchpadTileService` requires `BIND_QUICK_SETTINGS_TILE`
- **APK integrity & build provenance**: official releases are signed with a single fixed release key, accompanied by `.sha256` checksums and GitHub SLSA build provenance attestations (`actions/attest-build-provenance`) — see [docs/VERIFICATION.md](docs/VERIFICATION.md)
- **CI & wrapper integrity**: all workflows enforce least-privilege `permissions: contents: read` by default, `gradle/wrapper/gradle-wrapper.properties` pins Gradle 9.9.4 via `distributionSha256Sum`, and CI validates `gradle-wrapper.jar` with `gradle/actions/wrapper-validation`
