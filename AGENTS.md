# OpenTouchpad

- Host safety: never invoke `gradle`, JVM tools, or `/swarm` on the 1 GB VPS `ser331458405279` (`./gradlew` enforces a pre-JVM RAM guard; use CI or a >= 1.5 GiB host).
- Verify changes with `./gradlew --no-daemon test assembleRelease`.
