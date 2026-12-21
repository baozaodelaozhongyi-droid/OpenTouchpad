# Signature Verification, Obtainium & Reproducible Builds / 签名校验、自动更新与可复现构建

This document explains how to verify official OpenTouchpad APKs, track updates automatically via Obtainium, and reproduce release builds from source.

本文说明如何校验 OpenTouchpad 官方 APK 的完整性与签名、使用 Obtainium 自动更新，以及如何从源码独立复现构建产物。

---

## 1. Official Release Signing Certificate / 官方正式发布签名证书

Every official GitHub Release APK is signed in CI ([`release.yml`](../.github/workflows/release.yml)) using the same fixed release keystore so upgrades always install cleanly over previous versions:

- **Package ID (`applicationId`)**: `io.github.opentouchpad`
- **Subject**: `CN=OpenTouchpad, OU=Accessibility, O=OpenTouchpad, C=CN`
- **Validity**: `2026-10-01` – `2056-09-23` (UTC)
- **Certificate SHA-256 Fingerprint**:

```text
46:DD:28:DC:2C:82:73:2A:E3:1A:97:E2:39:FC:EF:5C:00:DB:B0:39:3E:B2:C9:A8:37:28:7E:EC:8D:B9:BD:6E
```

*(Hex without colons / 无冒号格式)*:
```text
46dd28dc2c82732ae31a97e239fcef5c00dbb0393eb2c9a837287eec8db9bd6e
```

---

## 2. Verifying Downloaded APKs / 校验下载的 APK

### A. Verify SHA-256 File Checksum / 核对文件 SHA-256 校验值
Starting with releases built by the updated [`release.yml`](../.github/workflows/release.yml), each GitHub Release includes `OpenTouchpad-vX.Y.Z.apk.sha256` alongside the APK:

```bash
sha256sum -c OpenTouchpad-vX.Y.Z.apk.sha256
```

### B. Verify SLSA Build Provenance Attestation / 校验 SLSA 构建溯源证明
Starting with releases built by the updated [`release.yml`](../.github/workflows/release.yml), GitHub Actions generates a cryptographically signed **SLSA build provenance attestation** (`actions/attest-build-provenance`) binding the exact APK digest to this repository and release workflow:

```bash
gh attestation verify OpenTouchpad-vX.Y.Z.apk -R baozaodelaozhongyi-droid/OpenTouchpad
```

A successful verification confirms the APK was built unmodified on GitHub-hosted CI directly from the tagged commit in this repository.

### C. Verify APK Signing Certificate / 核对 APK 签名证书指纹

**Option 1 — Android SDK `apksigner` (recommended):**
```bash
apksigner verify --print-certs OpenTouchpad-vX.Y.Z.apk
```
Confirm `Signer #1 certificate SHA-256 digest` matches `46dd28dc2c82732ae31a97e239fcef5c00dbb0393eb2c9a837287eec8db9bd6e`.

**Option 2 — On-device with AppVerifier (Android):**
Install [AppVerifier](https://github.com/soupslurpr/AppVerifier), select OpenTouchpad (or the APK file), and compare the displayed SHA-256 certificate hash against the fingerprint above.

---

## 3. Obtainium Setup / Obtainium 自动更新配置

[Obtainium](https://github.com/ImranR98/Obtainium) lets you receive automatic update notifications directly from GitHub Releases without needing an app store.

1. In Obtainium, tap **Add App** and enter:
   ```text
   https://github.com/baozaodelaozhongyi-droid/OpenTouchpad
   ```
2. Recommended options:
   - **Include prereleases**: `Off` (leave off for stable `vX.Y.Z` releases; turn on only if you want experimental preview builds)
   - **Filter APKs by Regular Expression**: `OpenTouchpad-v[0-9]+\.[0-9]+\.[0-9]+\.apk$`
   - **Verify latest tag**: `On`
3. After installing, verify the signing certificate matches the official SHA-256 fingerprint above.

---

## 4. Reproducible Builds / 可复现构建说明

OpenTouchpad is designed for transparent, auditable builds:
- **Zero runtime dependencies**: Pure Android SDK Kotlin codebase (verified by `RepoPolicyTest.appBuildGradleHasZeroRuntimeDependencies`).
- **No Play signing dependency block**: [`app/build.gradle.kts`](../app/build.gradle.kts) sets `dependenciesInfo { includeInApk = false; includeInBundle = false }` (verified by `RepoPolicyTest.platformHygieneEnforcesBackupRulesPredictiveBackAndReproducibleBuilds`).
- **Pinned Gradle Wrapper**: [`gradle/wrapper/gradle-wrapper.properties`](../gradle/wrapper/gradle-wrapper.properties) pins Gradle `8.9` with `distributionSha256Sum`, and CI runs `gradle/actions/wrapper-validation` to verify `gradle-wrapper.jar` against official Gradle checksums.

### Toolchain Used by Official CI Releases
- **OS**: Linux (`ubuntu-latest`)
- **JDK**: Eclipse Temurin `17`
- **Gradle**: `8.9` (via `./gradlew`)
- **Android Gradle Plugin**: `8.7.3` (`compileSdk = 35`)
- **Kotlin**: `2.0.21`

### Reproduce a Tagged Release Locally
```bash
git clone https://github.com/baozaodelaozhongyi-droid/OpenTouchpad.git
cd OpenTouchpad
git checkout vX.Y.Z   # Replace with the target release tag

./gradlew --no-daemon assembleRelease
```

This produces an unsigned release APK at:
```text
app/build/outputs/apk/release/app-release-unsigned.apk
```

### Comparing Against the Official Signed APK
Because the official release APK is signed with the maintainer's private release keystore (stored only in GitHub Secrets), its APK Signing Block (`APK Sig Block 42`) differs from your unsigned build. To compare all code and resources independently of the signature:

- Using [diffoscope](https://diffoscope.org/) or F-Droid's [`apkdiff`](https://gitlab.com/fdroid/fdroidserver):
  ```bash
  # Inspect ZIP entries, DEX bytecode, AndroidManifest.xml, and resources
  diffoscope OpenTouchpad-vX.Y.Z.apk app/build/outputs/apk/release/app-release-unsigned.apk
  ```
- Expected differences are limited to the APK Signing Block (v2/v3 signature) and, if built with a different JDK/SDK patch level or non-matching `version-control-info`, minor metadata entries under `META-INF/`. All `classes*.dex`, `resources.arsc`, `AndroidManifest.xml`, and `res/` entries should match byte-for-byte when built with the matching Temurin 17 + Android SDK 35 toolchain on a clean tag checkout.
