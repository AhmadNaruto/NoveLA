# Contributing to NoveLA

Thank you for your interest in contributing to NoveLA!

## Development Setup

- **JDK:** 21 (Temurin recommended)
- **Android SDK:** `compileSdk = 37`, `minSdk = 33` (configured in `build-logic/convention/.../AppConfig.kt`)
- **NDK / CMake (for `:tooling:lua_engine`):** NDK `28.2.13676358`, CMake `3.22.1`

### Building & Running Tests

```bash
# Build debug APK
./gradlew assembleDebug

# Run networking and WebView unit tests
./gradlew :networking:testDebugUnitTest :features:webview:testDebugUnitTest

# Run core and scraper unit tests
./gradlew :core:testDebugUnitTest :scraper:testDebugUnitTest
```

## Project Conventions

1. **Gradle Convention Plugins & Version Catalog**
   - Always declare library/plugin versions in `gradle/libs.versions.toml` instead of hardcoding coordinates in module `build.gradle.kts` files.
   - Use `libs.plugins.noveldokusha.android.library` (Hilt + Android library), `libs.plugins.noveldokusha.android.library.nohilt` (Android library without Hilt), and `libs.plugins.noveldokusha.android.compose` (Compose setup).
2. **Module Boundaries**
   - Shared Cloudflare contracts, signals, and policies belong in `:core` (`my.noveldokusha.core.cloudflare`) so UI feature modules do not need to depend on `:networking`.
   - OkHttp clients, DNS-over-HTTPS, interceptors, and proxy solvers belong in `:networking`.
   - Avoid adding new external dependencies unless strictly necessary.
3. **Cloudflare & Network Changes**
   - Preserve the invariants documented in `docs/cloudflare-webview-flow.md` and keep tests in `networking/src/test` passing.
4. **Pull Requests**
   - Keep commits focused and descriptive (e.g., `fix(network): ...`, `feat(reader): ...`, `chore(repo): ...`).
   - Verify debug compilation and unit tests pass (via local Gradle or GitHub Actions CI).
