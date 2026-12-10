# VPN Share client (Rust core + Android + iOS)

Rust engine (`rust/`) = TUN -> userspace TCP/UDP stack (netstack-smoltcp) -> SOCKS5 (CONNECT + UDP ASSOCIATE,
RFC 1929 auth) against vpnshare-rs, with local fake-DNS so the server still sees real domain names.

* `android/app/` phone/tablet Kotlin app + VpnService + widget, loading `libvpnclient.so` via JNI. `android/wear/` is a standalone Wear OS APK with a round-screen UI, on-watch SOCKS5 settings, Android `VpnService`/TUN, and the same Rust full-tunnel engine. Both use the shared Kotlin core in `android/core/`.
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

### Wear OS full SOCKS5 VPN

The Wear APK uses Android `VpnService` to create a TUN interface and routes IPv4 (`0.0.0.0/0`) and IPv6 (`::/0`) into the shared Rust userspace stack. TCP uses SOCKS5 CONNECT; UDP uses SOCKS5 UDP ASSOCIATE; DNS is handled by the core fake-DNS layer so destination names are sent to the SOCKS5 server. The app's own UID is excluded from its VPN to prevent routing loops for the SOCKS5 upstream. Other apps' IPv4 and IPv6 default routes enter the TUN. The wearable APK packages the same JNI native library built by CI for Android.

On the first connection, Android displays its system VPN consent screen on the watch. Approve it once; Android normally remembers that app authorization for later starts. No `WRITE_SECURE_SETTINGS` ADB grant is used. If the watch firmware does not provide the VPN management service or refuses TUN establishment, an app-side permission command cannot add that missing OS capability. Full UDP requires a SOCKS5 endpoint that supports UDP ASSOCIATE. The APK has not been verified on a physical Galaxy Watch 6 Classic; verify TCP, UDP/QUIC, IPv6 and DNS on the target watch before treating it as production-ready. Android's optional always-on/lockdown policy is controlled separately by system settings, if the watch exposes it.

## Test against vpnshare-rs
1. Settings: host, port (+ user/pass), Apply. Then tap the big button.
2. Android: `adb logcat -s vpnclient`. TCP: browse; the server log shows domains (not 198.18.x.x).
3. UDP: open an HTTP/3 site (QUIC); server should log a UDP ASSOCIATE. If it answers 0.0.0.0 the client uses the server IP it connected to.
4. DNS: `nslookup example.com` returns 198.18.x.x (fake pool) - expected.
