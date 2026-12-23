# KinConsole — Private Family Live Screen, Alerting & Remote Check-In Platform

KinConsole is a self-hosted, zero-cloud-account, zero-VPN-slot family live screen viewing, check-in alerting, and soft remote control monorepo built for Android 11–16 (HyperOS / Google Family Link compatible) and OCI Always Free Ampere A1 ARM64.

## Monorepo Layout

```text
kinconsole/
├── android/
│   ├── core-protocol/    # Shared versioned JSON envelopes, Ed25519 crypto, KC1: QR codec, RFC 1918 TLS pinning
│   └── app/              # Two strictly separated productFlavors: "parent" & "agent"
├── server/               # Single Go 1.24+ binary (<50 MB RAM): WSS hub, REST/AI hooks, TURN creds, embedded PC web UI
├── deploy/               # OCI ARM64 Docker Compose (Caddy + Broker + coturn + optional RustDesk) & firewall
└── .github/workflows/    # CI + Signed APK / ARM64 Broker GitHub Releases for ObtainX
```

## Non-Negotiable Architecture Guarantees
- **Zero OS VPN Slot Usage:** Neither `parent` nor `agent` declares or uses `android.net.VpnService` / `BIND_VPN_SERVICE`.
- **Zero Cleartext Traffic:** `android:usesCleartextTraffic="false"` globally; Offline Hotspot Direct Mode uses pinned-TLS `wss://<rfc1918-gateway>:8443/ws`.
- **Zero Proprietary SDKs:** No Firebase, no Google Play Services, no ML Kit, no third-party push relays. Authentication uses Ed25519 keypairs + offline `KC1:` QR pairing + ephemeral HMAC-SHA1 `coturn` credentials.
- **On-Demand Media Only:** Hardware WebRTC encoding (H.265 preferred, H.264 fallback) and `DisplayManager` virtual display mirroring spin up only while actively watched or capturing a snapshot, with a strict 15-second viewer heartbeat idle watchdog.
- **Track A Uninstall & Tamper Defense:** Standard `DeviceAdminReceiver` (100% compatible with Google Family Link) + immediate `tamper_alert` in `onDisableRequested()` + hideable launcher `<activity-alias>`.

## Private Release CI/CD Secrets
[release.yml](.github/workflows/release.yml) automatically picks up the `haseebicious-apps` organization signing secrets (with fallback to `KEYSTORE_*` repository secrets):

| Organization Secret | Fallback Repo Secret | Purpose |
|---|---|---|
| `SIGNING_KEY_BASE64` | `KEYSTORE_BASE64` | Base64-encoded release `.jks` signing keystore |
| `SIGNING_STORE_PASSWORD` | `KEYSTORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_ALIAS` | `KEY_ALIAS` | Signing key alias |
| `SIGNING_KEY_PASSWORD` | `KEY_PASSWORD` | Signing key password |

Tag a release (`git tag v1.0.0 && git push origin v1.0.0`) to build and publish signed APKs, ARM64/AMD64 broker binaries, and `SHA256SUMS.txt`.

## ObtainX / Obtainium Auto-Update Setup
Add `https://github.com/haseebicious-apps/kinconsole` in ObtainX / Obtainium (no GitHub token needed while the repository is public) and set **Filter APKs by Regular Expression** per device role:
- **Parent phones:** `KinConsole-Parent-.*\.apk$`
- **Kids' tablets:** `KinConsole-Agent-.*\.apk$`

*(If you fork this into a private repository, add a repo-scoped Fine-Grained GitHub PAT with `Contents: Read-only` in ObtainX Settings.)*

## Local Build & Verification Commands
```bash
# Go signaling broker & embedded PC web dashboard
cd server
go vet ./...
go test -race ./...
GOARCH=arm64 GOOS=linux CGO_ENABLED=0 go build ./cmd/broker

# Android :core-protocol + parent & agent flavors
cd android
./gradlew :core-protocol:test testParentDebugUnitTest testAgentDebugUnitTest assembleParentDebug assembleAgentDebug
```
