# Zesty Capture Proxy 1.1.0

Root-based per-app capture: HTTP/1.x, HTTPS (MITM with on-device CA) and raw TCP, plus the built-in Zesty AES/protobuf decoder.

## New in 1.1.0
- **Decoder tab** (port of Zesty AES Decode 2.1.0 → `decoder/DecoderCore.kt`): paste hex / base64, open any file, decode, copy JSON, save to `ZestyXProxy/decoded`.
- **Decoded tab in every flow**: request/response bodies and TCP streams are run through the decoder (raw bytes, or hex/base64 text inside the body).
- **TCP capture**: non-HTTP traffic (plain or TLS-decrypted) is relayed byte for byte and logged per record in both directions (Stream tab). WebSocket upgrades are logged the same way.
  *All TCP ports* switch (Settings) redirects every TCP port of the app to a catch-all listener (`19999`); the real destination comes from `/proc/net/nf_conntrack`.
- **Copy menu**: URL, cURL, request/response body as text / hex / base64 / decoded JSON, stream transcript, sent/received bytes, whole flow.
- **Export** to `/storage/emulated/0/ZestyXProxy`:
  - `sessions/<id>/` + `<id>.zip` — `session.json`, `session.har`, `summary.txt`, `bodies/`, `tcp/`, `decoded/`
  - `decoded/` — Decoder tab saves
  - `bodies/<session>/` — per-flow saves
  - `module/` — Magisk/KernelSU/APatch module zip and CA `.crt`
  Needs "All files access" (Android 11+) or storage permission (8–10). Without it the app copies through root.

## Known limits
- Raw TCP without SNI/Host needs conntrack. Kernels without `/proc/net/nf_conntrack` produce a flow with an explanatory error.
- TLS without SNI is tunnelled encrypted (no certificate can be forged without a hostname).
- Certificate-pinning apps reject the MITM certificate; those flows show the TLS error.
- WebSocket frames are logged raw (not unmasked).
- Flows are written to disk when they finish; a long-lived TCP flow is lost if the process is killed mid-stream.

## Build
`./gradlew assembleDebug` (Android Gradle Plugin 8.2.2, Kotlin 1.9.22, JDK 17, compileSdk 34).
