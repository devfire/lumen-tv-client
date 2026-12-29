# Lumen TV Client

Android TV app (`com.lumen.tv`, Kotlin/Jetpack Compose) for [lumen-tv](https://github.com/devfire/lumen-tv) — the server it pairs with. On first launch it discovers the server by mDNS (or enter its address manually, e.g. `192.168.1.50:8080`; `http://` is assumed, and sub-paths are not supported), then pairs via QR code.

## Connection security

The server is usually on your LAN, so plain HTTP works — but over HTTP the pairing code, bearer token and photos can be read by anyone else on the network, and the app says so ("unencrypted") in setup and settings. Prefer HTTPS when your server offers it:

- Discovered servers (mDNS advertises no scheme) are probed over HTTPS first and only fall back to HTTP when HTTPS does not answer; the chosen scheme is shown in the server list.
- A manually entered address is contacted as typed; a bare address (`192.168.1.50:8080`) is assumed to be HTTP. Prefix it with `https://` to use TLS.
- Release builds trust system certificates and user-installed CAs, so a self-hosted local CA installed on the TV works for HTTPS. Allowing user CAs is deliberate for LAN/self-hosted setups — only install CAs you trust.

## Deploy to NVIDIA Shield

Prerequisites: Android SDK/`adb`; on the Shield enable Settings, Device Preferences, Developer options, Network debugging; Shield and build machine on the same LAN.

```bash
./gradlew assembleRelease
adb connect 192.168.1.100:5555   # use your Shield's IP; approve the prompt on screen
adb -s 192.168.1.100:5555 install -r app/build/outputs/apk/release/app-release.apk
adb -s 192.168.1.100:5555 shell am start -n com.lumen.tv/.MainActivity
```

Notes:

- Release signing uses `keystore/keystore.properties` + `keystore/lumen-tv-release.jks` (outside git). Back them up: the Shield only accepts updates signed by that key; if lost, uninstall first with `adb uninstall com.lumen.tv`.
- Without the keystore, `assembleRelease` still builds but produces an unsigned APK, which cannot be installed.
- A debug build also works: `./gradlew assembleDebug` then install `app/build/outputs/apk/debug/app-debug.apk` (uninstall the release build first if both are present — signatures differ).
