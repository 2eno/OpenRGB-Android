# OpenRGB-Android

Unofficial Android client (Kotlin, Compose, Hilt) for the OpenRGB SDK server: controls RGB
lighting of PCs in the network. Docs: `README.md`, `docs/ARCHITECTURE.md` (each with `.de.md`).

## Build and test
- Tests: `./gradlew test` (configured test command; also runs release variants, about twice as slow)
- Faster, same as CI: `./gradlew unitTests` (all modules, debug only)
- Lint (warnings are errors): `./gradlew :app:lintDebug`
- APK: `./gradlew :app:assembleDebug`
- Needs JDK 17+ (CI: 21), Android SDK platform 37, `ANDROID_HOME` or `local.properties`
- Tests against a real server only run with `OPENRGB_TEST_SERVER=host:6742` and change the
  lighting there. Never set that variable on your own.

## Structure
- `openrgb-sdk/` Kotlin/JVM: protocol, client, reconnect, scan (no Android dependencies)
- `core/domain/` plain Kotlin: entities, use cases, repository interfaces
- `core/effects/` plain Kotlin: effect renderers, LED geometry, audio (FFT)
- `core/data/` Android lib: Room, DataStore, ConnectionManager, Hilt
- `core/designsystem/` Android lib: Material 3 theme, color picker, LED rendering
- `app/` Android app; `feature/<name>/` per screen, `service/`, `quick/` (widget, tiles, schedules)
- `tools/` Python: `strings_app.py` (strings), `capture_fixtures.py` (test data)
- `docs/` architecture and screenshots; `.github/workflows/build.yml` CI

## Hard rules
- Dependencies point inwards only: `app -> data/designsystem/domain/effects`,
  `data -> domain/effects/openrgb-sdk`; `domain`, `effects`, `openrgb-sdk` stay Android-free.
- Never change without an explicit task: signing, keystores (`*.jks`, `keystore.properties`),
  release config, `.github/workflows/`, manifest permissions, secrets.
- Never edit `strings.xml` directly (generated): change `tools/strings_app.py`, then run
  `python3 tools/strings_app.py`. Always English and German together.
- The OpenRGB server has no authentication: never suggest exposing port 6742 to the internet;
  never log credentials or host keys.
- New logic gets unit tests in its module; screenshot tests (`ScreenshotTest.kt`) write to
  `app/build/screenshots/`.
- README and architecture docs exist in EN and DE; keep both versions in sync.
