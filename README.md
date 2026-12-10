# VPN Share client (Rust core + Android + iOS)

Rust engine (`rust/`) = TUN -> userspace TCP/UDP stack (netstack-smoltcp) -> SOCKS5 (CONNECT + UDP ASSOCIATE,
RFC 1929 auth) against vpnshare-rs, with local fake-DNS so the server still sees real domain names.

* `android/app/` phone/tablet Kotlin app + VpnService + widget, loading `libvpnclient.so` via JNI. `android/wear/` is a standalone Wear OS APK with a round-screen UI, on-watch SOCKS5 settings, and a local HTTP-to-SOCKS5 system-proxy bridge (not a full VPN on firmware without VPN management). Both use the shared Kotlin core in `android/core/`.
* `ios/` SwiftUI app + `NEPacketTunnelProvider`, links `libvpnclient.a` via the C ABI in `ios/include/vpnclient.h`.

## CI (GitHub Actions)
* `.github/workflows/android.yml`: rust check + tests -> `cargo ndk` (3 ABIs) -> Gradle -> APK artifacts.
* `.github/workflows/ios.yml`: static libs for device + simulator -> XCFramework -> XcodeGen -> unsigned IPA.

Push to GitHub, open the Actions tab, and download the phone APK artifacts or the Wear OS artifacts named `wear-os-debug-apk` and `wear-os-release-apk`. The Wear build is a standalone watch install (Wear OS 3 / API 30+); it does not require the phone app or a phone companion. Server address, port, and optional credentials are configured directly on the watch. `Cargo.lock` is not included: run `cargo generate-lockfile` in `rust/` once and commit it for reproducible builds.

## iOS signing
The IPA is unsigned. A Packet Tunnel extension needs the *Network Extension* capability
(paid Apple Developer account, App IDs `com.vpnshare.client` and `com.vpnshare.client.tunnel`, both with
"Network Extensions" enabled) and a provisioning profile for each. Re-sign the IPA with your own
certificate/profiles. The `ldid` IPA embeds the entitlements for installers that accept pseudo-signing (e.g. TrollStore).

## Local Android build
```bash
cd rust && cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o ../android/app/src/main/jniLibs build --release
cd ../android && gradle :app:assembleDebug :app:assembleRelease :wear:assembleDebug :wear:assembleRelease
```

The Wear OS APKs are under `android/wear/build/outputs/apk/{debug,release}/`. Install the Wear APK directly on a Wear OS 3+ watch (or use `adb install`); it is a separate package from the phone app.

### Wear OS SOCKS5 proxy mode

Some Wear OS firmware (including the Galaxy Watch 6 Classic firmware that produced the reported `prepareVpn` failure) does not expose Android's VPN-management service, so a `VpnService` TUN tunnel cannot be established there. The watch app therefore uses a localhost HTTP proxy bridge to the configured remote SOCKS5 server. Enable Developer options → Wireless debugging on the watch, pair/connect from a computer, then grant the app secure-settings access once:

```sh
adb pair WATCH_IP:PAIRING_PORT
adb connect WATCH_IP:DEBUG_PORT
adb shell pm grant com.vpnshare.client.wear android.permission.WRITE_SECURE_SETTINGS
```

The app first checks that the SOCKS5 endpoint responds and accepts the configured authentication, then sets the system HTTP proxy to `127.0.0.1:10808`; HTTP CONNECT/HTTPS and ordinary HTTP requests are relayed through the SOCKS5 upstream (including SOCKS5 username/password). This is **not a full VPN**: only apps that honor Android's system HTTP proxy use it; arbitrary TCP/UDP, QUIC and apps that bypass system proxy may go directly. Use a SOCKS5 endpoint you trust. The app removes its proxy setting when stopped and clears a stale setting on next launch/boot.

## Test against vpnshare-rs
1. Settings: host, port (+ user/pass), Apply. Then tap the big button.
2. Android: `adb logcat -s vpnclient`. TCP: browse; the server log shows domains (not 198.18.x.x).
3. UDP: open an HTTP/3 site (QUIC); server should log a UDP ASSOCIATE. If it answers 0.0.0.0 the client uses the server IP it connected to.
4. DNS: `nslookup example.com` returns 198.18.x.x (fake pool) - expected.
