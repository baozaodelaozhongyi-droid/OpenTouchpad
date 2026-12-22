# Changelog / 更新日志总览

Detailed per-version release notes live in [`CHANGELOG/`](CHANGELOG/) (`CHANGELOG-v0.2.0.md` through `CHANGELOG-v0.6.34.md`, required by [`release.yml`](.github/workflows/release.yml) and [`RepoPolicyTest.kt`](app/src/test/java/io/github/opentouchpad/RepoPolicyTest.kt)).

各版本的详细更新记录保存在 [`CHANGELOG/`](CHANGELOG/) 目录中；本文件提供按大版本整理的演进总览。

---

## Unreleased (since `v0.6.34`)

- **Accessibility assistance (#9)**: Added opt-in assistance suite (target snap & deceleration, hover auto-click, edge relay dragging, tilt fine adjustment, offline on-device voice commands, external switch/HID input, recorded gesture shortcuts, adaptive panel position, advanced haptics, screen reader focus assistance, and interruption reminder).
- **Android 16+ live gestures (#10)** use opt-in 1 ms segments for one-finger swipe/drag and two-finger gestures. Live modes default to a 250 ms hold measured from touch down. Saved timings take precedence. The service can immediately chain a second segment, pace a third, and lift while callbacks are pending.
- **Cursor & precision drag tuning**: Customizable drag hand size/opacity with live preview, clenched grabbing hand morphing, dynamic pointer acceleration curve, ultra-fine precision drag controls, and adjustable continuous pinch zoom buttons.
- **Architecture & quality hardening**: Modularized `TouchpadService` and `MainActivity` into strict DAG `service.*` and `settings.*` layers; added foldable-safe normalized coordinates, offline JSON config backup/import with validation, multi-API GMD E2E matrix (API 28/31/35/Tablet + API 36 probe), Kover (92%/76%) and merged JaCoCo (95%) coverage gates, and SHA-256 release checksums.
- **Documentation & repo hygiene**: Rewrote bilingual `README.md` / `README_ZH.md`, added `PRIVACY.md`, `SECURITY.md`, `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, Issue/PR templates, signature verification & reproducible build guide, Dependabot, Gradle wrapper SHA-256 verification, and architecture docs.

---

## Milestone Releases / 历史里程碑

### `v0.6.x` — Pinhole Pass-Through, Two-Finger Modes & Visual Refinement
- [`v0.6.34`](CHANGELOG/CHANGELOG-v0.6.34.md) *(Latest release)*: Independent touchpad opacity (`0%–100%` with zero-overdraw `0%` mode) and button opacity (`20%–100%`).
- [`v0.6.0`](CHANGELOG/CHANGELOG-v0.6.0.md) – [`v0.6.33`](CHANGELOG/CHANGELOG-v0.6.33.md): Android 13+ cursor pinhole pass-through, rapid-tap coalescing, custom multi-page button layouts & corner seams, floating-ball magnetic rails & radial quick tools, single-finger two-finger simulation (Pan / Zoom / Rotate / Anchor), and event-driven `WRITE_SECURE_SETTINGS` keep-alive self-healing.

### `v0.5.x` — Editorial UI, Floating Ball Gestures & Keep-Alive
- [`v0.5.0`](CHANGELOG/CHANGELOG-v0.5.0.md) – [`v0.5.99`](CHANGELOG/CHANGELOG-v0.5.99.md): Warm editorial theme with bundled Noto Serif SC Medium headings and Material You support, Lucide icon set, 4/8-direction floating-ball two-stage swipes, Quick Settings Tile, foreground keep-alive service, and custom local wallpapers.

### `v0.4.x` — Transparent Control Surface & Custom Swipes
- [`v0.4.0`](CHANGELOG/CHANGELOG-v0.4.0.md) – [`v0.4.5`](CHANGELOG/CHANGELOG-v0.4.5.md): Redesigned transparent control surface surrounded by circular action buttons, independent width/height resizing, and long-press custom swipe gestures.

### `v0.3.x` — Desktop Arrow Cursor & Independent Dimensions
- [`v0.3.0`](CHANGELOG/CHANGELOG-v0.3.0.md) – [`v0.3.1`](CHANGELOG/CHANGELOG-v0.3.1.md): Replaced dot cursor with desktop-style arrow pointer, selectable cursor colors, and live resize handle.

### `v0.2.x` — Initial Public Touchpad & Customizable Buttons
- [`v0.2.0`](CHANGELOG/CHANGELOG-v0.2.0.md) – [`v0.2.2`](CHANGELOG/CHANGELOG-v0.2.2.md): First 12-button customizable touchpad, movable/resizable panel, floating-ball minimize, and core navigation/system actions.
