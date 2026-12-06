# p2pbeam Android Spike (Phase 2)

Timeboxed spike (2–3 days) to prove `hyperdht` + `p2pgate` on Android `arm64-v8a`
before building the full Kotlin UI.

## Kill Criteria (from `docs/ROADMAP.md`)
- DHT handshake cannot complete on `arm64-v8a`
- Native build (`udx-native`, `sodium-native`) is not reproducible
- Resulting APK exceeds `120 MB` with no credible path down

*(Fallback if killed: Termux + `p2pbeam client-ui` + Android Chrome PWA.)*

## Local Windows Toolchain Check / Install
Run `powershell -ExecutionPolicy Bypass -File ..\scripts\setup-android-tools.ps1`
to check or install JDK 17 and Android SDK Command-line Tools.

## Spike Entrypoint
`node-spike.js` verifies that `p2pgate` (`hyperdht`, `udx-native`, `sodium-native`)
loads and starts a loopback client/server handshake cleanly in the target Node runtime.
