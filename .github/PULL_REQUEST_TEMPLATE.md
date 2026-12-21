## Summary / 变更摘要

<!-- Describe what this PR changes and why. / 简述本次改动内容与原因。 -->

## Related Issue / 关联 Issue

<!-- e.g. Fixes #123 -->

## Checklist / 提交前检查

- [ ] Preserves strict offline contract (no network/location/tracking permissions) and zero runtime dependencies (`app/build.gradle.kts`)
- [ ] Preserves layered DAG boundaries (`service/*` does not reference `TouchpadService`; `settings/*` does not reference `MainActivity`/`TouchpadService`; pure engines have zero `android.*` imports)
- [ ] User-facing strings added/updated in both `values/strings.xml` and `values-zh-rCN/strings.xml` with no hardcoded CJK in Kotlin sources
- [ ] Added or updated JVM unit tests (and instrumentation/E2E tests if modifying overlays, rendering, or accessibility service behavior)
- [ ] Verified CI passes (`build.yml` unit tests / Kover / Lint / R8 smoke, and `smoke-gmd.yml` when `app/src/**` is modified)

## Verification Notes / 验证记录

<!-- Attach test commands, CI links, or screenshots/recordings for visual or gesture changes. -->
